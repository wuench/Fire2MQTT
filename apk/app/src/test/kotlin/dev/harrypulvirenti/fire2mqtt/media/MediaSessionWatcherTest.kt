package dev.harrypulvirenti.fire2mqtt.media

import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import io.mockk.every
import io.mockk.mockk
import dev.harrypulvirenti.fire2mqtt.data.ArtworkKey
import dev.harrypulvirenti.fire2mqtt.data.ArtworkSettings
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MediaSessionWatcherTest {

    private fun controller(state: Int, pkg: String): MediaController {
        val ps = mockk<PlaybackState> { every { this@mockk.state } returns state }
        return mockk { every { playbackState } returns ps; every { packageName } returns pkg }
    }

    @Test fun `playing foreground session wins over a background none session`() {
        // The real Crunchyroll bug: Alexa/Vizzini sit at STATE_NONE and used to clobber it.
        val crunchyroll = controller(PlaybackState.STATE_PLAYING, "com.crunchyroll.crunchyroid")
        val alexa = controller(PlaybackState.STATE_NONE, "com.amazon.alexamediaplayer")
        val vizzini = controller(PlaybackState.STATE_NONE, "com.amazon.vizzini")

        val primary = MediaSessionWatcher.selectPrimary(listOf(alexa, vizzini, crunchyroll))

        assertEquals("com.crunchyroll.crunchyroid", primary?.packageName)
    }

    @Test fun `playing outranks paused`() {
        val playing = controller(PlaybackState.STATE_PLAYING, "a")
        val paused = controller(PlaybackState.STATE_PAUSED, "b")
        assertEquals("a", MediaSessionWatcher.selectPrimary(listOf(paused, playing))?.packageName)
    }

    @Test fun `no sessions selects nothing`() {
        assertNull(MediaSessionWatcher.selectPrimary(emptyList()))
    }

    @Test fun `state priority ranks playing above paused above stopped above none`() {
        assertTrue(
            MediaSessionWatcher.statePriority(PlaybackState.STATE_PLAYING) >
                MediaSessionWatcher.statePriority(PlaybackState.STATE_PAUSED)
        )
        assertTrue(
            MediaSessionWatcher.statePriority(PlaybackState.STATE_PAUSED) >
                MediaSessionWatcher.statePriority(PlaybackState.STATE_STOPPED)
        )
        assertTrue(
            MediaSessionWatcher.statePriority(PlaybackState.STATE_STOPPED) >
                MediaSessionWatcher.statePriority(PlaybackState.STATE_NONE)
        )
    }

    private fun meta(vararg pairs: Pair<String, String>): (String) -> String? = mapOf(*pairs)::get

    @Test fun `title prefers TITLE and falls back to DISPLAY_TITLE`() {
        assertEquals("T", MediaSessionWatcher.titleFrom(meta(
            MediaMetadata.METADATA_KEY_TITLE to "T",
            MediaMetadata.METADATA_KEY_DISPLAY_TITLE to "D",
        )))
        assertEquals("D", MediaSessionWatcher.titleFrom(meta(
            MediaMetadata.METADATA_KEY_TITLE to " ",
            MediaMetadata.METADATA_KEY_DISPLAY_TITLE to "D",
        )))
        assertNull(MediaSessionWatcher.titleFrom(meta()))
    }

    @Test fun `artist falls back to album artist then display subtitle`() {
        assertEquals("A", MediaSessionWatcher.artistFrom(meta(
            MediaMetadata.METADATA_KEY_ARTIST to "A",
            MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE to "S",
        )))
        assertEquals("AA", MediaSessionWatcher.artistFrom(meta(
            MediaMetadata.METADATA_KEY_ALBUM_ARTIST to "AA",
            MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE to "S",
        )))
        assertEquals("The Series", MediaSessionWatcher.artistFrom(meta(
            MediaMetadata.METADATA_KEY_TITLE to "The Episode",
            MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE to "The Series",
        )))
    }

    @Test fun `display subtitle that repeats the title is not used as artist`() {
        assertNull(MediaSessionWatcher.artistFrom(meta(
            MediaMetadata.METADATA_KEY_DISPLAY_TITLE to "Same",
            MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE to "Same",
        )))
    }

    @Test fun `series name falls back to the description subtitle`() {
        // HBO Max series: dumpsys shows `description=Every Little Thing She Does, War, null`.
        assertEquals("War", MediaSessionWatcher.artistFrom(
            meta(MediaMetadata.METADATA_KEY_TITLE to "Every Little Thing She Does"),
            descriptionSubtitle = "War",
        ))
        // Movie: empty subtitle, no artist.
        assertNull(MediaSessionWatcher.artistFrom(
            meta(MediaMetadata.METADATA_KEY_TITLE to "The Departed"),
            descriptionSubtitle = "",
        ))
    }

    @Test fun `description subtitle that is just the album is not used as artist`() {
        assertNull(MediaSessionWatcher.artistFrom(
            meta(
                MediaMetadata.METADATA_KEY_TITLE to "Track",
                MediaMetadata.METADATA_KEY_ALBUM to "Album",
            ),
            descriptionSubtitle = "Album",
        ))
    }

    @Test fun `resolveArtwork walks the order and stops at the first usable hit`() {
        val order = listOf(ArtworkKey.ART, ArtworkKey.ALBUM_ART, ArtworkKey.ART_URI)
        val resolved = mutableListOf<ArtworkKey>()
        val hit = MediaSessionWatcher.resolveArtwork(
            order = order,
            isUsable = { it.isNotBlank() },
            resolve = { key ->
                resolved += key
                if (key == ArtworkKey.ALBUM_ART) "album" else null
            },
        )
        assertEquals("album", hit)
        assertEquals(listOf(ArtworkKey.ART, ArtworkKey.ALBUM_ART), resolved)
    }

    @Test fun `resolveArtwork skips a throwing source and keeps walking`() {
        val order = listOf(ArtworkKey.ART, ArtworkKey.ART_URI, ArtworkKey.APP_ICON)
        val resolved = mutableListOf<ArtworkKey>()
        val hit = MediaSessionWatcher.resolveArtwork(
            order = order,
            isUsable = { it.isNotBlank() },
            resolve = { key ->
                resolved += key
                when (key) {
                    ArtworkKey.ART -> throw IllegalStateException("provider hiccup")
                    ArtworkKey.APP_ICON -> "icon"
                    else -> null
                }
            },
        )
        assertEquals("icon", hit)
        assertEquals(order, resolved)
    }

    @Test fun `resolveArtwork returns null when every source comes up empty`() {
        val order = ArtworkSettings.DEFAULT_KEY_ORDER
        val resolved = mutableListOf<ArtworkKey>()
        assertNull(
            MediaSessionWatcher.resolveArtwork(
                order = order,
                isUsable = { it.isNotBlank() },
                resolve = { key ->
                    resolved += key
                    null
                },
            ),
        )
        assertEquals(order, resolved)
    }

    @Test fun `artwork emission guard skips identical hashes and the first empty result`() {
        // First emission is empty: skipped so retained art survives an app restart.
        assertFalse(MediaSessionWatcher.artworkEmissionChanged("", null, false))
        // Once something was emitted, a clear is published.
        assertTrue(MediaSessionWatcher.artworkEmissionChanged("", "ab12", true))
        // Identical hash: never republished.
        assertFalse(MediaSessionWatcher.artworkEmissionChanged("ab12", "ab12", true))
        // New art: published.
        assertTrue(MediaSessionWatcher.artworkEmissionChanged("cd34", "ab12", true))
        // First real artwork: published even though nothing was emitted yet.
        assertTrue(MediaSessionWatcher.artworkEmissionChanged("cd34", null, false))
    }

    @Test fun `metadata debug probes the six artwork fields`() {
        assertEquals(
            listOf("ART", "ALBUM_ART", "DISPLAY_ICON", "ART_URI", "ALBUM_ART_URI", "DISPLAY_ICON_URI"),
            MediaSessionWatcher.METADATA_DEBUG_FIELDS.map { it.wireName },
        )
        assertEquals(3, MediaSessionWatcher.METADATA_DEBUG_FIELDS.count { it.bitmap })
    }

    @Test fun `metadata debug dump shapes present fields and sorts keys`() {
        val payload = MediaSessionWatcher.metadataDebugPayload(
            keys = setOf(
                MediaMetadata.METADATA_KEY_TITLE,
                MediaMetadata.METADATA_KEY_ART,
                MediaMetadata.METADATA_KEY_DISPLAY_TITLE,
            ),
            bitmapDim = { key ->
                when (key) {
                    MediaMetadata.METADATA_KEY_ART -> "512x512"
                    MediaMetadata.METADATA_KEY_DISPLAY_ICON -> "120x120"
                    else -> null
                }
            },
            uri = { key ->
                if (key == MediaMetadata.METADATA_KEY_ART_URI) "content://media/external/video/media/42" else null
            },
            session = "org.smarttube.stable",
        )
        assertEquals("org.smarttube.stable", payload.session)
        assertEquals(
            listOf(
                MediaMetadata.METADATA_KEY_ART,
                MediaMetadata.METADATA_KEY_DISPLAY_TITLE,
                MediaMetadata.METADATA_KEY_TITLE,
            ),
            payload.keys,
        )
        assertEquals(mapOf("ART" to "512x512", "DISPLAY_ICON" to "120x120"), payload.bitmaps)
        assertEquals(mapOf("ART_URI" to "content://media/external/video/media/42"), payload.uris)
    }

    @Test fun `metadata debug dump omits absent and blank fields`() {
        val payload = MediaSessionWatcher.metadataDebugPayload(
            keys = emptySet(),
            bitmapDim = { key -> if (key == MediaMetadata.METADATA_KEY_ALBUM_ART) " " else null },
            uri = { key -> if (key == MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI) "" else null },
            session = "a",
        )
        assertTrue(payload.keys.isEmpty())
        assertTrue(payload.bitmaps.isEmpty())
        assertTrue(payload.uris.isEmpty())
    }

    @Test fun `icon fallback prefers the session package, else the foreground app`() {
        assertEquals(
            "com.silicondust.view",
            MediaSessionWatcher.iconFallbackPackage("com.silicondust.view", "com.other.app"),
        )
        assertEquals("com.silicondust.view", MediaSessionWatcher.iconFallbackPackage("", "com.silicondust.view"))
        assertEquals("com.silicondust.view", MediaSessionWatcher.iconFallbackPackage(null, "com.silicondust.view"))
    }

    @Test fun `icon fallback rejects launchers, our own package and blanks`() {
        // The home screen must clear artwork, not frame it with the Fire TV launcher icon.
        assertNull(MediaSessionWatcher.iconFallbackPackage("com.amazon.tv.launcher", null))
        assertNull(MediaSessionWatcher.iconFallbackPackage(null, "com.google.android.apps.tv.launcherx"))
        assertNull(
            MediaSessionWatcher.iconFallbackPackage(
                "dev.harrypulvirenti.fire2mqtt",
                "dev.harrypulvirenti.fire2mqtt",
            ),
        )
        assertNull(MediaSessionWatcher.iconFallbackPackage("", " "))
        assertNull(MediaSessionWatcher.iconFallbackPackage(null, null))
    }
}
