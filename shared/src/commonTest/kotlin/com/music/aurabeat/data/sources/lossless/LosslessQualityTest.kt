package com.music.aurabeat.data.sources.lossless

import com.music.aurabeat.data.settings.AppSettings
import com.music.aurabeat.data.settings.AudioQuality
import com.music.aurabeat.data.settings.permits
import com.music.aurabeat.data.sources.LosslessSource
import com.music.aurabeat.data.sources.SourceKind
import com.music.aurabeat.data.sources.SourceRegistry
import com.music.aurabeat.data.sources.SourceResolver
import com.music.aurabeat.data.sources.StreamRequest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LosslessQualityTest {

    private val wifiBefore = AppSettings.audioQualityWifi.value
    private val cellularBefore = AppSettings.audioQualityCellular.value
    private val meteredBefore = AppSettings.meteredConnection.value
    private val overrideBefore = AppSettings.streamCeilingOverride.value

    @AfterTest
    fun tearDown() {
        AppSettings.audioQualityWifi.value = wifiBefore
        AppSettings.audioQualityCellular.value = cellularBefore
        AppSettings.meteredConnection.value = meteredBefore
        AppSettings.streamCeilingOverride.value = overrideBefore
    }

    @Test
    fun hiResAndDolbyPermitAllSourcesAndMapToDedicatedRequests() {
        AppSettings.meteredConnection.value = false
        AppSettings.streamCeilingOverride.value = null

        listOf(AudioQuality.HI_RES_LOSSLESS, AudioQuality.DOLBY_ATMOS).forEach { quality ->
            assertTrue(quality.allowsLossless, quality.name)
            SourceKind.entries.forEach { kind ->
                assertTrue(quality.permits(kind), "${quality.name} -> ${kind.name}")
            }
        }

        AppSettings.audioQualityWifi.value = AudioQuality.HI_RES_LOSSLESS
        assertEquals(StreamRequest.HiRes, SourceResolver.requestForNow())
        assertTrue(SourceResolver.requestForNow().wantsLossless)

        AppSettings.audioQualityWifi.value = AudioQuality.DOLBY_ATMOS
        assertEquals(StreamRequest.DolbyAtmos, SourceResolver.requestForNow())
        assertTrue(SourceResolver.requestForNow().wantsLossless)

        AppSettings.audioQualityWifi.value = AudioQuality.LOSSLESS
        assertEquals(StreamRequest.Lossless, SourceResolver.requestForNow())
        assertTrue(SourceResolver.requestForNow().wantsLossless)
    }

    @Test
    fun ceilingOverrideCapsHiResAndDolby() {
        AppSettings.meteredConnection.value = false
        AppSettings.streamCeilingOverride.value = AudioQuality.MEDIUM

        AppSettings.audioQualityWifi.value = AudioQuality.HI_RES_LOSSLESS
        assertEquals(AudioQuality.MEDIUM, AppSettings.effectiveAudioQuality)

        AppSettings.audioQualityWifi.value = AudioQuality.DOLBY_ATMOS
        assertEquals(AudioQuality.MEDIUM, AppSettings.effectiveAudioQuality)
    }

    @Test
    fun detectsDolbyCodecsInManifestText() {
        assertEquals("eac3-joc", LosslessProvider.detectDolbyCodec("ec-3"))
        assertEquals("eac3-joc", LosslessProvider.detectDolbyCodec("codecs=\"eac3\""))
        assertEquals("eac3-joc", LosslessProvider.detectDolbyCodec("audio/eac3-joc"))
        assertEquals("eac3-joc", LosslessProvider.detectDolbyCodec("audio/e-ac-3"))
        assertEquals("ac4", LosslessProvider.detectDolbyCodec("ac-4"))
        assertEquals("ac4", LosslessProvider.detectDolbyCodec("audio/ac4"))
        assertNull(LosslessProvider.detectDolbyCodec("audio/flac"))
        assertNull(LosslessProvider.detectDolbyCodec("mp4a.40.2"))
        assertFalse(StreamRequest.Best.wantsLossless)
        assertFalse(StreamRequest.Capped(320).wantsLossless)
    }

    @Test
    fun registersAllBuiltInLosslessProviders() {
        val expected = listOf(
            LosslessProvider.Tidal to SourceKind.TIDAL,
            LosslessProvider.Qobuz to SourceKind.QOBUZ,
            LosslessProvider.AppleMusic to SourceKind.APPLE_MUSIC,
            LosslessProvider.Amazon to SourceKind.AMAZON,
            LosslessProvider.Deezer to SourceKind.DEEZER,
        )
        assertEquals(expected.map { it.first }, LosslessProvider.all)
        expected.forEach { (provider, kind) ->
            assertTrue(kind.isLossless, kind.name)
            assertEquals(1, kind.rank, kind.name)
            assertEquals(provider, LosslessSource.providerFor(kind))
            assertEquals(kind, LosslessSource.kindOf(provider))
        }
        val seeded = SourceRegistry.sourcesForInit(emptyList(), forceJioSaavnOff = true)
        expected.forEach { (_, kind) ->
            val cfg = seeded.single { it.kind == kind }
            assertFalse(cfg.enabled, "${kind.name} should default to disabled")
        }
    }
}
