package dev.harrypulvirenti.fire2mqtt.data

import android.media.MediaMetadata
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ArtworkSettingsTest {

    @Test fun `default order is track art, album art, display icon`() {
        assertEquals(
            listOf(ArtworkKey.ART, ArtworkKey.ALBUM_ART, ArtworkKey.DISPLAY_ICON),
            ArtworkSettings.DEFAULT_KEY_ORDER,
        )
    }

    @Test fun `metadata keys match the android media metadata constants`() {
        assertEquals(MediaMetadata.METADATA_KEY_ART, ArtworkKey.ART.metadataKey)
        assertEquals(MediaMetadata.METADATA_KEY_ALBUM_ART, ArtworkKey.ALBUM_ART.metadataKey)
        assertEquals(MediaMetadata.METADATA_KEY_DISPLAY_ICON, ArtworkKey.DISPLAY_ICON.metadataKey)
    }

    @Test fun `parse falls back to the default for null, blank or unknown input`() {
        assertEquals(ArtworkSettings.DEFAULT_KEY_ORDER, ArtworkSettings.parseOrder(null))
        assertEquals(ArtworkSettings.DEFAULT_KEY_ORDER, ArtworkSettings.parseOrder(""))
        assertEquals(ArtworkSettings.DEFAULT_KEY_ORDER, ArtworkSettings.parseOrder("nonsense"))
    }

    @Test fun `parse drops unknown names and appends missing keys in default order`() {
        assertEquals(
            listOf(ArtworkKey.ALBUM_ART, ArtworkKey.ART, ArtworkKey.DISPLAY_ICON),
            ArtworkSettings.parseOrder("album_art,bogus,art"),
        )
    }

    @Test fun `serialize round-trips through parse`() {
        val order = listOf(ArtworkKey.DISPLAY_ICON, ArtworkKey.ART, ArtworkKey.ALBUM_ART)
        assertEquals(order, ArtworkSettings.parseOrder(ArtworkSettings.serialize(order)))
    }
}