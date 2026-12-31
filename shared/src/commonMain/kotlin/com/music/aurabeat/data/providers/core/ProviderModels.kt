package com.music.aurabeat.data.providers.core

import com.music.aurabeat.data.model.Song
import kotlinx.serialization.Serializable

/** Reference to a specific recording inside one provider's catalogue. */
@Serializable
data class ProviderSourceRef(
    val providerId: String,
    val providerTrackId: String,
    val isrc: String? = null,
    val externalUrl: String? = null,
    val qualityTier: AudioQualityTier = AudioQualityTier.UNKNOWN,
    val isPreviewOnly: Boolean = false,
)

/**
 * Common cross-provider track model.
 *
 * Preserves identity-critical metadata (ISRC, duration, album, edition/version,
 * explicit flag) so source switching never silently swaps to a remix, live
 * recording, instrumental, or unrelated song.
 */
@Serializable
data class ProviderTrack(
    val internalId: String,
    val providerId: String,
    val providerTrackId: String,
    val title: String,
    val artists: List<String>,
    val album: String? = null,
    val albumId: String? = null,
    val albumArtist: String? = null,
    val durationMs: Long? = null,
    val artworkUrl: String? = null,
    val isrc: String? = null,
    val upc: String? = null,
    val explicit: Boolean? = null,
    val releaseDate: String? = null,
    val trackNumber: Int? = null,
    val discNumber: Int? = null,
    val versionTag: String? = null,
    val genre: String? = null,
    val qualityTier: AudioQualityTier = AudioQualityTier.UNKNOWN,
    val isPreviewOnly: Boolean = false,
    val isPlayable: Boolean = true,
    val localPath: String? = null,
    val mimeType: String? = null,
    val availableSources: List<ProviderSourceRef> = emptyList(),
) {
    val artistDisplay: String
        get() = artists.filter { it.isNotBlank() }.joinToString(", ").ifBlank { "Unknown Artist" }

    val durationSec: Int?
        get() = durationMs?.takeIf { it > 0L }?.let { ((it + 500L) / 1000L).toInt() }

    /** Converts to AuraBeat's existing [Song] model without modifying any UI or existing fields. */
    fun toSong(configId: String = providerId): Song = Song(
        videoId = if (providerId == "youtube") providerTrackId else "src:$configId::$providerTrackId",
        title = title,
        artist = artistDisplay,
        albumName = album,
        thumbnailUrl = artworkUrl.orEmpty(),
        durationText = durationSec?.let { sec -> "${sec / 60}:${(sec % 60).toString().padStart(2, '0')}" },
        sourceQuality = when (qualityTier) {
            AudioQualityTier.HI_RES_LOSSLESS, AudioQualityTier.LOSSLESS -> "LOSSLESS"
            AudioQualityTier.DOLBY_ATMOS, AudioQualityTier.SPATIAL_AUDIO -> "DOLBY"
            AudioQualityTier.HIGH -> "HIGH"
            AudioQualityTier.STANDARD -> "LOW"
            else -> null
        },
        isExplicit = explicit,
        localUri = localPath,
    )
}

@Serializable
data class ProviderAlbum(
    val providerId: String,
    val providerAlbumId: String,
    val title: String,
    val artists: List<String>,
    val artworkUrl: String? = null,
    val releaseDate: String? = null,
    val totalTracks: Int? = null,
    val totalDiscs: Int? = null,
    val albumType: String? = null,
    val upc: String? = null,
    val label: String? = null,
    val explicit: Boolean? = null,
    val tracks: List<ProviderTrack> = emptyList(),
)

@Serializable
data class ProviderArtist(
    val providerId: String,
    val providerArtistId: String,
    val name: String,
    val imageUrl: String? = null,
    val description: String? = null,
    val albums: List<ProviderAlbum> = emptyList(),
    val topTracks: List<ProviderTrack> = emptyList(),
)

@Serializable
data class ProviderPlaylist(
    val providerId: String,
    val providerPlaylistId: String,
    val title: String,
    val owner: String? = null,
    val description: String? = null,
    val artworkUrl: String? = null,
    val totalTracks: Int? = null,
    val tracks: List<ProviderTrack> = emptyList(),
)

/**
 * Standardized playback source returned by [MusicProvider.getStream] and
 * [com.music.aurabeat.data.providers.streaming.StreamingResolver].
 *
 * Temporary signed URLs and [headers] must NOT be persisted in metadata caches
 * or emitted verbatim in ordinary logs — use [toSafeSummary] for logging.
 */
@Serializable
data class PlaybackSource(
    val providerId: String,
    val providerTrackId: String,
    val streamUrl: String,
    val mimeType: String? = null,
    val codec: String? = null,
    val container: String? = null,
    val transport: String? = null,
    val bitrateKbps: Int? = null,
    val sampleRateHz: Int? = null,
    val bitDepth: Int? = null,
    val channelCount: Int? = null,
    val qualityTier: AudioQualityTier = AudioQualityTier.UNKNOWN,
    val durationSec: Int? = null,
    val expiresAtEpochMs: Long? = null,
    val requiredHeaders: Map<String, String> = emptyMap(),
    val drmRequired: Boolean = false,
    val isPreview: Boolean = false,
    val isLocalFile: Boolean = false,
    val bitrateInferred: Boolean = false,
    val error: ProviderError? = null,
) {
    fun isExpired(nowEpochMs: Long): Boolean =
        expiresAtEpochMs != null && nowEpochMs >= expiresAtEpochMs

    fun toSafeSummary(): String = buildString {
        append("provider=").append(providerId)
        append(" trackId=").append(providerTrackId)
        append(" url=").append(SecretRedactor.sanitizeUrl(streamUrl).take(120))
        mimeType?.let { append(" mime=").append(it) }
        codec?.let { append(" codec=").append(it) }
        container?.let { append(" container=").append(it) }
        bitrateKbps?.let { append(" kbps=").append(it) }
        sampleRateHz?.let { append(" hz=").append(it) }
        bitDepth?.let { append(" bits=").append(it) }
        channelCount?.let { append(" ch=").append(it) }
        append(" tier=").append(qualityTier.name)
        if (isPreview) append(" PREVIEW")
        if (drmRequired) append(" DRM")
        if (isLocalFile) append(" LOCAL")
        if (requiredHeaders.isNotEmpty()) {
            append(" headers=").append(SecretRedactor.redactHeaders(requiredHeaders).keys)
        }
    }
}

/** Backend-only provider configuration. Secrets are never logged or echoed in `toString()`. */
data class ProviderConfig(
    val providerId: String,
    val enabled: Boolean = true,
    val priority: Int = 100,
    val baseUrl: String = "",
    val countryCode: String = "US",
    val language: String = "en",
    val settings: Map<String, String> = emptyMap(),
    val credentials: ProviderCredentials = ProviderCredentials.None,
    val timeoutMs: Long = 15_000L,
    val maxRetries: Int = 2,
) {
    override fun toString(): String =
        "ProviderConfig(providerId=$providerId, enabled=$enabled, priority=$priority, " +
            "baseUrl=${SecretRedactor.sanitizeUrl(baseUrl)}, countryCode=$countryCode, " +
            "language=$language, hasCredentials=${credentials !is ProviderCredentials.None})"
}

/** Sealed credential variants kept separate per provider. */
sealed class ProviderCredentials {
    data object None : ProviderCredentials()
    data class ApiKey(val key: String) : ProviderCredentials() {
        override fun toString(): String = "ApiKey([REDACTED])"
    }
    data class BearerToken(val token: String, val expiresAtEpochMs: Long? = null) : ProviderCredentials() {
        override fun toString(): String = "BearerToken([REDACTED], expiresAtEpochMs=$expiresAtEpochMs)"
    }
    data class UsernamePassword(val username: String, val password: String) : ProviderCredentials() {
        override fun toString(): String = "UsernamePassword(username=$username, password=[REDACTED])"
    }
    data class SessionGrant(val grant: String) : ProviderCredentials() {
        override fun toString(): String = "SessionGrant([REDACTED])"
    }
}
