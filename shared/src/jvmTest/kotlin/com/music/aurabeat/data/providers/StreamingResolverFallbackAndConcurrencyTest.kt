package com.music.aurabeat.data.providers

import com.music.aurabeat.data.providers.core.AudioQualityTier
import com.music.aurabeat.data.providers.core.MusicProvider
import com.music.aurabeat.data.providers.core.PlaybackCapabilities
import com.music.aurabeat.data.providers.core.PlaybackGenerationGuard
import com.music.aurabeat.data.providers.core.PlaybackSource
import com.music.aurabeat.data.providers.core.ProviderCapability
import com.music.aurabeat.data.providers.core.ProviderConfig
import com.music.aurabeat.data.providers.core.ProviderConnectionResult
import com.music.aurabeat.data.providers.core.ProviderDescriptor
import com.music.aurabeat.data.providers.core.ProviderError
import com.music.aurabeat.data.providers.core.ProviderManager
import com.music.aurabeat.data.providers.core.ProviderResult
import com.music.aurabeat.data.providers.core.ProviderTestStatus
import com.music.aurabeat.data.providers.core.ProviderTrack
import com.music.aurabeat.data.providers.streaming.StreamingResolver
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock

class StreamingResolverFallbackAndConcurrencyTest {

    private class FakeProvider(
        id: String,
        private val requiresAuth: Boolean = false,
        private val authed: Boolean = true,
        private val tracks: List<ProviderTrack> = emptyList(),
        private val streamFn: suspend (String, AudioQualityTier) -> ProviderResult<PlaybackSource>,
    ) : MusicProvider {
        override val descriptor = ProviderDescriptor(
            id = id,
            displayName = id.uppercase(),
            version = "1.0.0",
            origin = "mock",
            capabilities = setOf(ProviderCapability.METADATA_SEARCH, ProviderCapability.STREAM_AUDIO),
            supportedFormats = setOf("flac", "aac", "mp3"),
            requiresAuth = requiresAuth,
        )

        override suspend fun initialize(config: ProviderConfig): ProviderResult<Unit> = ProviderResult.Success(Unit)
        override suspend fun dispose() = Unit
        override fun isAuthenticated(): Boolean = authed
        override suspend fun testConnection() = ProviderConnectionResult(true, ProviderTestStatus.PASS)
        override suspend fun searchTracks(query: String, limit: Int, requestId: String?) = ProviderResult.Success(tracks)
        override suspend fun getStream(trackId: String, requestedQuality: AudioQualityTier, requestId: String?) =
            streamFn(trackId, requestedQuality)
        override fun getPlaybackCapabilities() = PlaybackCapabilities(
            canStream = true,
            supportedCodecs = setOf("flac", "aac", "mp3"),
            requiresActiveAuth = requiresAuth,
        )
    }

    private val targetTrack = ProviderTrack(
        internalId = "p1:1",
        providerId = "p1",
        providerTrackId = "1",
        title = "Evergreen",
        artists = listOf("Omar Apollo"),
        album = "Ivory",
        durationMs = 216_000L,
        isrc = "USWB12201234",
        explicit = false,
    )

    @Test
    fun fallsBackWhenPrimaryReturnsExpiredOrPreviewOrDrmOrUnsupportedStream() = runBlocking {
        val now = Clock.System.now().toEpochMilliseconds()
        val badCases = listOf(
            PlaybackSource("p1", "1", "https://cdn/expired.flac", codec = "flac", expiresAtEpochMs = now - 5_000L),
            PlaybackSource("p1", "1", "https://cdn/preview.mp3", codec = "mp3", isPreview = true),
            PlaybackSource("p1", "1", "https://cdn/drm.mp4", codec = "aac", drmRequired = true),
            PlaybackSource("p1", "1", "https://cdn/bad", mimeType = "text/html"),
            PlaybackSource("p1", "1", ""),
        )
        for (bad in badCases) {
            val mgr = ProviderManager()
            val goodMatch = targetTrack.copy(internalId = "p2:99", providerId = "p2", providerTrackId = "99")
            mgr.registerProvider(FakeProvider("p1", tracks = listOf(targetTrack)) { _, _ -> ProviderResult.Success(bad) }, priority = 1)
            mgr.registerProvider(
                FakeProvider("p2", tracks = listOf(goodMatch)) { id, _ ->
                    ProviderResult.Success(PlaybackSource("p2", id, "https://cdn/good.flac", codec = "flac", sampleRateHz = 44100, bitDepth = 16))
                },
                priority = 2,
            )
            mgr.initializeAllProviders()
            val resolver = StreamingResolver(mgr)
            val outcome = resolver.resolve(targetTrack, AudioQualityTier.LOSSLESS).getOrNull()!!
            assertEquals("p2", outcome.selectedProviderId)
            assertTrue(outcome.fallbackUsed)
            assertEquals(AudioQualityTier.LOSSLESS, outcome.source.qualityTier)
        }
    }

    @Test
    fun fallbackSkipsUnauthorizedPrimaryAndRefusesWrongRecording() {
        runBlocking {
            val mgr = ProviderManager()
            val wrongRemix = targetTrack.copy(
                internalId = "p2:bad",
                providerId = "p2",
                providerTrackId = "bad",
                title = "Evergreen (Remix)",
                isrc = null,
            )
            mgr.registerProvider(
                FakeProvider("p1", requiresAuth = true, authed = false, tracks = listOf(targetTrack)) { _, _ ->
                    ProviderResult.Failure(ProviderError.Unauthorized("p1", "Not logged in"))
                },
                priority = 1,
            )
            mgr.registerProvider(
                FakeProvider("p2", tracks = listOf(wrongRemix)) { id, _ ->
                    ProviderResult.Success(PlaybackSource("p2", id, "https://cdn/remix.flac", codec = "flac"))
                },
                priority = 2,
            )
            mgr.initializeAllProviders()
            val resolver = StreamingResolver(mgr)
            val res = resolver.resolve(targetTrack)
            assertTrue(res.isFailure, "Must refuse wrong recording during fallback")
            assertIs<ProviderError.IdentityMismatch>(res.errorOrNull())
        }
    }

    @Test
    fun startupVerifierFailureTriggersFallbackToNextProvider() = runBlocking {
        val mgr = ProviderManager()
        val goodMatch = targetTrack.copy(internalId = "p2:2", providerId = "p2", providerTrackId = "2")
        mgr.registerProvider(
            FakeProvider("p1", tracks = listOf(targetTrack)) { id, _ ->
                ProviderResult.Success(PlaybackSource("p1", id, "https://cdn/broken.aac", codec = "aac"))
            },
            priority = 1,
        )
        mgr.registerProvider(
            FakeProvider("p2", tracks = listOf(goodMatch)) { id, _ ->
                ProviderResult.Success(PlaybackSource("p2", id, "https://cdn/working.aac", codec = "aac", bitrateKbps = 256))
            },
            priority = 2,
        )
        mgr.initializeAllProviders()
        val resolver = StreamingResolver(mgr)
        val outcome = resolver.resolve(
            targetTrack,
            startupVerifier = { src ->
                if ("broken" in src.streamUrl) {
                    ProviderResult.Failure(ProviderError.InvalidResponse("player", "Decoder failed"))
                } else {
                    ProviderResult.Success(Unit)
                }
            },
        ).getOrNull()!!
        assertEquals("p2", outcome.selectedProviderId)
        assertTrue(outcome.fallbackUsed)
    }

    @Test
    fun generationGuardRejectsStaleAsyncPlaybackResponses() = runBlocking {
        val guard = PlaybackGenerationGuard()
        val mgr = ProviderManager()
        mgr.registerProvider(
            FakeProvider("p1", tracks = listOf(targetTrack)) { id, _ ->
                delay(50L)
                ProviderResult.Success(PlaybackSource("p1", id, "https://cdn/slow.aac", codec = "aac"))
            },
            priority = 1,
        )
        mgr.initializeAllProviders()
        val resolver = StreamingResolver(mgr, generationGuard = guard)

        val gen1 = resolver.startNewPlaybackGeneration()
        val slow = async { resolver.resolve(targetTrack, generationToken = gen1) }
        delay(10L)
        val gen2 = resolver.startNewPlaybackGeneration()
        val staleResult = slow.await()
        assertTrue(staleResult.isFailure)
        assertIs<ProviderError.Cancelled>(staleResult.errorOrNull())
        assertTrue(guard.isCurrent(gen2))
    }

    @Test
    fun concurrentSearchesIsolateFailures() = runBlocking {
        val mgr = ProviderManager()
        mgr.registerProvider(
            FakeProvider("ok", tracks = listOf(targetTrack)) { _, _ -> ProviderResult.Failure(ProviderError.NotFound("ok", "n/a")) },
        )
        mgr.registerProvider(
            FakeProvider("boom", tracks = emptyList()) { _, _ -> ProviderResult.Failure(ProviderError.NotFound("boom", "n/a")) },
        )
        mgr.initializeAllProviders()
        val results = (1..8).map { async { mgr.searchAllProviders("evergreen $it") } }.awaitAll()
        assertEquals(8, results.size)
        assertTrue(results.all { it["ok"]?.isSuccess == true })
    }
}
