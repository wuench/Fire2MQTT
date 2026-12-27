package dev.harrypulvirenti.fire2mqtt.media

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.SystemClock
import android.util.Base64
import android.util.LruCache
import co.touchlab.kermit.Logger
import dev.harrypulvirenti.fire2mqtt.data.ArtworkKey
import dev.harrypulvirenti.fire2mqtt.data.ArtworkSettings
import dev.harrypulvirenti.fire2mqtt.mqtt.ArtworkPayload
import dev.harrypulvirenti.fire2mqtt.mqtt.MetadataDebugPayload
import dev.harrypulvirenti.fire2mqtt.mqtt.PlaybackPayload
import dev.harrypulvirenti.fire2mqtt.system.ForegroundAppWatcher
import dev.harrypulvirenti.fire2mqtt.system.LAUNCHER_PACKAGES
import dev.harrypulvirenti.fire2mqtt.system.OWN_PACKAGE
import dev.harrypulvirenti.fire2mqtt.system.SecureSettingsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

private val logger = Logger.withTag("Fire2MQTT/MediaSession")

// The binding can change under us — the framework can drop it mid-session (Fire OS resetting it),
// or the HA integration / a reboot can restore it — so a one-time check at flow start isn't enough.
// We re-verify periodically for the life of the pipeline and (re)register whenever it's bound.
private const val NOTIFICATION_LISTENER_RECHECK_INTERVAL_MS = 15 * 60 * 1000L

// On a fresh boot the framework may bind the listener slightly after our service starts (the
// BootReceiver races the system binding enabled listeners), so an immediate first attempt can lose.
// Retry briefly before giving up. This is NOT a rebind — the app cannot bind its own listener on
// Fire OS; it only re-attempts the registration in case the bind lands a moment later.
private const val LISTENER_STARTUP_RETRY_ATTEMPTS = 5
private const val LISTENER_STARTUP_RETRY_MS = 1_500L

// Artwork is downscaled to this longest edge and JPEG-encoded at this quality before
// base64, keeping the retained state/artwork payload in the tens-of-KB range.
private const val MAX_ARTWORK_PX = 512
private const val ARTWORK_JPEG_QUALITY = 75
private const val ARTWORK_HASH_CHARS = 16

// URI-art fetches run off the Main thread with these caps: a hung CDN must not
// stall the artwork pipeline, and a runaway response must not eat the TV's memory.
private const val ARTWORK_RESOLVE_TIMEOUT_MS = 10_000L
private const val ARTWORK_HTTP_CONNECT_TIMEOUT_MS = 4_000
private const val ARTWORK_HTTP_READ_TIMEOUT_MS = 6_000
private const val ARTWORK_HTTP_MAX_BYTES = 12 * 1024 * 1024
private const val ARTWORK_URI_CACHE_ENTRIES = 4
private const val ARTWORK_ICON_CACHE_ENTRIES = 8

/** One emission from [MediaSessionWatcher.mediaEvents]: playback state, artwork, or a metadata-debug dump. */
sealed interface MediaEvent {
    data class Playback(val payload: PlaybackPayload) : MediaEvent
    data class Artwork(val payload: ArtworkPayload) : MediaEvent
    data class MetadataDebug(val payload: MetadataDebugPayload) : MediaEvent
}

class MediaSessionWatcher(
    private val context: Context,
    private val notificationListenerComponent: ComponentName,
    private val artworkSettings: Flow<ArtworkSettings>,
    /** The last reported foreground app; consulted only when no session metadata exists. */
    private val foregroundPackage: () -> String? = { ForegroundAppWatcher.current },
    /** Emits every reported foreground package, so artwork re-resolves without a session. */
    private val foregroundChanges: Flow<String?> = ForegroundAppWatcher.currentPackage,
) {
    private val manager = context.getSystemService(MediaSessionManager::class.java)

    fun mediaEvents(): Flow<MediaEvent> = callbackFlow {
        val callbacks = mutableMapOf<MediaController, MediaController.Callback>()
        var controllers: List<MediaController> = emptyList()

        // Artwork preference (user-reorderable on the setup screen) and the last
        // published artwork hash, so unchanged art is never re-published.
        var artworkOrder = ArtworkSettings.DEFAULT_KEY_ORDER
        var lastArtworkHash: String? = null
        var artworkEmitted = false
        var lastMetadataDebugSig: String? = null

        // In-flight artwork resolution, replaced on every emit so rapid session changes
        // can never publish stale art out of order.
        var artworkJob: Job? = null

        // Resolves artwork from the primary session's metadata in the user's key order.
        // Resolution can leave the Main thread (URI downloads, package-manager IPC), so it
        // runs in a cancellable job on the IO dispatcher; the emission guard skips the
        // first empty result (don't clobber retained art from before an app restart while
        // the session binding races) and identical hashes.
        // With no session metadata at all — live-TV style apps publish no session — the
        // icon slot stands in keyed on the session or the last foreground app; launchers
        // and our own package are rejected, so the home screen still clears the art.
        fun emitArtwork() {
            val primary = selectPrimary(controllers)
            val sessionPackage = primary?.packageName.orEmpty()
            artworkJob?.cancel()
            artworkJob = launch {
                val payload = primary?.metadata?.let { metadata ->
                    val bitmap = withTimeoutOrNull(ARTWORK_RESOLVE_TIMEOUT_MS) {
                        withContext(Dispatchers.IO) {
                            resolveArtworkBitmap(metadata, sessionPackage, artworkOrder)
                        }
                    }
                    encodeArtwork(bitmap)
                } ?: run {
                    val iconPackage = if (artworkOrder.any { it.kind == ArtworkKey.Kind.APP_ICON }) {
                        iconFallbackPackage(sessionPackage, foregroundPackage())
                    } else {
                        null
                    }
                    val bitmap = iconPackage?.let { pkg ->
                        withTimeoutOrNull(ARTWORK_RESOLVE_TIMEOUT_MS) {
                            withContext(Dispatchers.IO) { launcherIcon(pkg) }
                        }
                    }
                    encodeArtwork(bitmap)
                }
                if (!artworkEmissionChanged(payload.hash, lastArtworkHash, artworkEmitted)) return@launch
                lastArtworkHash = payload.hash
                artworkEmitted = true
                trySend(MediaEvent.Artwork(payload))
            }
        }

        // Diagnostic: dump what the primary session's metadata says about artwork — the
        // three bitmap keys as dimensions, the three URI keys as strings, plus the full
        // keySet() — onto its own topic so a subscriber can see exactly what an app
        // exposes. Identical content is never republished.
        fun emitMetadataDebug() {
            val primary = selectPrimary(controllers)
            val metadata = primary?.metadata ?: return
            val payload = runCatching { readMetadataDebug(metadata, primary.packageName.orEmpty()) }
                .getOrElse {
                    logger.w(it) { "Metadata debug extraction failed: ${it.message}" }
                    return
                }
            val sig = buildString {
                append(payload.session).append('|')
                append(payload.keys.joinToString(",")).append('|')
                append(payload.bitmaps).append('|')
                append(payload.uris)
            }
            if (sig == lastMetadataDebugSig) return
            lastMetadataDebugSig = sig
            trySend(MediaEvent.MetadataDebug(payload))
        }

        // Fire TV usually has several active sessions at once (the streaming app plus
        // Alexa/Vizzini media players). They all share one state/playback topic, so we must
        // publish only the *primary* one — otherwise a background session at STATE_NONE
        // clobbers the app you're actually watching (e.g. Crunchyroll playing → reported idle).
        fun emitPrimary() {
            trySend(MediaEvent.Playback(buildPayload(selectPrimary(controllers))))
            emitArtwork()
            emitMetadataDebug()
        }

        fun detachAll() {
            callbacks.forEach { (ctrl, cb) -> ctrl.unregisterCallback(cb) }
            callbacks.clear()
        }

        fun attach(active: List<MediaController>) {
            detachAll()
            controllers = active
            active.forEach { controller ->
                val cb = object : MediaController.Callback() {
                    // Any session changing re-selects the primary, so a background session's
                    // update can no longer overwrite the foreground app's playback.
                    override fun onPlaybackStateChanged(state: PlaybackState?) = emitPrimary()
                    override fun onMetadataChanged(metadata: MediaMetadata?) = emitPrimary()
                }
                controller.registerCallback(cb)
                callbacks[controller] = cb
            }
            emitPrimary()
        }

        val sessionListener = MediaSessionManager.OnActiveSessionsChangedListener { active ->
            attach(active ?: emptyList())
        }

        // Registers against MediaSessionManager. Returns false (rather than throwing) when the
        // listener isn't bound: being listed in enabled_notification_listeners is NOT enough — an
        // enabled-but-unbound listener (typical right after an in-place reinstall, and possibly
        // after a reboot on Fire OS) still makes getActiveSessions() throw SecurityException.
        fun startListening(): Boolean {
            runCatching { manager.removeOnActiveSessionsChangedListener(sessionListener) }
            return try {
                manager.addOnActiveSessionsChangedListener(sessionListener, notificationListenerComponent)
                attach(manager.getActiveSessions(notificationListenerComponent))
                true
            } catch (e: SecurityException) {
                false
            }
        }

        // Logs why we can't read media sessions, with enough detail to diagnose — in particular to
        // tell an enabled-but-unbound listener (grant present, just not bound) apart from a missing
        // grant, which is the key signal when triaging the reboot case.
        fun logUnbound(situation: String) {
            val enabledInSettings = SecureSettingsManager.isNotificationListenerEnabled(context)
            logger.w {
                "Media session listener not bound $situation " +
                    "(enabled_notification_listeners contains us=$enabledInSettings). Playback " +
                    "state stays unavailable until it is bound. The app cannot bind its own " +
                    "listener on Fire OS — run an ADB (re-)provision from the Home Assistant " +
                    "integration. If enabledInSettings=true right after a reboot, the OS did not " +
                    "auto-rebind the listener on boot (so a reboot alone won't recover it)."
            }
        }

        // The app cannot bind its own NotificationListenerService on Fire OS (that needs the
        // NotificationManagerService grant API over ADB, driven by the HA integration during
        // provisioning). All we do here is register once the listener IS bound, retrying briefly
        // to absorb a boot-time race where the framework binds slightly after our service starts.
        suspend fun ensureListening(): Boolean {
            repeat(LISTENER_STARTUP_RETRY_ATTEMPTS) { attempt ->
                if (startListening()) {
                    logger.i {
                        "Media session listener bound and watching" +
                            if (attempt > 0) " (after ${attempt + 1} attempts)" else ""
                    }
                    return true
                }
                delay(LISTENER_STARTUP_RETRY_MS)
            }
            logUnbound("at startup")
            return false
        }

        var listenerBound = false
        val bindJob = launch { listenerBound = ensureListening() }

        // Re-verify against the live session manager periodically: the binding can be dropped
        // mid-session (no exception on our side — the callback just goes quiet) or be restored
        // later by an ADB re-provision / reboot. Re-register when it comes back, and log only on
        // transitions so a healthy device stays quiet.
        val healJob = launch {
            while (isActive) {
                delay(NOTIFICATION_LISTENER_RECHECK_INTERVAL_MS)
                val nowBound = startListening()
                if (nowBound && !listenerBound) {
                    logger.i { "Media session listener re-bound — resumed watching" }
                } else if (!nowBound && listenerBound) {
                    logUnbound("on periodic recheck (binding dropped)")
                }
                listenerBound = nowBound
            }
        }

        // Live artwork preference: a reorder on the setup screen re-resolves immediately.
        val orderJob = launch {
            artworkSettings.collect {
                artworkOrder = it.keyOrder
                emitArtwork()
            }
        }

        // A session-less app (live TV through audio focus only) never fires a session
        // callback, so foreground-app switches must re-resolve artwork themselves.
        val foregroundJob = launch {
            foregroundChanges.collect { emitArtwork() }
        }

        awaitClose {
            bindJob.cancel()
            healJob.cancel()
            orderJob.cancel()
            foregroundJob.cancel()
            detachAll()
            manager.removeOnActiveSessionsChangedListener(sessionListener)
        }
    }.flowOn(Dispatchers.Main)

    private fun buildPayload(controller: MediaController?): PlaybackPayload {
        val state = controller?.playbackState
        val metadata = controller?.metadata
        val durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { it > 0 }
        return PlaybackPayload(
            mediaSessionState = PlaybackStateMapper.toSchemaInt(
                state?.state ?: PlaybackState.STATE_NONE
            ),
            app = controller?.packageName ?: "",
            title = metadata?.let { titleFrom(it::getString) },
            artist = metadata?.let { artistFrom(it::getString, it.description?.subtitle?.toString()) },
            album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM),
            durationMs = durationMs,
            positionMs = state?.takeIf { it.position >= 0 }?.let {
                PlaybackStateMapper.currentPositionMs(
                    positionMs = it.position,
                    lastUpdateElapsedMs = it.lastPositionUpdateTime,
                    nowElapsedMs = SystemClock.elapsedRealtime(),
                    speed = it.playbackSpeed,
                    androidState = it.state,
                    durationMs = durationMs,
                )
            },
            actions = state?.actions,
        )
    }

    /** Decoded-URI and launcher-icon caches: playback-state churn re-resolves artwork
     *  often, and re-downloading the same thumbnail or re-IPCing the package manager
     *  every time is wasteful. Both bounded; an evicted entry just re-fetches next time.
     *  LruCache is thread-safe; resolves run on the IO dispatcher. */
    private val uriArtCache = LruCache<String, Bitmap>(ARTWORK_URI_CACHE_ENTRIES)
    private val iconCache = LruCache<String, Bitmap>(ARTWORK_ICON_CACHE_ENTRIES)

    /**
     * Walks [order] and returns the first resolvable bitmap: bitmap keys are read straight
     * from [metadata], URI keys are fetched (http(s) download or content resolver), and
     * APP_ICON falls back to [sessionPackage]'s launcher icon. A key that fails — provider
     * hiccup, SecurityException on another app's provider, DNS, 404, undecodable bytes —
     * is skipped like a missing one. Must be called off the Main thread.
     */
    private fun resolveArtworkBitmap(
        metadata: MediaMetadata,
        sessionPackage: String,
        order: List<ArtworkKey>,
    ): Bitmap? = resolveArtwork(
        order = order,
        isUsable = { !it.isRecycled },
        resolve = { key ->
            when (key.kind) {
                ArtworkKey.Kind.BITMAP -> metadata.getBitmap(key.metadataKey)
                ArtworkKey.Kind.URI -> fetchUriArtwork(metadata.getString(key.metadataKey))
                ArtworkKey.Kind.APP_ICON -> launcherIcon(sessionPackage)
            }
        },
    )

    /** Fetches art for a `*_URI` metadata value: http(s) pointers (e.g. SmartTube's YouTube
     *  thumbnails) are downloaded, content:///file:// pointers go through the content
     *  resolver. Any failure surfaces as null and the walk continues. */
    private fun fetchUriArtwork(rawUri: String?): Bitmap? {
        val uri = rawUri?.takeIf { it.isNotBlank() } ?: return null
        uriArtCache.get(uri)?.let { return it }
        val parsed = Uri.parse(uri)
        val bitmap = runCatching {
            when (parsed.scheme?.lowercase()) {
                "http", "https" -> downloadBitmap(uri)
                "content", "file" -> context.contentResolver
                    .openInputStream(parsed)?.use { BitmapFactory.decodeStream(it) }
                else -> null
            }
        }.getOrNull()
        if (bitmap != null && !bitmap.isRecycled) uriArtCache.put(uri, bitmap)
        return bitmap
    }

    private fun downloadBitmap(url: String): Bitmap? {
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = ARTWORK_HTTP_CONNECT_TIMEOUT_MS
            connection.readTimeout = ARTWORK_HTTP_READ_TIMEOUT_MS
            connection.requestMethod = "GET"
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            val bytes = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            connection.inputStream.use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    total += read
                    if (total > ARTWORK_HTTP_MAX_BYTES) return null
                    bytes.write(buffer, 0, read)
                }
            }
            BitmapFactory.decodeByteArray(bytes.toByteArray(), 0, bytes.size())
        } finally {
            connection.disconnect()
        }
    }

    /** The session package's launcher icon — the last-resort source for apps (SmartTube)
     *  that publish no art at all. Package visibility is already granted (the installed-apps
     *  probe enumerates packages), so no new permission is needed. minSdk 25 predates
     *  Drawable.toBitmap(), so draw into a fresh bitmap instead. */
    private fun launcherIcon(packageName: String): Bitmap? {
        if (packageName.isEmpty()) return null
        iconCache.get(packageName)?.let { return it }
        val drawable = context.packageManager.getApplicationIcon(packageName)
        val width = drawable.intrinsicWidth
        val height = drawable.intrinsicHeight
        if (width <= 0 || height <= 0) return null
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, width, height)
        drawable.draw(Canvas(bitmap))
        iconCache.put(packageName, bitmap)
        return bitmap
    }

    /** Downscales [bitmap] (when present), JPEG-encodes, hashes. Never throws. */
    private fun encodeArtwork(bitmap: Bitmap?): ArtworkPayload {
        if (bitmap == null || bitmap.isRecycled) return ArtworkPayload.empty()
        return runCatching {
            val longest = maxOf(bitmap.width, bitmap.height)
            val scaled = if (longest > MAX_ARTWORK_PX) {
                val scale = MAX_ARTWORK_PX.toFloat() / longest
                Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * scale).toInt().coerceAtLeast(1),
                    (bitmap.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
            } else {
                bitmap
            }
            val bytes = ByteArrayOutputStream().also {
                scaled.compress(Bitmap.CompressFormat.JPEG, ARTWORK_JPEG_QUALITY, it)
            }.toByteArray()
            ArtworkPayload(
                dataB64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
                hash = sha256Prefix(bytes),
            )
        }.getOrElse {
            logger.w(it) { "Artwork extraction failed: ${it.message}" }
            ArtworkPayload.empty()
        }
    }

    /** Live-side reads for the metadata-debug dump: bitmap keys become "WxH"
     *  dimensions (the bytes would bloat the topic), URI keys become their
     *  string value. The shaping itself is [metadataDebugPayload], pure for tests. */
    private fun readMetadataDebug(metadata: MediaMetadata, session: String): MetadataDebugPayload =
        metadataDebugPayload(
            keys = metadata.keySet() ?: emptySet(),
            bitmapDim = { key ->
                val bmp = runCatching { metadata.getBitmap(key) }.getOrNull()
                bmp?.takeIf { !it.isRecycled }?.let { "${it.width}x${it.height}" }
            },
            uri = { key -> runCatching { metadata.getString(key) }.getOrNull() },
            session = session,
        )

    companion object {
        /**
         * Title from session metadata. Video apps often fill only the DISPLAY_* description keys
         * (what the system media UI shows), so fall back to those. Pure for testing; [get] reads
         * one metadata key.
         */
        internal fun titleFrom(get: (String) -> String?): String? =
            get(MediaMetadata.METADATA_KEY_TITLE).nonBlank()
                ?: get(MediaMetadata.METADATA_KEY_DISPLAY_TITLE).nonBlank()

        /**
         * Artist from session metadata, falling back to the subtitle video apps use for the
         * series name: DISPLAY_SUBTITLE, else the subtitle of the session's MediaDescription
         * ([descriptionSubtitle]), which Android derives from DISPLAY_SUBTITLE or the first spare
         * of artist/album/writer/author/composer — HBO Max's series name only shows up there.
         * A subtitle that merely repeats the title or album is ignored.
         */
        internal fun artistFrom(get: (String) -> String?, descriptionSubtitle: String? = null): String? =
            get(MediaMetadata.METADATA_KEY_ARTIST).nonBlank()
                ?: get(MediaMetadata.METADATA_KEY_ALBUM_ARTIST).nonBlank()
                ?: (get(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE).nonBlank() ?: descriptionSubtitle.nonBlank())
                    ?.takeIf { it != titleFrom(get) && it != get(MediaMetadata.METADATA_KEY_ALBUM) }

        private fun String?.nonBlank(): String? = this?.takeIf { it.isNotBlank() }

        /**
         * The session to report when several are active: the most "playing" one. A background
         * player sitting at STATE_NONE/STOPPED must never outrank the app actually playing.
         */
        internal fun selectPrimary(controllers: List<MediaController>): MediaController? =
            controllers.maxByOrNull { statePriority(it.playbackState?.state) }

        internal fun statePriority(state: Int?): Int = when (state) {
            PlaybackState.STATE_PLAYING,
            PlaybackState.STATE_BUFFERING,
            PlaybackState.STATE_FAST_FORWARDING,
            PlaybackState.STATE_REWINDING -> 3
            PlaybackState.STATE_PAUSED -> 2
            PlaybackState.STATE_STOPPED -> 1
            else -> 0
        }

        /**
         * Walks [order] and returns the first value [resolve] produces that [isUsable] accepts.
         * A source that throws (transient provider hiccup, SecurityException on another app's
         * provider, a dead URL) is skipped like a missing one. Pure for testing: [resolve] maps
         * one [ArtworkKey] to a result (or null), [isUsable] rejects unusable values.
         */
        internal fun <T> resolveArtwork(
            order: List<ArtworkKey>,
            isUsable: (T) -> Boolean,
            resolve: (ArtworkKey) -> T?,
        ): T? {
            for (key in order) {
                val value = runCatching { resolve(key) }.getOrNull()
                if (value != null && isUsable(value)) return value
            }
            return null
        }

        /**
         * Which package's launcher icon stands in when no session metadata exists: the
         * session's own package when there is one, else the last foreground app. Blank,
         * launcher and own packages are rejected, so the home screen clears the artwork
         * instead of framing it with the Fire TV icon. Pure for testing.
         */
        internal fun iconFallbackPackage(sessionPackage: String?, foregroundPackage: String?): String? =
            (sessionPackage.nonBlank() ?: foregroundPackage.nonBlank())
                ?.takeIf { it != OWN_PACKAGE && it !in LAUNCHER_PACKAGES }

        /** One probed field of the metadata-debug dump: wire name + MediaMetadata key. */
        internal data class MetadataDebugField(val wireName: String, val key: String, val bitmap: Boolean)

        /** The six artwork-relevant MediaMetadata keys in probe order: the three bitmap
         *  keys, then their three URI-string companions (METADATA_KEY_*_URI hold "a Uri
         *  formatted String", read with getString). */
        internal val METADATA_DEBUG_FIELDS = listOf(
            MetadataDebugField("ART", MediaMetadata.METADATA_KEY_ART, true),
            MetadataDebugField("ALBUM_ART", MediaMetadata.METADATA_KEY_ALBUM_ART, true),
            MetadataDebugField("DISPLAY_ICON", MediaMetadata.METADATA_KEY_DISPLAY_ICON, true),
            MetadataDebugField("ART_URI", MediaMetadata.METADATA_KEY_ART_URI, false),
            MetadataDebugField("ALBUM_ART_URI", MediaMetadata.METADATA_KEY_ALBUM_ART_URI, false),
            MetadataDebugField("DISPLAY_ICON_URI", MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI, false),
        )

        /**
         * Shapes the metadata-debug dump. Pure for testing: [keys] is the metadata's keySet(),
         * [bitmapDim] maps a metadata key to its "WxH" (or null), [uri] maps a metadata key
         * to its string value (or null). Absent/blank values are omitted; [keys] is sorted
         * so identical sessions produce identical dumps.
         */
        internal fun metadataDebugPayload(
            keys: Set<String>,
            bitmapDim: (String) -> String?,
            uri: (String) -> String?,
            session: String,
        ): MetadataDebugPayload {
            val bitmaps = LinkedHashMap<String, String>()
            val uris = LinkedHashMap<String, String>()
            for (field in METADATA_DEBUG_FIELDS) {
                if (field.bitmap) {
                    bitmapDim(field.key)?.takeIf { it.isNotBlank() }?.let { bitmaps[field.wireName] = it }
                } else {
                    uri(field.key)?.takeIf { it.isNotBlank() }?.let { uris[field.wireName] = it }
                }
            }
            return MetadataDebugPayload(
                session = session,
                keys = keys.sorted(),
                bitmaps = bitmaps,
                uris = uris,
            )
        }

        /**
         * Whether an artwork change is worth publishing: skip identical hashes, and skip the
         * first empty result so a restart doesn't clobber retained art before the session
         * binding settles. Any change or clear after the first emission is published.
         */
        internal fun artworkEmissionChanged(
            newHash: String,
            lastHash: String?,
            hasEmitted: Boolean,
        ): Boolean = newHash != lastHash && (newHash.isNotEmpty() || hasEmitted)

        private fun sha256Prefix(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
                .take(ARTWORK_HASH_CHARS)
    }
}
