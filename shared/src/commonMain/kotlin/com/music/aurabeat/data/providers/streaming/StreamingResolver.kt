package com.music.aurabeat.data.providers.streaming

import com.music.aurabeat.data.TrackLog
import com.music.aurabeat.data.providers.core.AudioQualityTier
import com.music.aurabeat.data.providers.core.MusicProvider
import com.music.aurabeat.data.providers.core.PlaybackGenerationGuard
import com.music.aurabeat.data.providers.core.PlaybackSource
import com.music.aurabeat.data.providers.core.ProviderError
import com.music.aurabeat.data.providers.core.ProviderManager
import com.music.aurabeat.data.providers.core.ProviderResult
import com.music.aurabeat.data.providers.core.ProviderTrack
import com.music.aurabeat.data.providers.core.SecretRedactor
import com.music.aurabeat.data.providers.matching.UnifiedTrackMatcher
import com.music.aurabeat.data.sources.SourcesHost
import kotlin.time.Clock

/** Outcome of one unified stream resolution attempt, including fallback audit trail. */
data class ResolutionOutcome(
    val source: PlaybackSource,
    val selectedProviderId: String,
    val selectedProviderName: String,
    val matchedTrack: ProviderTrack,
    val fallbackUsed: Boolean,
    val generationToken: Long,
    val attemptedProviders: List<ProviderAttempt>,
)

data class ProviderAttempt(
    val providerId: String,
    val success: Boolean,
    val reason: String,
    val error: ProviderError? = null,
)

/**
 * Central unified streaming resolver with strict identity checks, stream
 * validation, generation guards, and intelligent provider fallback.
 */
class StreamingResolver(
    private val manager: ProviderManager,
    private val generationGuard: PlaybackGenerationGuard = PlaybackGenerationGuard(),
    private val codecSupportCheck: (String?) -> Boolean = { true },
    private val transportSupportCheck: (String, String) -> Boolean = { _, _ -> true },
    private val allowPreviews: Boolean = false,
) {
    constructor(
        manager: ProviderManager,
        host: SourcesHost,
        generationGuard: PlaybackGenerationGuard = PlaybackGenerationGuard(),
        allowPreviews: Boolean = false,
    ) : this(
        manager = manager,
        generationGuard = generationGuard,
        codecSupportCheck = { codec -> host.canDecode(codec) },
        transportSupportCheck = { url, transport -> host.acceptTransport(url, transport) },
        allowPreviews = allowPreviews,
    )

    fun startNewPlaybackGeneration(): Long = generationGuard.nextGeneration()

    fun currentGeneration(): Long = generationGuard.current()

    fun invalidatePendingPlayback(): Long = generationGuard.invalidate()

    /**
     * Resolves an authorized, identity-verified, format-validated [PlaybackSource]
     * for [track]. Rejects stale responses if a newer playback generation started.
     */
    suspend fun resolve(
        track: ProviderTrack,
        requestedQuality: AudioQualityTier = AudioQualityTier.HIGH,
        generationToken: Long = generationGuard.nextGeneration(),
        priorityOrder: List<String> = emptyList(),
        strictDurationSec: Int? = null,
        requestId: String? = null,
        startupVerifier: (suspend (PlaybackSource) -> ProviderResult<Unit>)? = null,
    ): ProviderResult<ResolutionOutcome> {
        if (!generationGuard.isCurrent(generationToken)) {
            return ProviderResult.Failure(ProviderError.Cancelled("resolver", "Stale playback request superseded"))
        }

        val candidates = orderProviders(track.providerId, priorityOrder)
        if (candidates.isEmpty()) {
            return ProviderResult.Failure(
                ProviderError.NotSupported("resolver", "No playback-capable providers are available"),
            )
        }

        val matchTarget = UnifiedTrackMatcher.toTarget(track)
        val queries = UnifiedTrackMatcher.queries(matchTarget)
        val attempts = mutableListOf<ProviderAttempt>()
        var lastError: ProviderError? = null

        for (provider in candidates) {
            if (!generationGuard.isCurrent(generationToken)) {
                return ProviderResult.Failure(ProviderError.Cancelled("resolver", "Playback request superseded"))
            }

            val caps = provider.getPlaybackCapabilities()
            if (!caps.canStream && !caps.canPlayOffline && !(allowPreviews && caps.previewOnly)) {
                attempts += ProviderAttempt(provider.id, false, "Provider does not support full audio playback")
                continue
            }
            if (caps.requiresActiveAuth && !provider.isAuthenticated()) {
                val err = ProviderError.Unauthorized(provider.id, "Authentication required for ${provider.displayName}")
                attempts += ProviderAttempt(provider.id, false, err.message, err)
                lastError = err
                continue
            }

            val matchedTrack = if (provider.id == track.providerId && track.providerTrackId.isNotBlank()) {
                track
            } else {
                findMatchedTrack(provider, matchTarget, track.isrc, queries, strictDurationSec)
            }

            if (matchedTrack == null) {
                val err = ProviderError.IdentityMismatch(provider.id, "No verified matching recording on ${provider.displayName}")
                attempts += ProviderAttempt(provider.id, false, err.message, err)
                lastError = err
                continue
            }

            // Re-check identity before switching away from the original provider.
            if (provider.id != track.providerId &&
                !UnifiedTrackMatcher.isSameRecording(track, matchedTrack, strictDurationSec)
            ) {
                val err = ProviderError.IdentityMismatch(provider.id, "Candidate failed identity check")
                attempts += ProviderAttempt(provider.id, false, err.message, err)
                lastError = err
                continue
            }

            val streamResult = manager.resolvePlaybackSource(
                providerId = provider.id,
                trackId = matchedTrack.providerTrackId,
                requestedQuality = requestedQuality,
                requestId = requestId?.let { "$it:${provider.id}" },
            )

            val rawSource = when (streamResult) {
                is ProviderResult.Success -> streamResult.value
                is ProviderResult.Failure -> {
                    attempts += ProviderAttempt(provider.id, false, streamResult.error.message, streamResult.error)
                    lastError = streamResult.error
                    continue
                }
            }

            if (!generationGuard.isCurrent(generationToken)) {
                return ProviderResult.Failure(ProviderError.Cancelled("resolver", "Playback request superseded"))
            }

            val validationError = validateStream(provider.id, rawSource)
            if (validationError != null) {
                attempts += ProviderAttempt(provider.id, false, validationError.message, validationError)
                lastError = validationError
                continue
            }

            // Normalize quality tier strictly from actual metadata so nothing is inflated.
            val normalizedCodec = AudioFormatInspector.normalizeCodec(rawSource.codec)
                ?: AudioFormatInspector.codecFromMime(rawSource.mimeType)
                ?: AudioFormatInspector.codecFromExtension(rawSource.streamUrl)
            val normalizedMime = rawSource.mimeType ?: AudioFormatInspector.mimeTypeFor(normalizedCodec, rawSource.container)
            val actualTier = AudioFormatInspector.classifyTier(
                codec = normalizedCodec,
                bitrateKbps = rawSource.bitrateKbps,
                sampleRateHz = rawSource.sampleRateHz,
                bitDepth = rawSource.bitDepth,
                isPreview = rawSource.isPreview,
                channelCount = rawSource.channelCount,
            )
            val verifiedSource = rawSource.copy(
                codec = normalizedCodec,
                mimeType = normalizedMime,
                qualityTier = actualTier,
            )

            if (startupVerifier != null) {
                val verifyResult = startupVerifier(verifiedSource)
                if (verifyResult is ProviderResult.Failure) {
                    attempts += ProviderAttempt(provider.id, false, "Player failed to start: ${verifyResult.error.message}", verifyResult.error)
                    lastError = verifyResult.error
                    continue
                }
            }

            if (!generationGuard.isCurrent(generationToken)) {
                return ProviderResult.Failure(ProviderError.Cancelled("resolver", "Playback request superseded"))
            }

            val fallbackUsed = provider.id != track.providerId
            attempts += ProviderAttempt(provider.id, true, "Selected ${actualTier.name}")
            TrackLog.d(TAG, "Resolved '${track.title}' via ${verifiedSource.toSafeSummary()} (fallback=$fallbackUsed)")
            return ProviderResult.Success(
                ResolutionOutcome(
                    source = verifiedSource,
                    selectedProviderId = provider.id,
                    selectedProviderName = provider.displayName,
                    matchedTrack = matchedTrack,
                    fallbackUsed = fallbackUsed,
                    generationToken = generationToken,
                    attemptedProviders = attempts,
                ),
            )
        }

        val finalError = lastError ?: ProviderError.NotFound(
            "resolver",
            "No authorized compatible source found for '${track.title}'",
        )
        TrackLog.w(TAG, "Resolution failed for '${track.title}': ${SecretRedactor.redact(finalError.message)}")
        return ProviderResult.Failure(finalError)
    }

    fun validateStream(providerId: String, source: PlaybackSource): ProviderError? {
        val url = source.streamUrl.trim()
        if (url.isEmpty()) {
            return ProviderError.InvalidResponse(providerId, "Empty stream URL returned")
        }
        val isLocal = source.isLocalFile ||
            url.startsWith("file://") ||
            url.startsWith("content://") ||
            url.startsWith("/") ||
            (url.length > 2 && url[1] == ':')
        if (!isLocal && !url.startsWith("https://") && !url.startsWith("http://")) {
            return ProviderError.InvalidResponse(providerId, "Unsupported stream URI scheme")
        }
        if (source.drmRequired) {
            return ProviderError.DrmProtected(providerId, "Stream requires DRM playback and cannot be opened directly")
        }
        if (source.isPreview && !allowPreviews) {
            return ProviderError.UnsupportedFormat(providerId, "Preview clip rejected for full-track playback", "preview")
        }
        val now = Clock.System.now().toEpochMilliseconds()
        if (source.isExpired(now)) {
            return ProviderError.ExpiredStream(providerId, "Stream URL has already expired")
        }
        if (!AudioFormatInspector.isSupportedAudioMime(source.mimeType)) {
            return ProviderError.UnsupportedFormat(providerId, "Unsupported MIME type: ${source.mimeType}", source.mimeType)
        }
        val codec = AudioFormatInspector.normalizeCodec(source.codec)
            ?: AudioFormatInspector.codecFromMime(source.mimeType)
        if (!codecSupportCheck(codec)) {
            return ProviderError.UnsupportedFormat(providerId, "Device cannot decode codec: $codec", codec)
        }
        val transport = source.transport?.lowercase()
        if (transport != null && (transport == "hls" || transport == "dash")) {
            if (!transportSupportCheck(url, transport)) {
                return ProviderError.UnsupportedFormat(providerId, "Platform does not support $transport transport", transport)
            }
        }
        return null
    }

    private fun orderProviders(originProviderId: String, priorityOrder: List<String>): List<MusicProvider> {
        val available = manager.getPlaybackProviders()
        if (priorityOrder.isNotEmpty()) {
            val byId = available.associateBy { it.id }
            val explicit = priorityOrder.mapNotNull { byId[it] }
            val remaining = available.filterNot { p -> explicit.any { it.id == p.id } }
            return explicit + remaining
        }
        val origin = available.firstOrNull { it.id == originProviderId }
        val others = available.filterNot { it.id == originProviderId }
        return listOfNotNull(origin) + others
    }

    private suspend fun findMatchedTrack(
        provider: MusicProvider,
        target: com.music.aurabeat.data.sources.TrackMatcher.Target,
        targetIsrc: String?,
        queries: List<String>,
        strictDurationSec: Int?,
    ): ProviderTrack? {
        for (q in queries) {
            val rows = manager.searchProvider(provider.id, q, limit = 10).getOrNull().orEmpty()
            if (rows.isEmpty()) continue
            val match = UnifiedTrackMatcher.rank(rows, target, targetIsrc, strictDurationSec).firstOrNull()
            if (match != null) return match.candidate
        }
        return null
    }

    private companion object {
        const val TAG = "aurabeat-resolver"
    }
}
