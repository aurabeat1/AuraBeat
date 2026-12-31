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
import com.music.aurabeat.data.providers.core.ProviderTestStatus
import com.music.aurabeat.data.providers.core.ProviderTrack
import com.music.aurabeat.data.providers.core.QualityOption
import com.music.aurabeat.data.sources.lossless.LosslessProvider
import com.music.aurabeat.data.sources.lossless.ZarzSession
import kotlin.time.Clock

/**
 * Amazon Music provider adapter adapted from Mornye `amzn.sflx` v2.3.28.
 *
 * Strictly enforces signed-session verification (`signedSession@1`,
 * `amzn@2.3.12`) via AuraBeat's existing [ZarzSession] mechanism. Never
 * bypasses authentication, subscriptions, or DRM.
 */
class AmazonMusicProviderAdapter(
    private val session: ZarzSession = ZarzSession("amzn@2.3.12") { LosslessProvider.userAgent },
) : MusicProvider {

    override val descriptor = ProviderDescriptor(
        id = PROVIDER_ID,
        displayName = "Amazon Music",
        version = "2.3.28",
        origin = "amzn.sflx",
        capabilities = setOf(
            ProviderCapability.METADATA_SEARCH,
            ProviderCapability.STREAM_AUDIO,
            ProviderCapability.DOWNLOAD_AUDIO,
            ProviderCapability.LOSSLESS_AUDIO,
            ProviderCapability.HI_RES_AUDIO,
            ProviderCapability.SPATIAL_AUDIO,
            ProviderCapability.DOLBY_ATMOS,
            ProviderCapability.REQUIRES_SIGNED_SESSION,
        ),
        supportedFormats = setOf("flac", "opus", "eac3", "ac4"),
        supportedPlatforms = setOf("android", "ios", "desktop"),
        requiresAuth = true,
        licensingNotes = "Requires verified signed session (amzn@2.3.12) or authorized custom HTTPS endpoint.",
        limitations = "Protected Amazon Music streams are unavailable without active signed-session verification.",
    )

    private var config = ProviderConfig(providerId = PROVIDER_ID)

    override suspend fun initialize(config: ProviderConfig): ProviderResult<Unit> {
        this.config = config
        session.reload()
        return ProviderResult.Success(Unit)
    }

    override suspend fun dispose() = Unit

    override suspend fun authenticate(credentials: ProviderCredentials): ProviderResult<ProviderAuthState> {
        return when (credentials) {
            is ProviderCredentials.SessionGrant -> runCatching { session.completeGrant(credentials.grant) }.fold(
                onSuccess = { ProviderResult.Success(authState()) },
                onFailure = { ProviderResult.Failure(ProviderError.fromThrowable(PROVIDER_ID, it)) },
            )
            ProviderCredentials.None -> {
                session.forget()
                ProviderResult.Success(authState())
            }
            else -> ProviderResult.Failure(ProviderError.NotSupported(PROVIDER_ID, "Amazon Music requires a signed session grant"))
        }
    }

    override suspend fun refreshAuthentication(): ProviderResult<ProviderAuthState> {
        val renewed = runCatching { session.renewNow() }.getOrNull()
        return if (renewed != null) {
            ProviderResult.Success(authState())
        } else {
            ProviderResult.Failure(ProviderError.VerificationRequired(PROVIDER_ID, "Amazon Music session requires verification"))
        }
    }

    override fun isAuthenticated(): Boolean = session.verified.value

    override fun authState(): ProviderAuthState = ProviderAuthState(
        isAuthenticated = session.verified.value,
        method = "zarz_signed_session",
        expiresAtEpochMs = session.expiresAtMs.value,
        requiresUserAction = !session.verified.value,
        message = if (session.verified.value) "Verified" else "Signed session verification required (amzn@2.3.12)",
    )

    override suspend fun testConnection(): ProviderConnectionResult {
        val started = Clock.System.now().toEpochMilliseconds()
        return if (!isAuthenticated()) {
            ProviderConnectionResult(
                ok = false,
                status = ProviderTestStatus.AUTH_REQUIRED,
                latencyMs = Clock.System.now().toEpochMilliseconds() - started,
                message = "Amazon Music requires active signed-session verification",
                error = ProviderError.VerificationRequired(PROVIDER_ID, "Verification required"),
            )
        } else {
            ProviderConnectionResult(
                ok = true,
                status = ProviderTestStatus.PARTIAL,
                latencyMs = Clock.System.now().toEpochMilliseconds() - started,
                message = "Amazon Music signed session verified",
            )
        }
    }

    override suspend fun searchTracks(
        query: String,
        limit: Int,
        requestId: String?,
    ): ProviderResult<List<ProviderTrack>> {
        if (!isAuthenticated()) {
            return ProviderResult.Failure(
                ProviderError.VerificationRequired(PROVIDER_ID, "Amazon Music requires active signed-session verification"),
            )
        }
        return ProviderResult.Failure(
            ProviderError.NotSupported(PROVIDER_ID, "Amazon Music catalogue search requires Mornye preparedContext runtime"),
        )
    }

    override suspend fun getStream(
        trackId: String,
        requestedQuality: AudioQualityTier,
        requestId: String?,
    ): ProviderResult<PlaybackSource> {
        if (!isAuthenticated()) {
            return ProviderResult.Failure(
                ProviderError.VerificationRequired(PROVIDER_ID, "Amazon Music requires active signed-session verification"),
            )
        }
        return ProviderResult.Failure(
            ProviderError.NotSupported(PROVIDER_ID, "Amazon Music direct HTTP stream resolution requires authorized endpoint/runtime"),
        )
    }

    override fun getPlaybackCapabilities(): PlaybackCapabilities = PlaybackCapabilities(
        canStream = true,
        canDownload = true,
        supportedCodecs = setOf("flac", "opus", "eac3", "ac4"),
        supportedContainers = setOf("flac", "mp4"),
        supportsSpatialAudio = true,
        supportsDolbyAtmos = true,
        requiresActiveAuth = true,
        notes = "Requires verified signed session (amzn@2.3.12) and authorized runtime/endpoint.",
    )

    override fun getAvailableQualities(): List<QualityOption> = listOf(
        QualityOption("best", "FLAC Best Available", "Up to 24-bit/192 kHz", AudioQualityTier.HI_RES_LOSSLESS, "flac"),
        QualityOption("opus", "Opus 320 kbps", "High quality Opus", AudioQualityTier.HIGH, "opus", 320),
        QualityOption("eac3", "Dolby Digital Plus", "E-AC-3 surround", AudioQualityTier.SPATIAL_AUDIO, "eac3"),
        QualityOption("ac4", "Dolby Atmos (AC-4)", "Immersive spatial audio", AudioQualityTier.DOLBY_ATMOS, "ac4"),
    )

    companion object {
        const val PROVIDER_ID = "amazon"
    }
}
