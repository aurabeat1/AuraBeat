package com.music.aurabeat.data.sources.lossless

import com.music.aurabeat.data.NerdStats
import com.music.aurabeat.data.QualityDisplay
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProviderVerificationCoordinatorTest {

    private val store = mutableMapOf<String, String?>()

    @BeforeTest
    fun setUp() {
        ProviderVerificationCoordinator.resetForTest()
        LosslessStore.read = { store[it] }
        LosslessStore.write = { k, v -> store[k] = v }
        store.clear()
        LosslessProvider.all.forEach { it.session.forget() }
    }

    @AfterTest
    fun tearDown() {
        ProviderVerificationCoordinator.resetForTest()
        LosslessProvider.all.forEach { it.session.forget() }
        store.clear()
        LosslessStore.read = { null }
        LosslessStore.write = { _, _ -> }
    }

    @Test
    fun verifiesProvidersStrictlySequentiallyInOrder() = runBlocking {
        val order = mutableListOf<String>()
        var inFlight = 0
        var maxInFlight = 0
        val providers = listOf(LosslessProvider.Tidal, LosslessProvider.Qobuz, LosslessProvider.AppleMusic)

        ProviderVerificationCoordinator.verifySession = { provider ->
            inFlight++
            if (inFlight > maxInFlight) maxInFlight = inFlight
            order += "start:${provider.id}"
            delay(10)
            order += "end:${provider.id}"
            inFlight--
            "https://api.zarz.moe/v2/challenge?id=${provider.id}"
        }

        ProviderVerificationCoordinator.verifyAllSequentially(
            providers = providers,
            isConfigured = { true },
            force = true,
        )

        assertEquals(1, maxInFlight, "providers must never verify concurrently")
        assertEquals(
            listOf(
                "start:tidal", "end:tidal",
                "start:qobuz", "end:qobuz",
                "start:apple-music", "end:apple-music",
            ),
            order,
        )
        providers.forEach { p ->
            assertEquals(
                ProviderVerificationStatus.AUTHENTICATION_REQUIRED,
                ProviderVerificationCoordinator.stateOf(p)?.status,
            )
        }
    }

    @Test
    fun marksUnavailableAndFailedSeparatelyAndContinuesCycle() = runBlocking {
        val providers = listOf(LosslessProvider.Tidal, LosslessProvider.Qobuz, LosslessProvider.Amazon)
        ProviderVerificationCoordinator.verifySession = { provider ->
            when (provider) {
                LosslessProvider.Tidal -> throw ZarzException("HTTP 503 service unavailable")
                LosslessProvider.Qobuz -> throw ZarzException("network reset")
                else -> "https://api.zarz.moe/v2/challenge?id=amazon"
            }
        }

        ProviderVerificationCoordinator.verifyAllSequentially(
            providers = providers,
            isConfigured = { true },
            force = true,
        )

        assertEquals(
            ProviderVerificationStatus.TEMPORARILY_UNAVAILABLE,
            ProviderVerificationCoordinator.stateOf(LosslessProvider.Tidal)?.status,
        )
        assertEquals(
            ProviderVerificationStatus.FAILED,
            ProviderVerificationCoordinator.stateOf(LosslessProvider.Qobuz)?.status,
        )
        assertEquals(
            ProviderVerificationStatus.AUTHENTICATION_REQUIRED,
            ProviderVerificationCoordinator.stateOf(LosslessProvider.Amazon)?.status,
        )
    }

    @Test
    fun respectsCooldownToAvoidRepeatedAuthenticationLoops() = runBlocking {
        var now = 1_000_000L
        var calls = 0
        ProviderVerificationCoordinator.clockMs = { now }
        ProviderVerificationCoordinator.verifySession = {
            calls++
            "https://api.zarz.moe/v2/challenge?id=loop"
        }

        val providers = listOf(LosslessProvider.Qobuz)
        ProviderVerificationCoordinator.verifyAllSequentially(providers = providers, isConfigured = { true })
        assertEquals(1, calls)

        // Immediately re-running should be skipped by AUTH_REQUIRED cooldown.
        ProviderVerificationCoordinator.verifyAllSequentially(providers = providers, isConfigured = { true })
        assertEquals(1, calls)

        // Advancing past cooldown allows one new check.
        now += ProviderVerificationCoordinator.AUTH_REQUIRED_COOLDOWN_MS + 1L
        ProviderVerificationCoordinator.verifyAllSequentially(providers = providers, isConfigured = { true })
        assertEquals(2, calls)
    }

    @Test
    fun unconfiguredProviderIsMarkedNotConfiguredWithoutCallingNetwork() = runBlocking {
        var called = false
        ProviderVerificationCoordinator.verifySession = {
            called = true
            ""
        }

        ProviderVerificationCoordinator.verifyAllSequentially(
            providers = listOf(LosslessProvider.Deezer),
            isConfigured = { false },
            force = true,
        )

        assertTrue(!called)
        assertEquals(
            ProviderVerificationStatus.NOT_CONFIGURED,
            ProviderVerificationCoordinator.stateOf(LosslessProvider.Deezer)?.status,
        )
    }

    @Test
    fun freshSnapshotDropsStaleTrackQualityInfo() {
        val snap = NerdStats.Snapshot(
            mimeType = "audio/flac",
            bitrateKbps = 4608,
            sampleRateHz = 96_000,
            channels = 2,
            bitDepth = 24,
            mediaId = "track-a",
        )
        assertNotNull(QualityDisplay.freshSnapshot(snap, "track-a"))
        assertNull(QualityDisplay.freshSnapshot(snap, "track-b"))
        assertEquals("DOLBY ATMOS · 770 KB/s", QualityDisplay.DOLBY_ATMOS_BADGE)
    }
}
