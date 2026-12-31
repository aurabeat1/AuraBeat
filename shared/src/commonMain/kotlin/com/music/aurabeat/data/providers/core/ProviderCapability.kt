package com.music.aurabeat.data.providers.core

import kotlinx.serialization.Serializable

/**
 * Explicit capability flags declared by every music provider adapter.
 *
 * Metadata, catalogue access, downloadable audio, and playable audio are kept
 * strictly separate so callers never treat a metadata-only provider as a
 * streaming source or a 30-second preview as a full track.
 */
@Serializable
enum class ProviderCapability {
    METADATA_SEARCH,
    TRACK_DETAILS,
    ALBUM_DETAILS,
    PLAYLIST_DETAILS,
    ARTIST_DETAILS,
    STREAM_AUDIO,
    DOWNLOAD_AUDIO,
    PREVIEW_ONLY,
    LYRICS,
    HOME_FEED,
    OFFLINE_LOCAL,
    SELF_HOSTED,
    LOSSLESS_AUDIO,
    HI_RES_AUDIO,
    SPATIAL_AUDIO,
    DOLBY_ATMOS,
    REQUIRES_SIGNED_SESSION,
    REQUIRES_USER_CREDENTIALS,
    REQUIRES_SERVER_URL,
}

/** Truthful verification/operational status values used in diagnostics and reports. */
@Serializable
enum class ProviderTestStatus {
    PASS,
    FAIL,
    PARTIAL,
    AUTH_REQUIRED,
    NOT_SUPPORTED,
    NOT_TESTED,
}

/** Identifies the environment that produced a test or diagnostic result. */
@Serializable
enum class TestEvidenceSource {
    MOCK,
    REAL_API,
    REAL_PLAYBACK,
    LOCAL_FILE,
}

/** Standardized audio quality classification; never inflated beyond verified source data. */
@Serializable
enum class AudioQualityTier {
    UNKNOWN,
    PREVIEW,
    STANDARD,
    HIGH,
    LOSSLESS,
    HI_RES_LOSSLESS,
    SPATIAL_AUDIO,
    DOLBY_ATMOS,
}

/** Static and declared descriptor for one provider adapter. */
@Serializable
data class ProviderDescriptor(
    val id: String,
    val displayName: String,
    val version: String,
    val origin: String,
    val capabilities: Set<ProviderCapability>,
    val supportedFormats: Set<String> = emptySet(),
    val supportedPlatforms: Set<String> = setOf("android", "ios", "desktop"),
    val requiresAuth: Boolean = false,
    val licensingNotes: String = "",
    val limitations: String = "",
) {
    val canStreamFullAudio: Boolean
        get() = ProviderCapability.STREAM_AUDIO in capabilities

    val canDownloadAudio: Boolean
        get() = ProviderCapability.DOWNLOAD_AUDIO in capabilities

    val isMetadataOnly: Boolean
        get() = !canStreamFullAudio && !canDownloadAudio &&
            ProviderCapability.PREVIEW_ONLY !in capabilities
}

/** Describes one quality tier advertised by a provider. */
@Serializable
data class QualityOption(
    val id: String,
    val label: String,
    val description: String = "",
    val tier: AudioQualityTier = AudioQualityTier.UNKNOWN,
    val codecHint: String? = null,
    val maxBitrateKbps: Int? = null,
)

/** Explicit playback capability declaration returned by [MusicProvider.getPlaybackCapabilities]. */
@Serializable
data class PlaybackCapabilities(
    val canStream: Boolean,
    val canDownload: Boolean = false,
    val canPlayOffline: Boolean = false,
    val previewOnly: Boolean = false,
    val supportedCodecs: Set<String> = emptySet(),
    val supportedContainers: Set<String> = emptySet(),
    val supportsHls: Boolean = false,
    val supportsDash: Boolean = false,
    val supportsSeek: Boolean = true,
    val supportsSpatialAudio: Boolean = false,
    val supportsDolbyAtmos: Boolean = false,
    val drmRequired: Boolean = false,
    val requiresActiveAuth: Boolean = false,
    val notes: String = "",
)

/** Authentication state for a provider; never contains raw credentials or tokens. */
@Serializable
data class ProviderAuthState(
    val isAuthenticated: Boolean,
    val method: String = "none",
    val expiresAtEpochMs: Long? = null,
    val requiresUserAction: Boolean = false,
    val message: String = "",
) {
    fun isExpired(nowEpochMs: Long): Boolean =
        expiresAtEpochMs != null && nowEpochMs >= expiresAtEpochMs
}

/** Availability check result for a provider or specific track. */
@Serializable
data class ProviderAvailability(
    val available: Boolean,
    val playable: Boolean = false,
    val downloadable: Boolean = false,
    val matchedProviderTrackId: String? = null,
    val qualityTier: AudioQualityTier = AudioQualityTier.UNKNOWN,
    val reason: String? = null,
    val status: ProviderTestStatus = if (available) ProviderTestStatus.PASS else ProviderTestStatus.NOT_SUPPORTED,
)

/** Connection test result returned by [MusicProvider.testConnection]. */
@Serializable
data class ProviderConnectionResult(
    val ok: Boolean,
    val status: ProviderTestStatus,
    val latencyMs: Long = 0L,
    val message: String = "",
    val error: ProviderError? = null,
)
