package com.music.aurabeat.data.providers.adapters

import com.music.aurabeat.data.providers.adapters.AdapterJson.arr
import com.music.aurabeat.data.providers.adapters.AdapterJson.int
import com.music.aurabeat.data.providers.adapters.AdapterJson.long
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
import com.music.aurabeat.data.providers.core.ProviderResult
import com.music.aurabeat.data.providers.core.ProviderSourceRef
import com.music.aurabeat.data.providers.core.ProviderTestStatus
import com.music.aurabeat.data.providers.core.ProviderTrack
import com.music.aurabeat.data.providers.core.QualityOption
import io.ktor.http.encodeURLParameter
import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock

/**
 * Apple Music provider adapter adapted from Mornye `apple-music.sflx` v1.5.12
 * and aligned with AuraBeat's existing [com.music.aurabeat.data.sources.AmdlSource].
 *
 * Uses Apple's public iTunes Search/Lookup API for catalog metadata and
 * 30s AAC previews (explicitly flagged `isPreview = true` when no authorized
 * AMDL/amp-api full-track server is configured).
 */
class AppleMusicProviderAdapter(
    private val http: ProviderHttpClient = ProviderHttpClient(),
) : MusicProvider {

    override val descriptor = ProviderDescriptor(
        id = PROVIDER_ID,
        displayName = "Apple Music",
        version = "1.5.12",
        origin = "aurabeat-builtin (AmdlSource) + apple-music.sflx",
        capabilities = setOf(
            ProviderCapability.METADATA_SEARCH,
            ProviderCapability.TRACK_DETAILS,
            ProviderCapability.ALBUM_DETAILS,
            ProviderCapability.ARTIST_DETAILS,
            ProviderCapability.PREVIEW_ONLY,
            ProviderCapability.LYRICS,
            ProviderCapability.REQUIRES_SIGNED_SESSION,
        ),
        supportedFormats = setOf("aac", "alac", "eac3-joc"),
        supportedPlatforms = setOf("android", "ios", "desktop"),
        requiresAuth = false,
        licensingNotes = "Public iTunes Search/Lookup API for catalog & previews. Full ALAC/Atmos requires an authorized AMDL endpoint or signed Mornye session.",
        limitations = "Without a configured authorized server, only 30s AAC previews are returned (never labelled full-track).",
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
                    message = "Apple Music / iTunes catalog reachable",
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
        val country = config.countryCode.ifBlank { "US" }.uppercase()
        val url = "$ITUNES_SEARCH?term=${q.encodeURLParameter()}&media=music&entity=song&limit=${limit.coerceIn(1, 50)}&country=$country"
        return http.getText(PROVIDER_ID, url, headers = defaultHeaders(), requestId = requestId).fold(
            onSuccess = { body ->
                val root = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid iTunes JSON"))
                val tracks = root.arr("results").orEmpty().mapNotNull { (it as? JsonObject)?.let(::mapTrack) }
                ProviderResult.Success(tracks)
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun searchAlbums(
        query: String,
        limit: Int,
        requestId: String?,
    ): ProviderResult<List<ProviderAlbum>> {
        val country = config.countryCode.ifBlank { "US" }.uppercase()
        val url = "$ITUNES_SEARCH?term=${query.encodeURLParameter()}&media=music&entity=album&limit=${limit.coerceIn(1, 30)}&country=$country"
        return http.getText(PROVIDER_ID, url, headers = defaultHeaders(), requestId = requestId).fold(
            onSuccess = { body ->
                val root = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid iTunes album JSON"))
                val albums = root.arr("results").orEmpty().mapNotNull { elem ->
                    val o = elem as? JsonObject ?: return@mapNotNull null
                    val id = o.str("collectionId") ?: return@mapNotNull null
                    ProviderAlbum(
                        providerId = PROVIDER_ID,
                        providerAlbumId = id,
                        title = o.str("collectionName").orEmpty(),
                        artists = listOfNotNull(o.str("artistName")),
                        artworkUrl = upgradeArtwork(o.str("artworkUrl100")),
                        releaseDate = o.str("releaseDate")?.take(10),
                        totalTracks = o.int("trackCount"),
                        explicit = o.str("collectionExplicitness")?.equals("explicit", ignoreCase = true),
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
        val country = config.countryCode.ifBlank { "US" }.uppercase()
        val url = "$ITUNES_SEARCH?term=${query.encodeURLParameter()}&media=music&entity=musicArtist&limit=${limit.coerceIn(1, 30)}&country=$country"
        return http.getText(PROVIDER_ID, url, headers = defaultHeaders(), requestId = requestId).fold(
            onSuccess = { body ->
                val root = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid iTunes artist JSON"))
                val artists = root.arr("results").orEmpty().mapNotNull { elem ->
                    val o = elem as? JsonObject ?: return@mapNotNull null
                    val id = o.str("artistId") ?: return@mapNotNull null
                    ProviderArtist(
                        providerId = PROVIDER_ID,
                        providerArtistId = id,
                        name = o.str("artistName") ?: return@mapNotNull null,
                    )
                }
                ProviderResult.Success(artists)
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun getTrackDetails(trackId: String, requestId: String?): ProviderResult<ProviderTrack> {
        val url = "$ITUNES_LOOKUP?id=${trackId.encodeURLParameter()}&entity=song"
        return http.getText(PROVIDER_ID, url, headers = defaultHeaders(), requestId = requestId).fold(
            onSuccess = { body ->
                val obj = AdapterJson.parseObject(body)?.arr("results")?.firstOrNull() as? JsonObject
                    ?: return ProviderResult.Failure(ProviderError.NotFound(PROVIDER_ID, "Track not found: $trackId"))
                mapTrack(obj)?.let { ProviderResult.Success(it) }
                    ?: ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Missing Apple track fields"))
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun getAlbumDetails(albumId: String, requestId: String?): ProviderResult<ProviderAlbum> {
        val url = "$ITUNES_LOOKUP?id=${albumId.encodeURLParameter()}&entity=song"
        return http.getText(PROVIDER_ID, url, headers = defaultHeaders(), requestId = requestId).fold(
            onSuccess = { body ->
                val results = AdapterJson.parseObject(body)?.arr("results").orEmpty().mapNotNull { it as? JsonObject }
                val albumObj = results.firstOrNull { it.str("wrapperType") == "collection" }
                    ?: return ProviderResult.Failure(ProviderError.NotFound(PROVIDER_ID, "Album not found: $albumId"))
                val tracks = results.filter { it.str("wrapperType") == "track" }.mapNotNull(::mapTrack)
                ProviderResult.Success(
                    ProviderAlbum(
                        providerId = PROVIDER_ID,
                        providerAlbumId = albumObj.str("collectionId") ?: albumId,
                        title = albumObj.str("collectionName").orEmpty(),
                        artists = listOfNotNull(albumObj.str("artistName")),
                        artworkUrl = upgradeArtwork(albumObj.str("artworkUrl100")),
                        releaseDate = albumObj.str("releaseDate")?.take(10),
                        totalTracks = albumObj.int("trackCount") ?: tracks.size,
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
        // Only return preview when explicitly asked for preview; full ALAC/AAC requires an authorized server.
        if (requestedQuality != AudioQualityTier.PREVIEW && config.baseUrl.isBlank()) {
            return ProviderResult.Failure(
                ProviderError.VerificationRequired(
                    PROVIDER_ID,
                    "Full Apple Music playback requires an authorized AMDL server or verified signed session",
                ),
            )
        }
        val url = "$ITUNES_LOOKUP?id=${trackId.encodeURLParameter()}&entity=song"
        return http.getText(PROVIDER_ID, url, headers = defaultHeaders(), requestId = requestId).fold(
            onSuccess = { body ->
                val obj = AdapterJson.parseObject(body)?.arr("results")?.firstOrNull() as? JsonObject
                    ?: return ProviderResult.Failure(ProviderError.NotFound(PROVIDER_ID, "Apple track not found: $trackId"))
                val preview = obj.str("previewUrl")
                    ?: return ProviderResult.Failure(ProviderError.NotFound(PROVIDER_ID, "No preview URL for $trackId"))
                ProviderResult.Success(
                    PlaybackSource(
                        providerId = PROVIDER_ID,
                        providerTrackId = trackId,
                        streamUrl = preview,
                        codec = "aac",
                        container = "m4a",
                        mimeType = "audio/mp4",
                        bitrateKbps = 256,
                        qualityTier = AudioQualityTier.PREVIEW,
                        durationSec = 30,
                        isPreview = true,
                    ),
                )
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override fun getPlaybackCapabilities(): PlaybackCapabilities = PlaybackCapabilities(
        canStream = config.baseUrl.isNotBlank(),
        canDownload = false,
        previewOnly = config.baseUrl.isBlank(),
        supportedCodecs = setOf("aac", "alac", "eac3-joc"),
        supportedContainers = setOf("m4a"),
        requiresActiveAuth = true,
        notes = "Public iTunes catalog provides metadata and 30s AAC previews. Full playback requires an authorized server or signed session.",
    )

    override fun getAvailableQualities(): List<QualityOption> = listOf(
        QualityOption("ALAC_LOSSLESS", "ALAC Lossless", "Apple Lossless (requires authorized server)", AudioQualityTier.LOSSLESS, "alac"),
        QualityOption("DOLBY_ATMOS", "Dolby Atmos", "Spatial audio (requires authorized server)", AudioQualityTier.DOLBY_ATMOS, "eac3-joc"),
        QualityOption("AAC_256", "AAC 256 kbps", "AAC 256 kbps (preview only without auth)", AudioQualityTier.PREVIEW, "aac", 256),
    )

    override fun cancelRequest(requestId: String): Boolean = http.cancelRequest(requestId)

    private fun mapTrack(o: JsonObject): ProviderTrack? {
        val id = o.str("trackId") ?: return null
        val title = o.str("trackName") ?: return null
        return ProviderTrack(
            internalId = "$PROVIDER_ID:$id",
            providerId = PROVIDER_ID,
            providerTrackId = id,
            title = title,
            artists = listOfNotNull(o.str("artistName")).ifEmpty { listOf("Unknown Artist") },
            album = o.str("collectionName"),
            albumId = o.str("collectionId"),
            durationMs = o.long("trackTimeMillis"),
            artworkUrl = upgradeArtwork(o.str("artworkUrl100")),
            explicit = o.str("trackExplicitness")?.equals("explicit", ignoreCase = true),
            releaseDate = o.str("releaseDate")?.take(10),
            trackNumber = o.int("trackNumber"),
            discNumber = o.int("discNumber"),
            genre = o.str("primaryGenreName"),
            qualityTier = if (config.baseUrl.isNotBlank()) AudioQualityTier.LOSSLESS else AudioQualityTier.PREVIEW,
            isPreviewOnly = config.baseUrl.isBlank(),
            isPlayable = config.baseUrl.isNotBlank(),
            availableSources = listOf(
                ProviderSourceRef(
                    providerId = PROVIDER_ID,
                    providerTrackId = id,
                    externalUrl = o.str("trackViewUrl"),
                    qualityTier = AudioQualityTier.PREVIEW,
                    isPreviewOnly = config.baseUrl.isBlank(),
                ),
            ),
        )
    }

    private fun upgradeArtwork(url: String?): String? = url
        ?.replace("100x100bb", "600x600bb")
        ?.replace("http://", "https://")

    private fun defaultHeaders(): Map<String, String> = mapOf("Accept" to "application/json")

    companion object {
        const val PROVIDER_ID = "apple-music"
        private const val ITUNES_SEARCH = "https://itunes.apple.com/search"
        private const val ITUNES_LOOKUP = "https://itunes.apple.com/lookup"
    }
}
