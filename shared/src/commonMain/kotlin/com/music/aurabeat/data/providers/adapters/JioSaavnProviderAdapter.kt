package com.music.aurabeat.data.providers.adapters

import com.music.aurabeat.data.jiosaavn.JioSaavnService
import com.music.aurabeat.data.jiosaavn.RawSongItem
import com.music.aurabeat.data.jiosaavn.SaavnStream
import com.music.aurabeat.data.jiosaavn.prioritizeExplicit
import com.music.aurabeat.data.jiosaavn.selectBestSaavnStream
import com.music.aurabeat.data.providers.adapters.AdapterJson.arr
import com.music.aurabeat.data.providers.adapters.AdapterJson.obj
import com.music.aurabeat.data.providers.adapters.AdapterJson.str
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
import com.music.aurabeat.data.providers.core.ProviderHttpClient
import com.music.aurabeat.data.providers.core.ProviderPlaylist
import com.music.aurabeat.data.providers.core.ProviderResult
import com.music.aurabeat.data.providers.core.ProviderSourceRef
import com.music.aurabeat.data.providers.core.ProviderTestStatus
import com.music.aurabeat.data.providers.core.ProviderTrack
import com.music.aurabeat.data.providers.core.QualityOption
import com.music.aurabeat.platform.desEcbDecrypt
import io.ktor.http.encodeURLParameter
import kotlinx.serialization.json.JsonObject
import kotlin.io.encoding.Base64
import kotlin.time.Clock

/**
 * Unified adapter for JioSaavn combining AuraBeat's existing [JioSaavnService]
 * with album/artist/playlist metadata endpoints from Mornye `jiosaavn.sflx` v1.0.10.
 */
class JioSaavnProviderAdapter(
    private val http: ProviderHttpClient = ProviderHttpClient(),
    private val searchOverride: (suspend (String) -> List<RawSongItem>)? = null,
    private val streamOverride: (suspend (String) -> SaavnStream?)? = null,
) : MusicProvider {

    override val descriptor = ProviderDescriptor(
        id = PROVIDER_ID,
        displayName = "JioSaavn",
        version = "1.0.10",
        origin = "aurabeat-builtin + jiosaavn.sflx",
        capabilities = setOf(
            ProviderCapability.METADATA_SEARCH,
            ProviderCapability.TRACK_DETAILS,
            ProviderCapability.ALBUM_DETAILS,
            ProviderCapability.ARTIST_DETAILS,
            ProviderCapability.PLAYLIST_DETAILS,
            ProviderCapability.STREAM_AUDIO,
            ProviderCapability.HOME_FEED,
        ),
        supportedFormats = setOf("aac", "mp4"),
        supportedPlatforms = setOf("android", "ios", "desktop"),
        requiresAuth = false,
        licensingNotes = "Public JioSaavn API endpoints.",
        limitations = "Lossy AAC up to 320 kbps only; no lossless tier. Catalogue collisions possible.",
    )

    private var config = ProviderConfig(providerId = PROVIDER_ID)

    override suspend fun initialize(config: ProviderConfig): ProviderResult<Unit> {
        this.config = config
        return ProviderResult.Success(Unit)
    }

    override suspend fun dispose() {
        http.cancelAllRequests()
    }

    override suspend fun testConnection(): ProviderConnectionResult {
        val started = Clock.System.now().toEpochMilliseconds()
        return searchTracks("test", limit = 1).fold(
            onSuccess = {
                ProviderConnectionResult(
                    ok = true,
                    status = ProviderTestStatus.PASS,
                    latencyMs = Clock.System.now().toEpochMilliseconds() - started,
                    message = "JioSaavn reachable",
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

    override suspend fun searchTracks(
        query: String,
        limit: Int,
        requestId: String?,
    ): ProviderResult<List<ProviderTrack>> {
        val q = query.trim()
        if (q.isEmpty()) return ProviderResult.Success(emptyList())
        return runCatching {
            val raw = searchOverride?.invoke(q) ?: JioSaavnService.searchSongs(q)
            prioritizeExplicit(raw).take(limit.coerceIn(1, 50)).map(::mapRawSong)
        }.fold(
            onSuccess = { ProviderResult.Success(it) },
            onFailure = { ProviderResult.Failure(ProviderError.fromThrowable(PROVIDER_ID, it)) },
        )
    }

    override suspend fun searchAlbums(
        query: String,
        limit: Int,
        requestId: String?,
    ): ProviderResult<List<ProviderAlbum>> {
        val url = "$API_BASE?__call=search.getAlbumResults&q=${query.encodeURLParameter()}&_format=json&_marker=0&api_version=4&ctx=web6dot0&n=${limit.coerceIn(1, 30)}&p=1"
        return http.getText(PROVIDER_ID, url, headers = defaultHeaders(), requestId = requestId).fold(
            onSuccess = { body ->
                val root = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid album search JSON"))
                val albums = root.arr("results").orEmpty().mapNotNull { elem ->
                    val o = elem as? JsonObject ?: return@mapNotNull null
                    val id = o.str("id") ?: return@mapNotNull null
                    val title = o.str("title") ?: return@mapNotNull null
                    val artists = o.str("subtitle")?.split(',')?.map(String::trim)?.filter(String::isNotBlank).orEmpty()
                    ProviderAlbum(
                        providerId = PROVIDER_ID,
                        providerAlbumId = id,
                        title = title,
                        artists = artists,
                        artworkUrl = upgradeArtwork(o.str("image")),
                        releaseDate = o.str("year"),
                    )
                }
                ProviderResult.Success(albums)
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun searchArtists(
        query: String,
        limit: Int,
        requestId: String?,
    ): ProviderResult<List<ProviderArtist>> {
        val url = "$API_BASE?__call=search.getArtistResults&q=${query.encodeURLParameter()}&_format=json&_marker=0&api_version=4&ctx=web6dot0&n=${limit.coerceIn(1, 30)}&p=1"
        return http.getText(PROVIDER_ID, url, headers = defaultHeaders(), requestId = requestId).fold(
            onSuccess = { body ->
                val root = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid artist search JSON"))
                val artists = root.arr("results").orEmpty().mapNotNull { elem ->
                    val o = elem as? JsonObject ?: return@mapNotNull null
                    val id = o.str("id") ?: return@mapNotNull null
                    val name = o.str("name") ?: o.str("title") ?: return@mapNotNull null
                    ProviderArtist(
                        providerId = PROVIDER_ID,
                        providerArtistId = id,
                        name = name,
                        imageUrl = upgradeArtwork(o.str("image")),
                    )
                }
                ProviderResult.Success(artists)
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun getTrackDetails(
        trackId: String,
        requestId: String?,
    ): ProviderResult<ProviderTrack> {
        val url = "$API_BASE?__call=song.getDetails&pids=${trackId.encodeURLParameter()}&_format=json&_marker=0&api_version=4&ctx=android"
        return http.getText(PROVIDER_ID, url, headers = defaultHeaders(), requestId = requestId).fold(
            onSuccess = { body ->
                val root = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid track JSON"))
                val songObj = (root.arr("songs")?.firstOrNull() as? JsonObject)
                    ?: (root.values.firstOrNull { it is JsonObject } as? JsonObject)
                    ?: return ProviderResult.Failure(ProviderError.NotFound(PROVIDER_ID, "Track not found: $trackId"))
                val raw = runCatching { AdapterJson.json.decodeFromJsonElement(RawSongItem.serializer(), songObj) }.getOrNull()
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Could not parse track details"))
                ProviderResult.Success(mapRawSong(raw))
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun getAlbumDetails(
        albumId: String,
        requestId: String?,
    ): ProviderResult<ProviderAlbum> {
        val url = "$API_BASE?__call=content.getAlbumDetails&albumid=${albumId.encodeURLParameter()}&_format=json&_marker=0&api_version=4&ctx=web6dot0"
        return http.getText(PROVIDER_ID, url, headers = defaultHeaders(), requestId = requestId).fold(
            onSuccess = { body ->
                val root = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid album JSON"))
                val tracks = root.arr("list").orEmpty().mapNotNull { elem ->
                    val o = elem as? JsonObject ?: return@mapNotNull null
                    runCatching { AdapterJson.json.decodeFromJsonElement(RawSongItem.serializer(), o) }
                        .getOrNull()?.let(::mapRawSong)
                }
                ProviderResult.Success(
                    ProviderAlbum(
                        providerId = PROVIDER_ID,
                        providerAlbumId = root.str("id") ?: albumId,
                        title = root.str("title").orEmpty(),
                        artists = listOfNotNull(root.str("subtitle")),
                        artworkUrl = upgradeArtwork(root.str("image")),
                        releaseDate = root.str("year"),
                        totalTracks = tracks.size,
                        tracks = tracks,
                    ),
                )
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun getPlaylistDetails(
        playlistId: String,
        requestId: String?,
    ): ProviderResult<ProviderPlaylist> {
        val url = "$API_BASE?__call=playlist.getDetails&listid=${playlistId.encodeURLParameter()}&_format=json&_marker=0&api_version=4&ctx=web6dot0"
        return http.getText(PROVIDER_ID, url, headers = defaultHeaders(), requestId = requestId).fold(
            onSuccess = { body ->
                val root = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid playlist JSON"))
                val tracks = root.arr("list").orEmpty().mapNotNull { elem ->
                    val o = elem as? JsonObject ?: return@mapNotNull null
                    runCatching { AdapterJson.json.decodeFromJsonElement(RawSongItem.serializer(), o) }
                        .getOrNull()?.let(::mapRawSong)
                }
                ProviderResult.Success(
                    ProviderPlaylist(
                        providerId = PROVIDER_ID,
                        providerPlaylistId = root.str("id") ?: playlistId,
                        title = root.str("title").orEmpty(),
                        owner = root.obj("more_info")?.str("firstname"),
                        artworkUrl = upgradeArtwork(root.str("image")),
                        totalTracks = tracks.size,
                        tracks = tracks,
                    ),
                )
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun getStream(
        trackId: String,
        requestedQuality: AudioQualityTier,
        requestId: String?,
    ): ProviderResult<PlaybackSource> {
        val resolved = runCatching {
            streamOverride?.invoke(trackId) ?: JioSaavnService.getStreamUrl(trackId)
        }.getOrElse {
            return ProviderResult.Failure(ProviderError.fromThrowable(PROVIDER_ID, it))
        } ?: return ProviderResult.Failure(ProviderError.NotFound(PROVIDER_ID, "No stream available for $trackId"))

        if (resolved.url.isBlank()) {
            return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Empty JioSaavn stream URL"))
        }

        val kbps = resolved.kbps
        val tier = when {
            kbps != null && kbps >= 256 -> AudioQualityTier.HIGH
            kbps != null && kbps > 0 -> AudioQualityTier.STANDARD
            else -> AudioQualityTier.UNKNOWN
        }
        return ProviderResult.Success(
            PlaybackSource(
                providerId = PROVIDER_ID,
                providerTrackId = trackId,
                streamUrl = resolved.url,
                codec = "aac",
                container = "mp4",
                mimeType = "audio/mp4",
                bitrateKbps = kbps,
                qualityTier = tier,
            ),
        )
    }

    override fun getPlaybackCapabilities(): PlaybackCapabilities = PlaybackCapabilities(
        canStream = true,
        canDownload = false,
        supportedCodecs = setOf("aac"),
        supportedContainers = setOf("mp4", "m4a"),
        supportsSeek = true,
        notes = "Direct AAC/MP4 streams up to 320 kbps where supported by the catalogue row.",
    )

    override fun getAvailableQualities(): List<QualityOption> = listOf(
        QualityOption("AAC_320", "AAC 320 kbps", "Highest quality JioSaavn offers", AudioQualityTier.HIGH, "aac", 320),
        QualityOption("AAC_160", "AAC 160 kbps", "Good quality, smaller files", AudioQualityTier.STANDARD, "aac", 160),
        QualityOption("AAC_96", "AAC 96 kbps", "Data saver", AudioQualityTier.STANDARD, "aac", 96),
        QualityOption("AAC_48", "AAC 48 kbps", "Low quality", AudioQualityTier.STANDARD, "aac", 48),
    )

    override fun cancelRequest(requestId: String): Boolean = http.cancelRequest(requestId)

    private fun mapRawSong(raw: RawSongItem): ProviderTrack {
        val artists = raw.moreInfo.artistMap.primaryArtists.map { it.name }.filter { it.isNotBlank() }
        val durationMs = raw.moreInfo.duration.toLongOrNull()?.times(1000L)
        val tier = if (raw.moreInfo.supports320) AudioQualityTier.HIGH else AudioQualityTier.STANDARD
        return ProviderTrack(
            internalId = "$PROVIDER_ID:${raw.id}",
            providerId = PROVIDER_ID,
            providerTrackId = raw.id,
            title = raw.title,
            artists = artists.ifEmpty { listOf("Unknown Artist") },
            album = raw.moreInfo.album.takeIf { it.isNotBlank() },
            albumId = raw.moreInfo.album_id.takeIf { it.isNotBlank() },
            durationMs = durationMs,
            artworkUrl = upgradeArtwork(raw.image),
            explicit = raw.isExplicit,
            qualityTier = tier,
            mimeType = "audio/mp4",
            availableSources = listOf(
                ProviderSourceRef(PROVIDER_ID, raw.id, qualityTier = tier),
            ),
        )
    }

    private fun upgradeArtwork(url: String?): String? = url
        ?.takeIf { it.isNotBlank() }
        ?.replace(Regex("150x150|50x50"), "500x500")
        ?.replace(Regex("^http://"), "https://")

    private fun defaultHeaders(): Map<String, String> = mapOf(
        "Accept" to "application/json",
        "Accept-Language" to "${config.language}-IN,${config.language};q=0.9",
        "User-Agent" to USER_AGENT,
    )

    companion object {
        const val PROVIDER_ID = "jiosaavn"
        private const val API_BASE = "https://www.jiosaavn.com/api.php"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

        /** Exposed for tests verifying decryption + rendition selection logic. */
        fun decryptAndSelect(encryptedUrl: String, supports320: Boolean): SaavnStream? {
            if (encryptedUrl.isBlank()) return null
            val decrypted = runCatching {
                desEcbDecrypt("38346591".encodeToByteArray(), Base64.Mime.decode(encryptedUrl))
                    .decodeToString().trim()
            }.getOrNull() ?: return null
            return selectBestSaavnStream(decrypted, supports320)
        }
    }
}
