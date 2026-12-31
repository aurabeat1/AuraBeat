package com.music.aurabeat.data.providers.diagnostics

import com.music.aurabeat.data.providers.core.ProviderDescriptor
import com.music.aurabeat.data.providers.core.ProviderTestStatus
import com.music.aurabeat.data.providers.core.TestEvidenceSource
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class ProviderTimingSample(
    val providerId: String,
    val operation: String,
    val durationMs: Long,
    val success: Boolean,
    val evidenceSource: TestEvidenceSource,
)

@Serializable
data class ProviderDiagnosticSummary(
    val providerId: String,
    val displayName: String,
    val version: String,
    val initialized: Boolean,
    val authenticated: Boolean,
    val status: ProviderTestStatus,
    val requestCount: Int,
    val failureCount: Int,
    val avgLatencyMs: Double,
    val capabilities: List<String>,
    val limitations: String,
)

@Serializable
data class ProviderVerificationRow(
    val providerId: String,
    val displayName: String,
    val discovered: Boolean = true,
    val adapterImplemented: Boolean = true,
    val initStatus: ProviderTestStatus = ProviderTestStatus.NOT_TESTED,
    val authStatus: ProviderTestStatus = ProviderTestStatus.NOT_TESTED,
    val searchStatus: ProviderTestStatus = ProviderTestStatus.NOT_TESTED,
    val metadataStatus: ProviderTestStatus = ProviderTestStatus.NOT_TESTED,
    val streamStatus: ProviderTestStatus = ProviderTestStatus.NOT_TESTED,
    val playbackStatus: ProviderTestStatus = ProviderTestStatus.NOT_TESTED,
    val offlineCapable: Boolean = false,
    val platformSupport: List<String> = emptyList(),
    val evidenceSources: List<TestEvidenceSource> = emptyList(),
    val limitations: String = "",
)

@Serializable
data class ProviderSuiteReport(
    val generatedAtIso: String,
    val totalTests: Int,
    val passed: Int,
    val failed: Int,
    val skipped: Int,
    val rows: List<ProviderVerificationRow>,
    val cacheHitRate: Double = 0.0,
) {
    fun toJson(): String = REPORT_JSON.encodeToString(this)

    companion object {
        private val REPORT_JSON = Json { prettyPrint = true; encodeDefaults = true }
    }
}

/** Records real measured durations and request counts per provider without inventing targets. */
class ProviderMetricsCollector {
    private val lock = SynchronizedObject()
    private val samples = mutableListOf<ProviderTimingSample>()

    fun record(
        providerId: String,
        operation: String,
        durationMs: Long,
        success: Boolean,
        evidenceSource: TestEvidenceSource,
    ) {
        synchronized(lock) {
            if (samples.size >= MAX_SAMPLES) samples.removeAt(0)
            samples.add(
                ProviderTimingSample(
                    providerId = providerId,
                    operation = operation,
                    durationMs = durationMs.coerceAtLeast(0L),
                    success = success,
                    evidenceSource = evidenceSource,
                ),
            )
        }
    }

    fun samplesFor(providerId: String): List<ProviderTimingSample> =
        synchronized(lock) { samples.filter { it.providerId == providerId } }

    fun allSamples(): List<ProviderTimingSample> = synchronized(lock) { samples.toList() }

    fun summarize(
        descriptor: ProviderDescriptor,
        initialized: Boolean,
        authenticated: Boolean,
        status: ProviderTestStatus,
    ): ProviderDiagnosticSummary {
        val list = samplesFor(descriptor.id)
        val failures = list.count { !it.success }
        val avg = if (list.isEmpty()) 0.0 else list.map { it.durationMs }.average()
        return ProviderDiagnosticSummary(
            providerId = descriptor.id,
            displayName = descriptor.displayName,
            version = descriptor.version,
            initialized = initialized,
            authenticated = authenticated,
            status = status,
            requestCount = list.size,
            failureCount = failures,
            avgLatencyMs = avg,
            capabilities = descriptor.capabilities.map { it.name }.sorted(),
            limitations = descriptor.limitations,
        )
    }

    fun clear() {
        synchronized(lock) { samples.clear() }
    }

    private companion object {
        const val MAX_SAMPLES = 2_000
    }
}
