package dev.harrypulvirenti.fire2mqtt.data

import android.media.MediaMetadata
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ArtworkSettingsTest {

    @Test fun `default order is bitmaps, then uris, then the launcher icon`() {
        assertEquals(
            listOf(
                ArtworkKey.ART, ArtworkKey.ALBUM_ART, ArtworkKey.DISPLAY_ICON,
                ArtworkKey.ART_URI, ArtworkKey.ALBUM_ART_URI, ArtworkKey.DISPLAY_ICON_URI,
                ArtworkKey.APP_ICON,
            ),
            ArtworkSettings.DEFAULT_KEY_ORDER,
        )
    }

    @Test fun `metadata keys match the android media metadata constants`() {
        assertEquals(MediaMetadata.METADATA_KEY_ART, ArtworkKey.ART.metadataKey)
        assertEquals(MediaMetadata.METADATA_KEY_ALBUM_ART, ArtworkKey.ALBUM_ART.metadataKey)
        assertEquals(MediaMetadata.METADATA_KEY_DISPLAY_ICON, ArtworkKey.DISPLAY_ICON.metadataKey)
        assertEquals(MediaMetadata.METADATA_KEY_ART_URI, ArtworkKey.ART_URI.metadataKey)
        assertEquals(MediaMetadata.METADATA_KEY_ALBUM_ART_URI, ArtworkKey.ALBUM_ART_URI.metadataKey)
        assertEquals(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI, ArtworkKey.DISPLAY_ICON_URI.metadataKey)
        assertEquals("", ArtworkKey.APP_ICON.metadataKey)
    }

    @Test fun `kinds partition the sources into bitmaps, uris and the app icon`() {
        assertEquals(3, ArtworkKey.entries.count { it.kind == ArtworkKey.Kind.BITMAP })
        assertEquals(3, ArtworkKey.entries.count { it.kind == ArtworkKey.Kind.URI })
        assertEquals(
            listOf(ArtworkKey.APP_ICON),
            ArtworkKey.entries.filter { it.kind == ArtworkKey.Kind.APP_ICON },
        )
    }

    @Test fun `parse falls back to the default for null, blank or unknown input`() {
        assertEquals(ArtworkSettings.DEFAULT_KEY_ORDER, ArtworkSettings.parseOrder(null))
        assertEquals(ArtworkSettings.DEFAULT_KEY_ORDER, ArtworkSettings.parseOrder(""))
        assertEquals(ArtworkSettings.DEFAULT_KEY_ORDER, ArtworkSettings.parseOrder("nonsense"))
    }

    @Test fun `parse drops unknown names and appends missing keys in default order`() {
        assertEquals(
            listOf(ArtworkKey.ALBUM_ART, ArtworkKey.ART) + ArtworkSettings.DEFAULT_KEY_ORDER.drop(2),
            ArtworkSettings.parseOrder("album_art,bogus,art"),
        )
    }

    @Test fun `a pre-uri persisted order grows to the full seven keys`() {
        // Settings persisted by v0.10/v0.11 carry only the three bitmap names; the new
        // URI and icon sources must be appended, not lost.
        assertEquals(
            ArtworkSettings.DEFAULT_KEY_ORDER,
            ArtworkSettings.parseOrder("ART,ALBUM_ART,DISPLAY_ICON"),
        )
    }

    @Test fun `serialize round-trips through parse`() {
        val order = ArtworkSettings.DEFAULT_KEY_ORDER.reversed()
        assertEquals(order, ArtworkSettings.parseOrder(ArtworkSettings.serialize(order)))
    }
}