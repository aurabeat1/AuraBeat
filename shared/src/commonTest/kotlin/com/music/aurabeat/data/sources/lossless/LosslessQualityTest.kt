package com.music.aurabeat.data.sources.lossless

import com.music.aurabeat.data.settings.AppSettings
import com.music.aurabeat.data.settings.AudioQuality
import com.music.aurabeat.data.settings.permits
import com.music.aurabeat.data.sources.LosslessSource
import com.music.aurabeat.data.sources.SourceKind
import com.music.aurabeat.data.sources.SourceRegistry
import com.music.aurabeat.data.sources.SourceResolver
import com.music.aurabeat.data.sources.StreamFormat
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

    @Test
    fun tidalAtmosAndQobuzHiResFallbackChainsMatchMornye() {
        assertEquals(
            listOf("DOLBY_ATMOS", "HI_RES_LOSSLESS", "LOSSLESS"),
            LosslessProvider.Tidal.qualityFallbackChain(StreamRequest.DolbyAtmos, atmosAllowed = true),
        )
        assertEquals(
            listOf("DOLBY_ATMOS", "HI_RES_LOSSLESS", "LOSSLESS"),
            LosslessProvider.Tidal.qualityFallbackChain(StreamRequest.Lossless, atmosAllowed = true),
        )
        assertEquals(
            listOf("HI_RES_LOSSLESS", "LOSSLESS"),
            LosslessProvider.Tidal.qualityFallbackChain(StreamRequest.HiRes, atmosAllowed = true),
        )
        assertEquals(
            listOf("HI_RES_LOSSLESS", "LOSSLESS"),
            LosslessProvider.Tidal.qualityFallbackChain(StreamRequest.DolbyAtmos, atmosAllowed = false),
        )
        assertEquals(
            listOf("HIGH"),
            LosslessProvider.Tidal.qualityFallbackChain(StreamRequest.Capped(320), atmosAllowed = false),
        )

        val atmosBody = LosslessProvider.Tidal.atmosRequestBody("123456").toString()
        assertEquals("""{"id":"123456","endpoint":"manifests","formats":["EAC3_JOC"]}""", atmosBody)

        assertEquals(
            listOf("hi-res-max", "hi-res", "cd"),
            LosslessProvider.Qobuz.qualityFallbackChain(StreamRequest.HiRes),
        )
        assertEquals(
            listOf("hi-res-max", "hi-res", "cd"),
            LosslessProvider.Qobuz.qualityFallbackChain(StreamRequest.DolbyAtmos),
        )
        assertEquals(
            listOf("hi-res-max", "hi-res", "cd"),
            LosslessProvider.Qobuz.qualityFallbackChain(StreamRequest.Lossless),
        )
        assertEquals(
            listOf("cd"),
            LosslessProvider.Qobuz.qualityFallbackChain(StreamRequest.Capped(320)),
        )

        assertEquals(
            "https://music.apple.com/us/album/demo/123?i=456",
            LosslessProvider.AppleMusic.normalizeAppleTrackUrl("https://music.apple.com/us/album/demo/123?i=456&uo=4"),
        )
        assertEquals(
            "https://music.apple.com/us/song/456",
            LosslessProvider.AppleMusic.normalizeAppleTrackUrl("https://music.apple.com/us/song/456?uo=4"),
        )
        assertEquals(
            listOf("atmos", "alac", "aac"),
            LosslessProvider.AppleMusic.qualityFallbackChain(StreamRequest.DolbyAtmos, atmosAllowed = true),
        )
        assertEquals(
            listOf("alac", "aac"),
            LosslessProvider.AppleMusic.qualityFallbackChain(StreamRequest.Lossless, atmosAllowed = false),
        )
        assertEquals(
            listOf("eac3", "flac", "opus"),
            LosslessProvider.Amazon.qualityFallbackChain(StreamRequest.DolbyAtmos, atmosAllowed = true),
        )
        assertEquals(
            listOf("flac", "opus"),
            LosslessProvider.Amazon.qualityFallbackChain(StreamRequest.HiRes, atmosAllowed = true),
        )
    }

    @Test
    fun dashToHlsSelectsDolbyAtmosRenditionOverAac() {
        val mpd = """
            <MPD mediaPresentationDuration="PT0M10.000S">
              <Period>
                <AdaptationSet contentType="audio">
                  <Representation id="aac" bandwidth="128000" codecs="mp4a.40.2">
                    <SegmentTemplate timescale="1000" duration="10000" startNumber="1" initialization="https://cdn.example/aac-init.mp4" media="https://cdn.example/aac-${'$'}Number${'$'}.m4s"/>
                  </Representation>
                  <Representation id="atmos" bandwidth="768000" codecs="ec-3">
                    <SegmentTemplate timescale="1000" duration="10000" startNumber="1" initialization="https://cdn.example/atmos-init.mp4" media="https://cdn.example/atmos-${'$'}Number${'$'}.m4s"/>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val hls = DashToHls.convert(mpd)
        assertTrue(hls != null && "atmos-init.mp4" in hls && "atmos-1.m4s" in hls)
    }

    @Test
    fun parsesHighestSampleRateFromDashManifestAndRanksHiResCorrectly() {
        val mpd = """
            <MPD>
              <Period>
                <AdaptationSet contentType="audio">
                  <Representation id="flac-96" audioSamplingRate="96000" codecs="flac" />
                  <Representation id="flac-192" audioSamplingRate="192000" codecs="flac" />
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        assertEquals(192_000, LosslessProvider.parseMaxSampleRateHz(mpd))
        assertNull(LosslessProvider.parseMaxSampleRateHz("<MPD />"))

        val cd = StreamFormat(codec = "flac", bitDepth = 16, sampleRateHz = 44_100)
        val hiRes96 = StreamFormat(codec = "flac", bitDepth = 24, sampleRateHz = 96_000)
        val hiRes192 = StreamFormat(codec = "flac", bitDepth = 24, sampleRateHz = 192_000)
        val atmos = StreamFormat(codec = "eac3-joc", sampleRateHz = 48_000)

        assertTrue(SourceResolver.isBetter(hiRes192, hiRes96))
        assertTrue(SourceResolver.isBetter(hiRes96, cd))
        assertFalse(SourceResolver.isBetter(hiRes96, hiRes192))
        assertTrue(SourceResolver.isBetter(atmos, hiRes192))
        assertTrue(SourceResolver.worthSwapping(atmos, StreamFormat(codec = "opus", kbps = 160)))
        assertFalse(SourceResolver.worthSwapping(hiRes192, atmos))
    }
}
