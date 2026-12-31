package com.music.aurabeat.data.providers.adapters

import com.music.aurabeat.data.providers.core.AudioQualityTier
import com.music.aurabeat.data.providers.core.MusicProvider
import com.music.aurabeat.data.providers.core.PlaybackCapabilities
import com.music.aurabeat.data.providers.core.PlaybackSource
import com.music.aurabeat.data.providers.core.ProviderAuthState
import com.music.aurabeat.data.providers.core.ProviderCapability
import com.music.aurabeat.data.providers.core.ProviderConfig
import com.music.aurabeat.data.providers.core.ProviderConnectionResult
import com.music.aurabeat.data.providers.core.ProviderCredentials
import com.music.aurabeat.data.providers.core.ProviderDescriptor
import com.music.aurabeat.data.providers.core.ProviderError
import com.music.aurabeat.data.providers.core.ProviderResult
import com.music.aurabeat.data.providers.core.ProviderSourceRef
import com.music.aurabeat.data.providers.core.ProviderTestStatus
import com.music.aurabeat.data.providers.core.ProviderTrack
import com.music.aurabeat.data.providers.core.QualityOption
import com.music.aurabeat.data.providers.streaming.AudioFormatInspector
import com.music.aurabeat.data.sources.StreamRequest
import com.music.aurabeat.data.sources.lossless.LosslessProvider
import com.music.aurabeat.data.sources.lossless.VerificationRequired
import kotlin.time.Clock

/**
 * Unified adapter over AuraBeat's existing [LosslessProvider.Qobuz]
 * (matching Mornye `qobuz-web.sflx` v1.2.33).
 *
 * Requires an active verified signed session (`ZarzSession`) for streaming.
 */
class QobuzProviderAdapter(
    private val delegate: LosslessProvider = LosslessProvider.Qobuz,
) : MusicProvider {

    override val descriptor = ProviderDescriptor(
        id = PROVIDER_ID,
        displayName = "Qobuz",
        version = "1.2.33",
        origin = "aurabeat-builtin + qobuz-web.sflx",
        capabilities = setOf(
            ProviderCapability.METADATA_SEARCH,
            ProviderCapability.STREAM_AUDIO,
            ProviderCapability.DOWNLOAD_AUDIO,
            ProviderCapability.LOSSLESS_AUDIO,
            ProviderCapability.HI_RES_AUDIO,
            ProviderCapability.REQUIRES_SIGNED_SESSION,
        ),
        supportedFormats = setOf("flac"),
        supportedPlatforms = setOf("android", "ios", "desktop"),
        requiresAuth = true,
        licensingNotes = "Uses Qobuz catalogue API and broker-verified signed session for streams.",
        limitations = "Requires active signed-session verification (captcha grant) before stream playback.",
    )

    private var config = ProviderConfig(providerId = PROVIDER_ID)

    override suspend fun initialize(config: ProviderConfig): ProviderResult<Unit> {
        this.config = config
        delegate.session.reload()
        return ProviderResult.Success(Unit)
    }

    override suspend fun dispose() = Unit

    override suspend fun authenticate(credentials: ProviderCredentials): ProviderResult<ProviderAuthState> {
        return when (credentials) {
            is ProviderCredentials.SessionGrant -> {
                runCatching { delegate.session.completeGrant(credentials.grant) }.fold(
                    onSuccess = { ProviderResult.Success(authState()) },
                    onFailure = { ProviderResult.Failure(ProviderError.fromThrowable(PROVIDER_ID, it)) },
                )
            }
            ProviderCredentials.None -> {
                delegate.session.forget()
                ProviderResult.Success(authState())
            }
            else -> ProviderResult.Failure(
                ProviderError.NotSupported(PROVIDER_ID, "Qobuz requires a signed session grant"),
            )
        }
    }

    override suspend fun refreshAuthentication(): ProviderResult<ProviderAuthState> {
        val renewed = runCatching { delegate.session.renewNow() }.getOrNull()
        return if (renewed != null) {
            ProviderResult.Success(authState())
        } else {
            ProviderResult.Failure(ProviderError.VerificationRequired(PROVIDER_ID, "Qobuz session requires verification"))
        }
    }

    override fun isAuthenticated(): Boolean = delegate.session.verified.value

    override fun authState(): ProviderAuthState = ProviderAuthState(
        isAuthenticated = delegate.session.verified.value,
        method = "zarz_signed_session",
        expiresAtEpochMs = delegate.session.expiresAtMs.value,
        requiresUserAction = !delegate.session.verified.value,
        message = if (delegate.session.verified.value) "Verified" else "Signed session verification required",
    )

    override suspend fun testConnection(): ProviderConnectionResult {
        val started = Clock.System.now().toEpochMilliseconds()
        return if (!isAuthenticated()) {
            ProviderConnectionResult(
                ok = false,
                status = ProviderTestStatus.AUTH_REQUIRED,
                latencyMs = Clock.System.now().toEpochMilliseconds() - started,
                message = "Qobuz requires active signed session verification",
                error = ProviderError.VerificationRequired(PROVIDER_ID, "Verification required"),
            )
        } else {
            searchTracks("test", limit = 1).fold(
                onSuccess = {
                    ProviderConnectionResult(
                        ok = true,
                        status = ProviderTestStatus.PASS,
                        latencyMs = Clock.System.now().toEpochMilliseconds() - started,
                        message = "Qobuz reachable and verified",
                    )
                },
                onFailure = {
                    ProviderConnectionResult(
                        ok = false,
                        status = ProviderTestStatus.FAIL,
                        latencyMs = Clock.System.now().toEpochMilliseconds() - started,
                        message = it.message,
                        error = it,
                    )
                },
            )
        }
    }

    override suspend fun searchTracks(
        query: String,
        limit: Int,
        requestId: String?,
    ): ProviderResult<List<ProviderTrack>> {
        val q = query.trim()
        if (q.isEmpty()) return ProviderResult.Success(emptyList())
        return runCatching {
            delegate.search(q, limit.coerceIn(1, 50)).map { t ->
                ProviderTrack(
                    internalId = "$PROVIDER_ID:${t.id}",
                    providerId = PROVIDER_ID,
                    providerTrackId = t.id,
                    title = t.title,
                    artists = t.artist.split(',').map(String::trim).filter(String::isNotBlank),
                    album = t.album,
                    durationMs = t.durationSec?.times(1000L),
                    artworkUrl = t.coverUrl,
                    explicit = t.explicit,
                    qualityTier = AudioQualityTier.LOSSLESS,
                    isPlayable = isAuthenticated(),
                    availableSources = listOf(ProviderSourceRef(PROVIDER_ID, t.id, qualityTier = AudioQualityTier.LOSSLESS)),
                )
            }
        }.fold(
            onSuccess = { ProviderResult.Success(it) },
            onFailure = { ProviderResult.Failure(ProviderError.fromThrowable(PROVIDER_ID, it)) },
        )
    }

    override suspend fun getStream(
        trackId: String,
        requestedQuality: AudioQualityTier,
        requestId: String?,
    ): ProviderResult<PlaybackSource> {
        if (!isAuthenticated()) {
            return ProviderResult.Failure(
                ProviderError.VerificationRequired(PROVIDER_ID, "Qobuz requires active signed session verification"),
            )
        }
        val req = when (requestedQuality) {
            AudioQualityTier.HI_RES_LOSSLESS, AudioQualityTier.LOSSLESS -> StreamRequest.Lossless
            AudioQualityTier.STANDARD -> StreamRequest.Capped(320)
            else -> StreamRequest.Best
        }
        return try {
            val stream = delegate.stream(trackId, req)
                ?: return ProviderResult.Failure(ProviderError.NotFound(PROVIDER_ID, "No Qobuz stream returned for $trackId"))
            val tier = AudioFormatInspector.classifyTier(
                codec = stream.format.codec,
                bitrateKbps = stream.format.kbps,
                sampleRateHz = stream.format.sampleRateHz,
                bitDepth = stream.format.bitDepth,
            )
            ProviderResult.Success(
                PlaybackSource(
                    providerId = PROVIDER_ID,
                    providerTrackId = trackId,
                    streamUrl = stream.url,
                    codec = stream.format.codec,
                    mimeType = AudioFormatInspector.mimeTypeFor(stream.format.codec),
                    bitrateKbps = stream.format.kbps,
                    sampleRateHz = stream.format.sampleRateHz,
                    bitDepth = stream.format.bitDepth,
                    qualityTier = tier,
                ),
            )
        } catch (e: VerificationRequired) {
            ProviderResult.Failure(ProviderError.VerificationRequired(PROVIDER_ID, "Qobuz verification expired", e.url))
        } catch (t: Throwable) {
            ProviderResult.Failure(ProviderError.fromThrowable(PROVIDER_ID, t))
        }
    }

    override fun getPlaybackCapabilities(): PlaybackCapabilities = PlaybackCapabilities(
        canStream = true,
        canDownload = true,
        supportedCodecs = setOf("flac"),
        supportedContainers = setOf("flac"),
        requiresActiveAuth = true,
        notes = "Requires verified signed session (ZarzSession).",
    )

    override fun getAvailableQualities(): List<QualityOption> = listOf(
        QualityOption("HI_RES_LOSSLESS", "24-Bit Max", "Up to 24-bit/192 kHz FLAC", AudioQualityTier.HI_RES_LOSSLESS, "flac"),
        QualityOption("HI_RES", "24-Bit", "24-bit FLAC", AudioQualityTier.HI_RES_LOSSLESS, "flac"),
        QualityOption("LOSSLESS", "Lossless", "16-bit/44.1 kHz FLAC", AudioQualityTier.LOSSLESS, "flac"),
    )

    companion object {
        const val PROVIDER_ID = "qobuz"
    }
}
