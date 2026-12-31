package com.music.aurabeat.data.providers.core

import com.music.aurabeat.data.TrackLog
import com.music.aurabeat.data.providers.cache.ProviderCache
import com.music.aurabeat.data.providers.diagnostics.ProviderMetricsCollector
import com.music.aurabeat.data.providers.matching.UnifiedTrackMatcher
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.time.Clock

/**
 * Central unified manager for every integrated music provider.
 *
 * Isolates every provider: initializing, searching, testing, or disposing one
 * provider can never crash or block the rest of the application.
 */
class ProviderManager(
    val cache: ProviderCache = ProviderCache(),
    val metrics: ProviderMetricsCollector = ProviderMetricsCollector(),
) {
    private data class Entry(
        val provider: MusicProvider,
        var enabled: Boolean = true,
        var priority: Int = 100,
        var initialized: Boolean = false,
        var config: ProviderConfig = ProviderConfig(providerId = provider.id),
        var status: ProviderTestStatus = ProviderTestStatus.NOT_TESTED,
        var lastError: ProviderError? = null,
    )

    private val lock = SynchronizedObject()
    private val entries = LinkedHashMap<String, Entry>()

    fun registerProvider(
        provider: MusicProvider,
        enabled: Boolean = true,
        priority: Int = 100,
        config: ProviderConfig = ProviderConfig(providerId = provider.id, enabled = enabled, priority = priority),
    ) {
        synchronized(lock) {
            entries[provider.id] = Entry(
                provider = provider,
                enabled = enabled,
                priority = priority,
                config = config.copy(providerId = provider.id, enabled = enabled, priority = priority),
            )
        }
    }

    suspend fun unregisterProvider(providerId: String) {
        val removed = synchronized(lock) { entries.remove(providerId) } ?: return
        cache.invalidateProvider(providerId)
        runCatching { removed.provider.dispose() }
            .onFailure { TrackLog.w(TAG, "[$providerId] dispose during unregister failed: ${SecretRedactor.redact(it.message.orEmpty())}") }
    }

    fun setProviderEnabled(providerId: String, enabled: Boolean): Boolean {
        return synchronized(lock) {
            val entry = entries[providerId] ?: return@synchronized false
            entry.enabled = enabled
            entry.config = entry.config.copy(enabled = enabled)
            true
        }
    }

    fun setProviderPriority(providerId: String, priority: Int): Boolean {
        return synchronized(lock) {
            val entry = entries[providerId] ?: return@synchronized false
            entry.priority = priority
            entry.config = entry.config.copy(priority = priority)
            true
        }
    }

    suspend fun initializeProvider(
        providerId: String,
        overrideConfig: ProviderConfig? = null,
    ): ProviderResult<Unit> {
        val entry = synchronized(lock) { entries[providerId] }
            ?: return ProviderResult.Failure(ProviderError.NotFound(providerId, "Provider not registered: $providerId"))
        val cfg = (overrideConfig ?: entry.config).copy(providerId = providerId)
        val started = Clock.System.now().toEpochMilliseconds()
        val result = try {
            entry.provider.initialize(cfg)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            ProviderResult.Failure(ProviderError.fromThrowable(providerId, t))
        }
        val elapsed = Clock.System.now().toEpochMilliseconds() - started
        synchronized(lock) {
            entry.config = cfg
            entry.enabled = cfg.enabled
            entry.priority = cfg.priority
            when (result) {
                is ProviderResult.Success -> {
                    entry.initialized = true
                    entry.lastError = null
                    entry.status = if (entry.provider.descriptor.requiresAuth && !entry.provider.isAuthenticated()) {
                        ProviderTestStatus.AUTH_REQUIRED
                    } else {
                        ProviderTestStatus.PASS
                    }
                }
                is ProviderResult.Failure -> {
                    entry.initialized = false
                    entry.lastError = result.error
                    entry.status = when (result.error) {
                        is ProviderError.Unauthorized, is ProviderError.VerificationRequired ->
                            ProviderTestStatus.AUTH_REQUIRED
                        is ProviderError.NotSupported -> ProviderTestStatus.NOT_SUPPORTED
                        else -> ProviderTestStatus.FAIL
                    }
                }
            }
        }
        metrics.record(providerId, "initialize", elapsed, result.isSuccess, TestEvidenceSource.REAL_API)
        return result
    }

    suspend fun initializeAllProviders(
        configs: Map<String, ProviderConfig> = emptyMap(),
    ): Map<String, ProviderResult<Unit>> = coroutineScope {
        val ids = synchronized(lock) { entries.keys.toList() }
        ids.map { id ->
            async { id to initializeProvider(id, configs[id]) }
        }.awaitAll().toMap()
    }

    fun getAllProviders(): List<MusicProvider> = synchronized(lock) {
        entries.values.sortedBy { it.priority }.map { it.provider }
    }

    fun getProvider(providerId: String): MusicProvider? = synchronized(lock) {
        entries[providerId]?.provider
    }

    fun getAvailableProviders(): List<MusicProvider> = synchronized(lock) {
        entries.values
            .filter { it.enabled && it.initialized && it.status != ProviderTestStatus.FAIL }
            .sortedBy { it.priority }
            .map { it.provider }
    }

    fun getAuthenticatedProviders(): List<MusicProvider> = synchronized(lock) {
        entries.values
            .filter { it.enabled && it.initialized && it.provider.isAuthenticated() }
            .sortedBy { it.priority }
            .map { it.provider }
    }

    fun getPlaybackProviders(): List<MusicProvider> = synchronized(lock) {
        entries.values
            .filter { entry ->
                if (!entry.enabled || !entry.initialized) return@filter false
                val caps = entry.provider.getPlaybackCapabilities()
                (caps.canStream || caps.canPlayOffline) && (!caps.requiresActiveAuth || entry.provider.isAuthenticated())
            }
            .sortedBy { it.priority }
            .map { it.provider }
    }

    fun getProviderStatus(providerId: String): ProviderTestStatus = synchronized(lock) {
        entries[providerId]?.status ?: ProviderTestStatus.NOT_TESTED
    }

    fun getLastError(providerId: String): ProviderError? = synchronized(lock) {
        entries[providerId]?.lastError
    }

    fun isInitialized(providerId: String): Boolean = synchronized(lock) {
        entries[providerId]?.initialized ?: false
    }

    suspend fun testProvider(providerId: String): ProviderConnectionResult {
        val entry = synchronized(lock) { entries[providerId] }
            ?: return ProviderConnectionResult(
                ok = false,
                status = ProviderTestStatus.FAIL,
                message = "Provider not registered",
                error = ProviderError.NotFound(providerId, "Provider not registered"),
            )
        val started = Clock.System.now().toEpochMilliseconds()
        val result = try {
            entry.provider.testConnection()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val err = ProviderError.fromThrowable(providerId, t)
            ProviderConnectionResult(
                ok = false,
                status = ProviderTestStatus.FAIL,
                latencyMs = Clock.System.now().toEpochMilliseconds() - started,
                message = err.message,
                error = err,
            )
        }
        synchronized(lock) {
            entry.status = result.status
            entry.lastError = result.error
        }
        metrics.record(providerId, "testConnection", result.latencyMs, result.ok, TestEvidenceSource.REAL_API)
        return result
    }

    suspend fun searchProvider(
        providerId: String,
        query: String,
        limit: Int = 20,
        requestId: String? = null,
        evidenceSource: TestEvidenceSource = TestEvidenceSource.REAL_API,
    ): ProviderResult<List<ProviderTrack>> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return ProviderResult.Success(emptyList())
        val entry = synchronized(lock) { entries[providerId] }
            ?: return ProviderResult.Failure(ProviderError.NotFound(providerId, "Provider not registered"))
        if (!entry.enabled) {
            return ProviderResult.Failure(ProviderError.NotSupported(providerId, "Provider is disabled"))
        }

        val cacheKey = "$trimmed|$limit"
        cache.get<List<ProviderTrack>>(providerId, ProviderCache.CATEGORY_SEARCH, cacheKey)?.let {
            return ProviderResult.Success(it)
        }

        val started = Clock.System.now().toEpochMilliseconds()
        val result = try {
            entry.provider.searchTracks(trimmed, limit, requestId)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            ProviderResult.Failure(ProviderError.fromThrowable(providerId, t))
        }
        val elapsed = Clock.System.now().toEpochMilliseconds() - started
        metrics.record(providerId, "searchTracks", elapsed, result.isSuccess, evidenceSource)
        if (result is ProviderResult.Success && result.value.isNotEmpty()) {
            cache.put(
                providerId = providerId,
                category = ProviderCache.CATEGORY_SEARCH,
                rawKey = cacheKey,
                value = result.value,
                ttlMs = ProviderCache.SEARCH_TTL_MS,
            )
        }
        return result
    }

    suspend fun searchAllProviders(
        query: String,
        limitPerProvider: Int = 15,
        requestId: String? = null,
        onlyPlaybackCapable: Boolean = false,
    ): Map<String, ProviderResult<List<ProviderTrack>>> = coroutineScope {
        val providers = if (onlyPlaybackCapable) getPlaybackProviders() else getAvailableProviders()
        providers.map { provider ->
            async {
                provider.id to searchProvider(
                    providerId = provider.id,
                    query = query,
                    limit = limitPerProvider,
                    requestId = requestId?.let { "$it:${provider.id}" },
                )
            }
        }.awaitAll().toMap()
    }

    suspend fun resolveTrack(
        target: ProviderTrack,
        preferredProviderIds: List<String> = emptyList(),
        strictDurationSec: Int? = null,
    ): List<Pair<MusicProvider, UnifiedTrackMatcher.IdentityMatch>> = coroutineScope {
        val candidates = if (preferredProviderIds.isNotEmpty()) {
            preferredProviderIds.mapNotNull { getProvider(it) }
        } else {
            getPlaybackProviders()
        }
        val matchTarget = UnifiedTrackMatcher.toTarget(target)
        val queries = UnifiedTrackMatcher.queries(matchTarget)
        if (queries.isEmpty()) return@coroutineScope emptyList()

        val found = candidates.map { provider ->
            async {
                if (provider.id == target.providerId && target.providerTrackId.isNotBlank()) {
                    val directMatch = UnifiedTrackMatcher.IdentityMatch(
                        candidate = target,
                        score = 1_000,
                        matchedByIsrc = !target.isrc.isNullOrBlank(),
                        reason = "Original provider track",
                    )
                    return@async provider to directMatch
                }
                for (q in queries) {
                    val rows = searchProvider(provider.id, q, limit = 10).getOrNull().orEmpty()
                    val best = UnifiedTrackMatcher.rank(rows, matchTarget, target.isrc, strictDurationSec).firstOrNull()
                    if (best != null) return@async provider to best
                }
                null
            }
        }.awaitAll().filterNotNull()

        found.sortedByDescending { it.second.score }
    }

    suspend fun resolvePlaybackSource(
        providerId: String,
        trackId: String,
        requestedQuality: AudioQualityTier = AudioQualityTier.HIGH,
        requestId: String? = null,
        evidenceSource: TestEvidenceSource = TestEvidenceSource.REAL_API,
    ): ProviderResult<PlaybackSource> {
        val provider = getProvider(providerId)
            ?: return ProviderResult.Failure(ProviderError.NotFound(providerId, "Provider not registered"))
        val started = Clock.System.now().toEpochMilliseconds()
        val result = try {
            provider.getStream(trackId, requestedQuality, requestId)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            ProviderResult.Failure(ProviderError.fromThrowable(providerId, t))
        }
        val elapsed = Clock.System.now().toEpochMilliseconds() - started
        metrics.record(providerId, "getStream", elapsed, result.isSuccess, evidenceSource)
        return result
    }

    suspend fun disposeAllProviders() {
        val snapshot = synchronized(lock) {
            entries.values.toList().also {
                it.forEach { entry ->
                    entry.initialized = false
                }
            }
        }
        snapshot.forEach { entry ->
            runCatching { entry.provider.dispose() }
                .onFailure {
                    TrackLog.w(TAG, "[${entry.provider.id}] dispose failed: ${SecretRedactor.redact(it.message.orEmpty())}")
                }
        }
        cache.clear()
    }

    fun diagnostics(): List<com.music.aurabeat.data.providers.diagnostics.ProviderDiagnosticSummary> =
        synchronized(lock) {
            entries.values.sortedBy { it.priority }.map { entry ->
                metrics.summarize(
                    descriptor = entry.provider.descriptor,
                    initialized = entry.initialized,
                    authenticated = entry.provider.isAuthenticated(),
                    status = entry.status,
                )
            }
        }

    private companion object {
        const val TAG = "aurabeat-providers"
    }
}
