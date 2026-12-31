package com.music.aurabeat.desktop

import com.music.aurabeat.data.model.Song
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopUnifiedProvidersTest {

    @Test
    fun defaultConfigsIncludeAllTenMornyeUnifiedProviders() {
        val defaults = DesktopUnifiedProviders.defaultConfigs()
        assertEquals(10, defaults.size)
        val sc = defaults.first { it.id == DesktopUnifiedProviders.SOUNDCLOUD_ID }
        assertTrue(sc.enabled)
        assertTrue(sc.isComplete)
        assertTrue(DesktopUnifiedProviders.isPlayable(sc))
        assertTrue(DesktopSourceRegistry.permits(DesktopAudioQuality.HIGH, sc))
        assertTrue(DesktopSourceRegistry.permits(DesktopAudioQuality.LOSSLESS, sc))

        val jf = defaults.first { it.id == DesktopUnifiedProviders.JELLYFIN_ID }
        assertFalse(jf.enabled)
        assertTrue(DesktopUnifiedProviders.needsUserServerConfig(jf))
        assertFalse(DesktopUnifiedProviders.isPlayable(jf))

        val dz = defaults.first { it.id == DesktopUnifiedProviders.DEEZER_ID }
        assertFalse(DesktopUnifiedProviders.isPlayable(dz))
        assertFalse(DesktopSourceRegistry.permits(DesktopAudioQuality.LOSSLESS, dz))

        // Verify inSourceOrder keeps all 10 unified providers alongside YouTube & JioSaavn.
        val all = defaults + listOf(
            DesktopSourceConfig("jiosaavn", DesktopSourceKind.JIOSAAVN),
            DesktopSourceConfig("youtube", DesktopSourceKind.YOUTUBE),
        )
        val ordered = all.inSourceOrder()
        assertEquals(12, ordered.size)
        assertTrue(ordered.any { it.id == DesktopUnifiedProviders.SOUNDCLOUD_ID })
        assertTrue(ordered.any { it.id == DesktopUnifiedProviders.JELLYFIN_ID })
        assertEquals("youtube", ordered.last().id)
    }

    @Test
    fun trackKeyRoundTripsAndExcludesFromYouTubeOriginal() {
        val key = DesktopUnifiedProviders.trackKey("soundcloud", "123456")
        val ref = assertNotNull(DesktopUnifiedProviders.parseTrack(key))
        assertEquals("soundcloud", ref.providerId)
        assertEquals("123456", ref.trackId)
        assertNull(DesktopUnifiedProviders.parseTrack("plain-youtube-id"))

        val song = Song(
            videoId = key,
            title = "Test",
            artist = "Artist",
            thumbnailUrl = null,
            durationText = "3:00",
            fromAutoplay = false,
        )
        assertFalse(DesktopSourceRegistry.hasYouTubeOriginal(song))
    }
}
