package dev.harrypulvirenti.fire2mqtt.media

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.util.Base64
import co.touchlab.kermit.Logger
import dev.harrypulvirenti.fire2mqtt.data.ArtworkKey
import dev.harrypulvirenti.fire2mqtt.data.ArtworkSettings
import dev.harrypulvirenti.fire2mqtt.mqtt.ArtworkPayload
import dev.harrypulvirenti.fire2mqtt.mqtt.MetadataDebugPayload
import dev.harrypulvirenti.fire2mqtt.mqtt.PlaybackPayload
import dev.harrypulvirenti.fire2mqtt.system.SecureSettingsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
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

        // Resolves artwork from the primary session's metadata in the user's key order.
        // The emission guard skips the first empty result (don't clobber retained art
        // from before an app restart while the session binding races) and identical hashes.
        fun emitArtwork() {
            val payload = selectPrimary(controllers)?.metadata?.let { extractArtwork(it, artworkOrder) }
                ?: ArtworkPayload.empty()
            if (!artworkEmissionChanged(payload.hash, lastArtworkHash, artworkEmitted)) return
            lastArtworkHash = payload.hash
            artworkEmitted = true
            trySend(MediaEvent.Artwork(payload))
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

        awaitClose {
            bindJob.cancel()
            healJob.cancel()
            orderJob.cancel()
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

    /** Extracts artwork from [metadata] in [order], downscales, JPEG-encodes. Never throws. */
    private fun extractArtwork(metadata: MediaMetadata, order: List<ArtworkKey>): ArtworkPayload {
        val bitmap = artworkBitmap(order) { key -> metadata.getBitmap(key) } ?: return ArtworkPayload.empty()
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
         * Walks [order] and returns the first non-null, unrecycled bitmap. A key that throws
         * (transient provider hiccup) is skipped like a missing one. Pure for testing;
         * [getBitmap] reads one metadata key.
         */
        internal fun artworkBitmap(order: List<ArtworkKey>, getBitmap: (String) -> Bitmap?): Bitmap? {
            for (key in order) {
                val bitmap = runCatching { getBitmap(key.metadataKey) }.getOrNull()
                if (bitmap != null && !bitmap.isRecycled) return bitmap
            }
            return null
        }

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
