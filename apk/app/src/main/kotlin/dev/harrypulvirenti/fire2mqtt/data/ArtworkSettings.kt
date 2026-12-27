package dev.harrypulvirenti.fire2mqtt.data

import android.media.MediaMetadata
import androidx.annotation.StringRes
import dev.harrypulvirenti.fire2mqtt.R

/**
 * Artwork sources the watcher tries, in order, when looking for cover art. The
 * order is user-adjustable on the setup dashboard and persisted via
 * [SettingsRepository].
 *
 * Three tiers, in default order: the bitmap keys (the platform hands over
 * decoded bitmaps and they never throw), their `*_URI` companions (string
 * pointers into CDNs or other apps' content providers — fetched by the
 * watcher, which treats a SecurityException, a dead URL or a timeout as "no
 * art" and keeps walking), and finally the launcher icon — the session
 * package's, or the foreground app's when no session exists at all — which
 * resolves for every app but is generic branding rather than episode art.
 */
enum class ArtworkKey(
    /** The MediaMetadata key to read; empty for [APP_ICON], which reads the package instead. */
    val metadataKey: String,
    @StringRes val labelRes: Int,
    /** How the watcher resolves this source. */
    val kind: Kind,
) {
    ART(MediaMetadata.METADATA_KEY_ART, R.string.artwork_key_art, Kind.BITMAP),
    ALBUM_ART(MediaMetadata.METADATA_KEY_ALBUM_ART, R.string.artwork_key_album_art, Kind.BITMAP),
    DISPLAY_ICON(MediaMetadata.METADATA_KEY_DISPLAY_ICON, R.string.artwork_key_display_icon, Kind.BITMAP),
    ART_URI(MediaMetadata.METADATA_KEY_ART_URI, R.string.artwork_key_art_uri, Kind.URI),
    ALBUM_ART_URI(MediaMetadata.METADATA_KEY_ALBUM_ART_URI, R.string.artwork_key_album_art_uri, Kind.URI),
    DISPLAY_ICON_URI(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI, R.string.artwork_key_display_icon_uri, Kind.URI),

    /** Last resort: the launcher icon of the session's package — or of the foreground app
     *  when no session exists at all (live-TV style apps publish none) — not episode art,
     *  but better than nothing for apps (e.g. SmartTube, HDHomeRun) that publish no art. */
    APP_ICON("", R.string.artwork_key_launcher_icon, Kind.APP_ICON),
    ;

    /** Resolution strategy for a source. */
    enum class Kind { BITMAP, URI, APP_ICON }
}

/** Artwork extraction settings: which [ArtworkKey] wins when a session carries several. */
data class ArtworkSettings(
    val keyOrder: List<ArtworkKey> = DEFAULT_KEY_ORDER,
) {
    companion object {
        /** Default: bitmap art first, then the URI pointers, launcher icon last. */
        val DEFAULT_KEY_ORDER = listOf(
            ArtworkKey.ART,
            ArtworkKey.ALBUM_ART,
            ArtworkKey.DISPLAY_ICON,
            ArtworkKey.ART_URI,
            ArtworkKey.ALBUM_ART_URI,
            ArtworkKey.DISPLAY_ICON_URI,
            ArtworkKey.APP_ICON,
        )

        /**
         * Parses a persisted order (comma-separated enum names). Unknown and duplicate names
         * are dropped, keys missing from the list are appended in default order, and an
         * unparsable value falls back to the default. Orders persisted before the URI/icon
         * sources existed simply grow: their missing keys are appended.
         */
        fun parseOrder(raw: String?): List<ArtworkKey> {
            val names = raw.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val known = names
                .mapNotNull { name -> ArtworkKey.entries.firstOrNull { it.name.equals(name, ignoreCase = true) } }
                .distinct()
            return (known + DEFAULT_KEY_ORDER.filterNot { it in known }).ifEmpty { DEFAULT_KEY_ORDER }
        }

        fun serialize(order: List<ArtworkKey>): String = order.joinToString(",") { it.name }
    }
}