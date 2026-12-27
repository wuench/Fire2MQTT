package dev.harrypulvirenti.fire2mqtt.data

import android.media.MediaMetadata
import androidx.annotation.StringRes
import dev.harrypulvirenti.fire2mqtt.R

/**
 * MediaSession metadata keys the watcher tries, in order, when looking for
 * album art. The order is user-adjustable on the setup dashboard and persisted
 * via [SettingsRepository].
 *
 * Only the Bitmap keys are used: the matching `*_URI` keys point at other
 * apps' content providers and can throw SecurityException on Fire OS, which
 * the bitmap keys never do.
 */
enum class ArtworkKey(val metadataKey: String, @StringRes val labelRes: Int) {
    ART(MediaMetadata.METADATA_KEY_ART, R.string.artwork_key_art),
    ALBUM_ART(MediaMetadata.METADATA_KEY_ALBUM_ART, R.string.artwork_key_album_art),
    DISPLAY_ICON(MediaMetadata.METADATA_KEY_DISPLAY_ICON, R.string.artwork_key_display_icon),
}

/** Artwork extraction settings: which [ArtworkKey] wins when a session carries several. */
data class ArtworkSettings(
    val keyOrder: List<ArtworkKey> = DEFAULT_KEY_ORDER,
) {
    companion object {
        /** Default: track art first, then album art, then display icon. */
        val DEFAULT_KEY_ORDER = listOf(ArtworkKey.ART, ArtworkKey.ALBUM_ART, ArtworkKey.DISPLAY_ICON)

        /**
         * Parses a persisted order (comma-separated enum names). Unknown and duplicate names
         * are dropped, keys missing from the list are appended in default order, and an
         * unparsable value falls back to the default.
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