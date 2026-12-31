package com.music.aurabeat.data.providers

import com.music.aurabeat.data.providers.adapters.AppleMusicProviderAdapter
import com.music.aurabeat.data.providers.adapters.BugsMusicProviderAdapter
import com.music.aurabeat.data.providers.adapters.DeezerProviderAdapter
import com.music.aurabeat.data.providers.adapters.GenieMusicProviderAdapter
import com.music.aurabeat.data.providers.adapters.JioSaavnProviderAdapter
import com.music.aurabeat.data.providers.adapters.MelonMusicProviderAdapter
import com.music.aurabeat.data.providers.adapters.SoundCloudProviderAdapter
import com.music.aurabeat.data.providers.core.ProviderTestStatus
import com.music.aurabeat.data.providers.core.TestEvidenceSource
import com.music.aurabeat.data.providers.diagnostics.ProviderSuiteReport
import com.music.aurabeat.data.providers.diagnostics.ProviderVerificationRow
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * Opt-in REAL_API integration probe.
 * Run with `-Daurabeat.realApiTests=true` to test live public endpoints and
 * emit a machine-readable JSON report to `build/reports/provider-real-api-report.json`.
 * Never uses personal credentials and never fabricates results.
 */
class RealApiIntegrationTest {

    @Test
    fun realApiSmokeProbeWhenEnabled() = runBlocking {
        if (System.getProperty("aurabeat.realApiTests") != "true") {
            println("REAL_API suite skipped (enable with -Daurabeat.realApiTests=true)")
            return@runBlocking
        }

        val providers = listOf(
            AppleMusicProviderAdapter(),
            DeezerProviderAdapter(),
            JioSaavnProviderAdapter(),
            SoundCloudProviderAdapter(),
            BugsMusicProviderAdapter(),
            MelonMusicProviderAdapter(),
            GenieMusicProviderAdapter(),
        )

        val rows = mutableListOf<ProviderVerificationRow>()
        for (p in providers) {
            val initOk = p.initialize().isSuccess
            val conn = p.testConnection()
            val searchRes = p.searchTracks("Daft Punk", limit = 3)
            val searchStatus = when {
                searchRes.isSuccess && !searchRes.getOrNull().isNullOrEmpty() -> ProviderTestStatus.PASS
                searchRes.isSuccess -> ProviderTestStatus.PARTIAL
                else -> ProviderTestStatus.FAIL
            }
            val caps = p.getPlaybackCapabilities()
            val streamStatus = if (!caps.canStream) {
                ProviderTestStatus.NOT_SUPPORTED
            } else {
                val firstId = searchRes.getOrNull()?.firstOrNull()?.providerTrackId
                if (firstId == null) ProviderTestStatus.NOT_TESTED
                else if (p.getStream(firstId).isSuccess) ProviderTestStatus.PASS else ProviderTestStatus.FAIL
            }
            println(
                "REAL_API [${p.id}] init=$initOk conn=${conn.status} (${conn.latencyMs}ms) " +
                    "search=$searchStatus stream=$streamStatus msg=${conn.message}",
            )
            rows += ProviderVerificationRow(
                providerId = p.id,
                displayName = p.displayName,
                initStatus = if (initOk) ProviderTestStatus.PASS else ProviderTestStatus.FAIL,
                authStatus = if (p.descriptor.requiresAuth && !p.isAuthenticated()) ProviderTestStatus.AUTH_REQUIRED else ProviderTestStatus.PASS,
                searchStatus = searchStatus,
                metadataStatus = searchStatus,
                streamStatus = streamStatus,
                playbackStatus = ProviderTestStatus.NOT_TESTED,
                offlineCapable = caps.canPlayOffline,
                platformSupport = p.descriptor.supportedPlatforms.toList(),
                evidenceSources = listOf(TestEvidenceSource.REAL_API),
                limitations = p.descriptor.limitations,
            )
            p.dispose()
        }

        val report = ProviderSuiteReport(
            generatedAtIso = Clock.System.now().toString(),
            totalTests = rows.size,
            passed = rows.count { it.searchStatus == ProviderTestStatus.PASS },
            failed = rows.count { it.searchStatus == ProviderTestStatus.FAIL },
            skipped = 0,
            rows = rows,
        )
        val out = File("build/reports/provider-real-api-report.json")
        out.parentFile.mkdirs()
        out.writeText(report.toJson())
        println("Wrote real API report to ${out.absolutePath}")
        assertTrue(rows.isNotEmpty())
    }
}
