package com.music.aurabeat.data.sources.lossless

import com.music.aurabeat.data.TrackLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

/**
 * Live verification state for one built-in lossless provider.
 *
 * A provider is only ever marked [VERIFIED] after its session check confirms a usable session;
 * providers requiring a browser captcha report [AUTH_REQUIRED] rather than bypassing verification.
 */
enum class ProviderVerificationStatus {
    NOT_CONFIGURED,
    PENDING,
    VERIFYING,
    VERIFIED,
    SESSION_EXPIRED,
    AUTH_REQUIRED,
    TEMPORARILY_UNAVAILABLE,
    FAILED,
}

/**
 * Coordinates automatic, strictly sequential verification across all built-in lossless providers
 * (Tidal, Qobuz, Apple Music, Amazon Music, Deezer).
 *
 * Runs off the UI thread with a [Mutex] so simultaneous auth/refresh calls never collide, and
 * throttles resume checks so foregrounding the app never spams the broker.
 */
object LosslessVerificationCoordinator {
    private const val TAG = "aurabeat"

    /** Minimum gap between automatic resume-triggered verification cycles. */
    const val RESUME_THROTTLE_MS = 60_000L

    private val mutex = Mutex()
    private val _statuses = MutableStateFlow<Map<String, ProviderVerificationStatus>>(emptyMap())
    val statuses: StateFlow<Map<String, ProviderVerificationStatus>> = _statuses.asStateFlow()

    @kotlin.concurrent.Volatile
    private var lastCycleAtMs: Long = 0L

    fun statusOf(provider: LosslessProvider): ProviderVerificationStatus =
        _statuses.value[provider.id] ?: when {
            provider.session.verified.value -> ProviderVerificationStatus.VERIFIED
            provider.session.expired.value -> ProviderVerificationStatus.SESSION_EXPIRED
            else -> ProviderVerificationStatus.NOT_CONFIGURED
        }

    /**
     * Checks each provider one by one in registry order. Never throws across providers so one
     * unavailable service cannot stall the rest of the cycle.
     */
    suspend fun verifyAllSequential(
        providers: List<LosslessProvider> = LosslessProvider.all,
        isConfigured: (LosslessProvider) -> Boolean = { true },
    ) = mutex.withLock {
        val next = _statuses.value.toMutableMap()
        // Mark configured providers pending before walking them sequentially so the UI reflects
        // the queued cycle cleanly without starting concurrent calls.
        for (provider in providers) {
            if (!isConfigured(provider) && !provider.session.verified.value && !provider.session.expired.value) {
                next[provider.id] = ProviderVerificationStatus.NOT_CONFIGURED
            } else if (provider.session.verified.value || isConfigured(provider)) {
                next[provider.id] = ProviderVerificationStatus.PENDING
            }
        }
        _statuses.value = next.toMap()

        for (provider in providers) {
            val status = verifyOne(provider, isConfigured(provider))
            updateStatus(provider, status)
        }
        lastCycleAtMs = Clock.System.now().toEpochMilliseconds()
    }

    /** Re-runs the sequential check on app resume when enough time has elapsed. */
    fun onAppResume(
        scope: CoroutineScope,
        providers: List<LosslessProvider> = LosslessProvider.all,
        isConfigured: (LosslessProvider) -> Boolean = { true },
    ) {
        val now = Clock.System.now().toEpochMilliseconds()
        if (lastCycleAtMs > 0L && now - lastCycleAtMs < RESUME_THROTTLE_MS) return
        if (mutex.isLocked) return
        scope.launch {
            verifyAllSequential(providers, isConfigured)
        }
    }

    private suspend fun verifyOne(
        provider: LosslessProvider,
        configured: Boolean,
    ): ProviderVerificationStatus {
        val session = provider.session
        if (!configured && !session.verified.value && !session.expired.value) {
            return ProviderVerificationStatus.NOT_CONFIGURED
        }
        updateStatus(provider, ProviderVerificationStatus.VERIFYING)
        return try {
            session.renewOrCheck()
            when {
                session.verified.value -> ProviderVerificationStatus.VERIFIED
                session.expired.value -> ProviderVerificationStatus.SESSION_EXPIRED
                else -> ProviderVerificationStatus.AUTH_REQUIRED
            }
        } catch (_: VerificationRequired) {
            ProviderVerificationStatus.AUTH_REQUIRED
        } catch (error: Throwable) {
            TrackLog.w(TAG, "${provider.label}: verification check failed (${error.message})")
            val message = error.message.orEmpty().lowercase()
            if ("503" in message || "429" in message || "timeout" in message || "unavailable" in message) {
                ProviderVerificationStatus.TEMPORARILY_UNAVAILABLE
            } else {
                ProviderVerificationStatus.FAILED
            }
        }
    }

    private fun updateStatus(provider: LosslessProvider, status: ProviderVerificationStatus) {
        val current = _statuses.value
        if (current[provider.id] == status) return
        _statuses.value = current + (provider.id to status)
    }

    /** Clears cached status and throttle timestamp (for tests). */
    internal fun resetForTest() {
        _statuses.value = emptyMap()
        lastCycleAtMs = 0L
    }
}
