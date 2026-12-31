package com.music.aurabeat.data.providers.adapters

import com.music.aurabeat.data.YtMusicRepository
import com.music.aurabeat.data.innertube.StreamResolver
import com.music.aurabeat.data.model.BrowseType
import com.music.aurabeat.data.model.SearchFilter
import com.music.aurabeat.data.model.SearchResult
import com.music.aurabeat.data.providers.core.AudioQualityTier
import com.music.aurabeat.data.providers.core.MusicProvider
import com.music.aurabeat.data.providers.core.PlaybackCapabilities
import com.music.aurabeat.data.providers.core.PlaybackSource
import com.music.aurabeat.data.providers.core.ProviderAlbum
import com.music.aurabeat.data.providers.core.ProviderArtist
import com.music.aurabeat.data.providers.core.ProviderCapability
import com.music.aurabeat.data.providers.core.ProviderConfig
import com.music.aurabeat.data.providers.core.ProviderConnectionResult
import com.music.aurabeat.data.providers.core.ProviderDescriptor
import com.music.aurabeat.data.providers.core.ProviderError
import com.music.aurabeat.data.providers.core.ProviderResult
import com.music.aurabeat.data.providers.core.ProviderSourceRef
import com.music.aurabeat.data.providers.core.ProviderTestStatus
import com.music.aurabeat.data.providers.core.ProviderTrack
import com.music.aurabeat.data.providers.core.QualityOption
import com.music.aurabeat.data.sources.TrackMatcher
import kotlin.time.Clock

/**
 * Unified adapter over AuraBeat's existing YouTube Music backend
 * ([YtMusicRepository] + [StreamResolver]).
 *
 * Adapted alongside Mornye `ytmusic-spotiflac` v2.4.11 without replacing or
 * modifying AuraBeat's existing InnerTubeX/NewPipe resolution pipeline.
 */
class YouTubeMusicProviderAdapter(
    private val searchFn: suspend (String, SearchFilter) -> Result<List<SearchResult>> =
        { q, f -> YtMusicRepository.search(q, f) },
    private val resolveStreamFn: suspend (String) -> String =
        { id -> StreamResolver.resolve(id) },
) : MusicProvider {

    override val descriptor = ProviderDescriptor(
        id = PROVIDER_ID,
        displayName = "YouTube Music",
        version = "2.4.11",
        origin = "aurabeat-builtin + ytmusic-spotiflac.sflx",
        capabilities = setOf(
            ProviderCapability.METADATA_SEARCH,
            ProviderCapability.TRACK_DETAILS,
            ProviderCapability.STREAM_AUDIO,
            ProviderCapability.LYRICS,
            ProviderCapability.HOME_FEED,
        ),
        supportedFormats = setOf("opus", "aac", "m4a", "webm"),
        supportedPlatforms = setOf("android", "ios", "desktop"),
        requiresAuth = false,
        licensingNotes = "Uses AuraBeat's existing InnerTube/YouTube Music integration.",
        limitations = "Lossy audio only (no lossless tier). Signed URLs expire quickly.",
    )

    private var config = ProviderConfig(providerId = PROVIDER_ID)

    override suspend fun initialize(config: ProviderConfig): ProviderResult<Unit> {
        this.config = config
        return ProviderResult.Success(Unit)
    }

    override suspend fun dispose() = Unit

    override suspend fun testConnection(): ProviderConnectionResult {
        val started = Clock.System.now().toEpochMilliseconds()
        return searchFn("music", SearchFilter.SONGS).fold(
            onSuccess = {
                ProviderConnectionResult(
                    ok = true,
                    status = ProviderTestStatus.PASS,
                    latencyMs = Clock.System.now().toEpochMilliseconds() - started,
                    message = "YouTube Music reachable (${it.size} items)",
                )
            },
            onFailure = { err ->
                val pErr = ProviderError.fromThrowable(PROVIDER_ID, err)
                ProviderConnectionResult(
                    ok = false,
                    status = ProviderTestStatus.FAIL,
                    latencyMs = Clock.System.now().toEpochMilliseconds() - started,
                    message = pErr.message,
                    error = pErr,
                )
            },
        )
    }

    override suspend fun searchTracks(
        query: String,
        limit: Int,
        requestId: String?,
    ): ProviderResult<List<ProviderTrack>> {
        val q = query.trim()
        if (q.isEmpty()) return ProviderResult.Success(emptyList())
        return searchFn(q, SearchFilter.SONGS).fold(
            onSuccess = { results ->
                val tracks = results.filterIsInstance<SearchResult.Track>()
                    .take(limit.coerceIn(1, 50))
                    .map { it.song }
                    .map { song ->
                        ProviderTrack(
                            internalId = "$PROVIDER_ID:${song.videoId}",
                            providerId = PROVIDER_ID,
                            providerTrackId = song.videoId,
                            title = song.title,
                            artists = song.artist.split(',', '&').map(String::trim).filter(String::isNotBlank),
                            album = song.albumName,
                            durationMs = TrackMatcher.secondsOf(song.durationText)?.times(1000L),
                            artworkUrl = song.thumbnailUrl?.takeIf { it.isNotBlank() },
                            explicit = song.isExplicit,
                            qualityTier = AudioQualityTier.HIGH,
                            isPlayable = true,
                            availableSources = listOf(
                                ProviderSourceRef(
                                    providerId = PROVIDER_ID,
                                    providerTrackId = song.videoId,
                                    externalUrl = "https://music.youtube.com/watch?v=${song.videoId}",
                                    qualityTier = AudioQualityTier.HIGH,
                                ),
                            ),
                        )
                    }
                ProviderResult.Success(tracks)
            },
            onFailure = { ProviderResult.Failure(ProviderError.fromThrowable(PROVIDER_ID, it)) },
        )
    }

    override suspend fun searchAlbums(
        query: String,
        limit: Int,
        requestId: String?,
    ): ProviderResult<List<ProviderAlbum>> {
        val q = query.trim()
        if (q.isEmpty()) return ProviderResult.Success(emptyList())
        return searchFn(q, SearchFilter.ALBUMS).fold(
            onSuccess = { results ->
                val albums = results.filterIsInstance<SearchResult.Browse>()
                    .map { it.item }
                    .filter { it.type == BrowseType.ALBUM }
                    .take(limit.coerceIn(1, 30))
                    .map { item ->
                        ProviderAlbum(
                            providerId = PROVIDER_ID,
                            providerAlbumId = item.browseId,
                            title = item.title,
                            artists = listOfNotNull(item.subtitle.takeIf { it.isNotBlank() }),
                            artworkUrl = item.thumbnailUrl?.takeIf { it.isNotBlank() },
                        )
                    }
                ProviderResult.Success(albums)
            },
            onFailure = { ProviderResult.Failure(ProviderError.fromThrowable(PROVIDER_ID, it)) },
        )
    }

    override suspend fun searchArtists(
        query: String,
        limit: Int,
        requestId: String?,
    ): ProviderResult<List<ProviderArtist>> {
        val q = query.trim()
        if (q.isEmpty()) return ProviderResult.Success(emptyList())
        return searchFn(q, SearchFilter.ARTISTS).fold(
            onSuccess = { results ->
                val artists = results.filterIsInstance<SearchResult.Browse>()
                    .map { it.item }
                    .filter { it.type == BrowseType.ARTIST }
                    .take(limit.coerceIn(1, 30))
                    .map { item ->
                        ProviderArtist(
                            providerId = PROVIDER_ID,
                            providerArtistId = item.browseId,
                            name = item.title,
                            imageUrl = item.thumbnailUrl?.takeIf { it.isNotBlank() },
                        )
                    }
                ProviderResult.Success(artists)
            },
            onFailure = { ProviderResult.Failure(ProviderError.fromThrowable(PROVIDER_ID, it)) },
        )
    }

    override suspend fun getStream(
        trackId: String,
        requestedQuality: AudioQualityTier,
        requestId: String?,
    ): ProviderResult<PlaybackSource> {
        val cleanId = trackId.trim()
        if (cleanId.isEmpty()) {
            return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Track ID is blank"))
        }
        return runCatching { resolveStreamFn(cleanId) }.fold(
            onSuccess = { url ->
                if (url.isBlank()) {
                    ProviderResult.Failure(ProviderError.NotFound(PROVIDER_ID, "Empty YouTube stream URL for $cleanId"))
                } else {
                    ProviderResult.Success(
                        PlaybackSource(
                            providerId = PROVIDER_ID,
                            providerTrackId = cleanId,
                            streamUrl = url,
                            codec = "opus",
                            mimeType = "audio/opus",
                            container = "webm",
                            qualityTier = AudioQualityTier.HIGH,
                        ),
                    )
                }
            },
            onFailure = { ProviderResult.Failure(ProviderError.fromThrowable(PROVIDER_ID, it)) },
        )
    }

    override fun getPlaybackCapabilities(): PlaybackCapabilities = PlaybackCapabilities(
        canStream = true,
        canDownload = false,
        supportedCodecs = setOf("opus", "aac"),
        supportedContainers = setOf("webm", "m4a"),
        supportsSeek = true,
        notes = "Uses existing StreamResolver pipeline; lossy audio only.",
    )

    override fun getAvailableQualities(): List<QualityOption> = listOf(
        QualityOption("best", "Best Audio", "Opus/M4A audio direct from YouTube", AudioQualityTier.HIGH, "opus", 171),
    )

    companion object {
        const val PROVIDER_ID = "youtube"
    }
}
