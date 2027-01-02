package com.music.aurabeat.data.sources.lossless

import com.music.aurabeat.data.TrackLog
import com.music.aurabeat.platform.ioDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

/**
 * Accurate lifecycle status for an existing provider's session verification.
 *
 * A provider is only ever marked [VERIFIED] after its session has been
 * validated or genuinely granted — never merely because verification started.
 */
enum class ProviderVerificationStatus {
    NOT_CONFIGURED,
    PENDING,
    VERIFYING,
    VERIFIED,
    SESSION_EXPIRED,
    AUTHENTICATION_REQUIRED,
    TEMPORARILY_UNAVAILABLE,
    FAILED,
}

/** Snapshot of one provider's verification state. Contains no credentials or tokens. */
data class ProviderVerificationState(
    val providerId: String,
    val label: String,
    val status: ProviderVerificationStatus,
    val message: String? = null,
    val expiresAtMs: Long? = null,
    val lastCheckedMs: Long? = null,
    /** Non-null only when the broker requires interactive user verification. Never logged. */
    val challengeUrl: String? = null,
)

/**
 * Coordinates automatic, non-blocking, strictly sequential verification across
 * all existing [LosslessProvider] integrations (in registry order).
 *
 * Security & correctness guarantees:
 * - Never bypasses or simulates provider authentication or CAPTCHAs.
 * - Never logs tokens, secrets, grants, or challenge URLs.
 * - Uses a [Mutex] so concurrent startup/resume/expiry triggers cannot create
 *   overlapping verification requests or authentication conflicts.
 * - Applies per-status cooldowns to prevent unnecessary authentication loops.
 */
object ProviderVerificationCoordinator {

    private const val TAG = "aurabeat"

    /** Minimum gap between automatic background checks for an already-checked provider. */
    const val MIN_RECHECK_INTERVAL_MS = 5 * 60_000L

    /** Backoff before re-checking a provider that requires interactive user verification. */
    const val AUTH_REQUIRED_COOLDOWN_MS = 30 * 60_000L

    /** Backoff after a transient failure or unavailability response. */
    const val FAILURE_BACKOFF_MS = 2 * 60_000L

    private val cycleMutex = Mutex()
    private val _statuses = MutableStateFlow<Map<String, ProviderVerificationState>>(emptyMap())
    val statuses: StateFlow<Map<String, ProviderVerificationState>> = _statuses.asStateFlow()

    private val _cycleRunning = MutableStateFlow(false)
    val cycleRunning: StateFlow<Boolean> = _cycleRunning.asStateFlow()

    private val _startupStarted = MutableStateFlow(false)

    // Injectable seams for deterministic unit tests (no network calls required).
    internal var clockMs: () -> Long = { Clock.System.now().toEpochMilliseconds() }
    internal var verifySession: suspend (LosslessProvider) -> String = { it.session.verificationUrl() }
    internal var renewSession: suspend (LosslessProvider) -> Unit = { it.session.renewOrCheck() }

    /**
     * Begins the automatic startup verification cycle on [ioDispatcher] without
     * blocking startup, UI rendering, playback, or navigation. Safe to call once
     * after `SourceRegistry.init` and `LosslessProvider.all` sessions are reloaded.
     */
    fun start(
        scope: CoroutineScope,
        providers: List<LosslessProvider> = LosslessProvider.all,
        isConfigured: (LosslessProvider) -> Boolean = { true },
    ) {
        if (!_startupStarted.compareAndSet(false, true)) return
        seedPending(providers, isConfigured)
        observeSessionLosses(scope, providers, isConfigured)
        scope.launch(ioDispatcher) {
            verifyAllSequentially(providers = providers, isConfigured = isConfigured, force = false)
        }
    }

    /**
     * Called when the application returns to the foreground. Only checks
     * providers whose session is expired or whose cooldown has elapsed.
     */
    fun onAppResume(
        scope: CoroutineScope,
        providers: List<LosslessProvider> = LosslessProvider.all,
        isConfigured: (LosslessProvider) -> Boolean = { true },
    ) {
        scope.launch(ioDispatcher) {
            verifyAllSequentially(providers = providers, isConfigured = isConfigured, force = false)
        }
    }

    /** Current state for [provider], if initialized. */
    fun stateOf(provider: LosslessProvider): ProviderVerificationState? = _statuses.value[provider.id]

    /** Updates status when the user completes interactive verification. */
    fun markManualVerified(provider: LosslessProvider) {
        val now = clockMs()
        val verified = provider.session.verified.value
        putState(
            ProviderVerificationState(
                providerId = provider.id,
                label = provider.label,
                status = if (verified) ProviderVerificationStatus.VERIFIED else ProviderVerificationStatus.FAILED,
                message = if (verified) "Verified" else "Session not active",
                expiresAtMs = provider.session.expiresAtMs.value,
                lastCheckedMs = now,
                challengeUrl = null,
            ),
        )
    }

    /** Updates status when interactive verification fails or is cancelled. */
    fun markManualFailed(provider: LosslessProvider, reason: String?) {
        putState(
            ProviderVerificationState(
                providerId = provider.id,
                label = provider.label,
                status = ProviderVerificationStatus.FAILED,
                message = reason?.takeIf { it.isNotBlank() } ?: "Verification failed",
                expiresAtMs = null,
                lastCheckedMs = clockMs(),
                challengeUrl = null,
            ),
        )
    }

    /** Updates status when a user toggles a provider switch manually. */
    fun markToggled(provider: LosslessProvider, enabled: Boolean) {
        putState(
            ProviderVerificationState(
                providerId = provider.id,
                label = provider.label,
                status = if (enabled) ProviderVerificationStatus.PENDING else ProviderVerificationStatus.NOT_CONFIGURED,
                message = if (enabled) "Verification pending" else "Turned off",
                expiresAtMs = null,
                lastCheckedMs = clockMs(),
                challengeUrl = null,
            ),
        )
    }

    /**
     * Runs one strictly sequential verification pass across [providers].
     * Never throws for individual provider errors — failures are captured per
     * provider and the cycle continues to the next provider.
     */
    suspend fun verifyAllSequentially(
        providers: List<LosslessProvider> = LosslessProvider.all,
        isConfigured: (LosslessProvider) -> Boolean = { true },
        force: Boolean = false,
    ) {
        if (!cycleMutex.tryLock()) return
        _cycleRunning.value = true
        try {
            for (provider in providers) {
                verifyOne(provider, configured = isConfigured(provider), force = force)
            }
        } finally {
            _cycleRunning.value = false
            cycleMutex.unlock()
        }
    }

    private suspend fun verifyOne(provider: LosslessProvider, configured: Boolean, force: Boolean) {
        val now = clockMs()
        val previous = _statuses.value[provider.id]

        // Preserve verified state even if a switch was temporarily off unless explicitly cleared.
        if (!configured && !provider.session.verified.value) {
            putState(
                ProviderVerificationState(
                    providerId = provider.id,
                    label = provider.label,
                    status = ProviderVerificationStatus.NOT_CONFIGURED,
                    message = "Not enabled",
                    lastCheckedMs = now,
                ),
            )
            return
        }

        // If the provider already holds a valid session, renew if due and validate against clock.
        if (provider.session.verified.value) {
            if (!force && previous?.status == ProviderVerificationStatus.VERIFIED &&
                previous.lastCheckedMs != null && now - previous.lastCheckedMs < MIN_RECHECK_INTERVAL_MS
            ) {
                return
            }
            putState(
                ProviderVerificationState(
                    providerId = provider.id,
                    label = provider.label,
                    status = ProviderVerificationStatus.VERIFYING,
                    message = "Checking session",
                    expiresAtMs = provider.session.expiresAtMs.value,
                    lastCheckedMs = now,
                ),
            )
            runCatching { renewSession(provider) }
                .onFailure { if (it is CancellationException) throw it }
            val stillValid = provider.session.verified.value
            val nextStatus = when {
                stillValid -> ProviderVerificationStatus.VERIFIED
                provider.session.expired.value -> ProviderVerificationStatus.SESSION_EXPIRED
                else -> ProviderVerificationStatus.AUTHENTICATION_REQUIRED
            }
            putState(
                ProviderVerificationState(
                    providerId = provider.id,
                    label = provider.label,
                    status = nextStatus,
                    message = when (nextStatus) {
                        ProviderVerificationStatus.VERIFIED -> "Verified"
                        ProviderVerificationStatus.SESSION_EXPIRED -> "Session expired"
                        else -> "Verification required"
                    },
                    expiresAtMs = provider.session.expiresAtMs.value,
                    lastCheckedMs = clockMs(),
                ),
            )
            return
        }

        // Respect cooldowns to prevent repeated authentication loops.
        if (!force && previous != null && previous.lastCheckedMs != null) {
            val elapsed = now - previous.lastCheckedMs
            val waitMs = when (previous.status) {
                ProviderVerificationStatus.AUTHENTICATION_REQUIRED -> AUTH_REQUIRED_COOLDOWN_MS
                ProviderVerificationStatus.TEMPORARILY_UNAVAILABLE,
                ProviderVerificationStatus.FAILED,
                -> FAILURE_BACKOFF_MS
                else -> MIN_RECHECK_INTERVAL_MS
            }
            if (elapsed in 0 until waitMs) return
        }

        // If a previous session expired, record SESSION_EXPIRED clearly before attempting bootstrap.
        val startingStatus = if (provider.session.expired.value) {
            ProviderVerificationStatus.SESSION_EXPIRED
        } else {
            ProviderVerificationStatus.VERIFYING
        }
        putState(
            ProviderVerificationState(
                providerId = provider.id,
                label = provider.label,
                status = startingStatus,
                message = if (startingStatus == ProviderVerificationStatus.SESSION_EXPIRED) {
                    "Session expired — checking renewal"
                } else {
                    "Verifying"
                },
                lastCheckedMs = now,
            ),
        )

        val result = try {
            val challenge = verifySession(provider)
            if (challenge.isBlank() && provider.session.verified.value) {
                TrackLog.d(TAG, "${provider.label}: automatic verification succeeded")
                ProviderVerificationState(
                    providerId = provider.id,
                    label = provider.label,
                    status = ProviderVerificationStatus.VERIFIED,
                    message = "Verified",
                    expiresAtMs = provider.session.expiresAtMs.value,
                    lastCheckedMs = clockMs(),
                )
            } else if (challenge.isNotBlank()) {
                // Broker requires interactive browser verification (e.g. Cloudflare check).
                // Never bypass or simulate completion.
                TrackLog.d(TAG, "${provider.label}: interactive verification required")
                ProviderVerificationState(
                    providerId = provider.id,
                    label = provider.label,
                    status = ProviderVerificationStatus.AUTHENTICATION_REQUIRED,
                    message = "Verification required",
                    lastCheckedMs = clockMs(),
                    challengeUrl = challenge,
                )
            } else {
                ProviderVerificationState(
                    providerId = provider.id,
                    label = provider.label,
                    status = ProviderVerificationStatus.AUTHENTICATION_REQUIRED,
                    message = "Verification required",
                    lastCheckedMs = clockMs(),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            val unavailable = msg.contains("HTTP 503") || msg.contains("HTTP 502") ||
                msg.contains("HTTP 504") || msg.contains("HTTP 429")
            val status = if (unavailable) {
                ProviderVerificationStatus.TEMPORARILY_UNAVAILABLE
            } else {
                ProviderVerificationStatus.FAILED
            }
            TrackLog.w(TAG, "${provider.label}: verification ${status.name.lowercase()}")
            ProviderVerificationState(
                providerId = provider.id,
                label = provider.label,
                status = status,
                message = if (unavailable) "Temporarily unavailable" else "Verification failed",
                lastCheckedMs = clockMs(),
            )
        }
        putState(result)
    }

    private fun observeSessionLosses(
        scope: CoroutineScope,
        providers: List<LosslessProvider>,
        isConfigured: (LosslessProvider) -> Boolean,
    ) {
        providers.forEach { provider ->
            scope.launch(ioDispatcher) {
                provider.session.lost.collect {
                    putState(
                        ProviderVerificationState(
                            providerId = provider.id,
                            label = provider.label,
                            status = ProviderVerificationStatus.SESSION_EXPIRED,
                            message = "Session expired",
                            expiresAtMs = null,
                            lastCheckedMs = clockMs(),
                        ),
                    )
                    // Trigger a single sequential re-verification check if configured;
                    // cycleMutex and cooldowns prevent duplicate or looping auth calls.
                    if (isConfigured(provider)) {
                        cycleMutex.withLock {
                            verifyOne(provider, configured = true, force = false)
                        }
                    }
                }
            }
        }
    }

    private fun seedPending(
        providers: List<LosslessProvider>,
        isConfigured: (LosslessProvider) -> Boolean,
    ) {
        val now = clockMs()
        _statuses.update { existing ->
            val next = existing.toMutableMap()
            for (provider in providers) {
                val status = when {
                    provider.session.verified.value -> ProviderVerificationStatus.VERIFIED
                    provider.session.expired.value -> ProviderVerificationStatus.SESSION_EXPIRED
                    !isConfigured(provider) -> ProviderVerificationStatus.NOT_CONFIGURED
                    else -> ProviderVerificationStatus.PENDING
                }
                next[provider.id] = ProviderVerificationState(
                    providerId = provider.id,
                    label = provider.label,
                    status = status,
                    message = when (status) {
                        ProviderVerificationStatus.VERIFIED -> "Verified"
                        ProviderVerificationStatus.SESSION_EXPIRED -> "Session expired"
                        ProviderVerificationStatus.NOT_CONFIGURED -> "Not enabled"
                        else -> "Verification pending"
                    },
                    expiresAtMs = provider.session.expiresAtMs.value,
                    lastCheckedMs = null,
                )
            }
            next
        }
    }

    private fun putState(state: ProviderVerificationState) {
        _statuses.update { it + (state.providerId to state) }
    }

    internal fun resetForTest() {
        _startupStarted.value = false
        _cycleRunning.value = false
        _statuses.value = emptyMap()
        clockMs = { Clock.System.now().toEpochMilliseconds() }
        verifySession = { it.session.verificationUrl() }
        renewSession = { it.session.renewOrCheck() }
    }
}
