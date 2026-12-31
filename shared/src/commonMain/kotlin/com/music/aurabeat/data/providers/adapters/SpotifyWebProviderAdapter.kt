package com.music.aurabeat.data.providers.adapters

import com.music.aurabeat.data.providers.adapters.AdapterJson.arr
import com.music.aurabeat.data.providers.adapters.AdapterJson.bool
import com.music.aurabeat.data.providers.adapters.AdapterJson.int
import com.music.aurabeat.data.providers.adapters.AdapterJson.long
import com.music.aurabeat.data.providers.adapters.AdapterJson.obj
import com.music.aurabeat.data.providers.adapters.AdapterJson.str
import com.music.aurabeat.data.providers.core.AudioQualityTier
import com.music.aurabeat.data.providers.core.MusicProvider
import com.music.aurabeat.data.providers.core.PlaybackCapabilities
import com.music.aurabeat.data.providers.core.PlaybackSource
import com.music.aurabeat.data.providers.core.ProviderAlbum
import com.music.aurabeat.data.providers.core.ProviderArtist
import com.music.aurabeat.data.providers.core.ProviderAuthState
import com.music.aurabeat.data.providers.core.ProviderCapability
import com.music.aurabeat.data.providers.core.ProviderConfig
import com.music.aurabeat.data.providers.core.ProviderConnectionResult
import com.music.aurabeat.data.providers.core.ProviderCredentials
import com.music.aurabeat.data.providers.core.ProviderDescriptor
import com.music.aurabeat.data.providers.core.ProviderError
import com.music.aurabeat.data.providers.core.ProviderHttpClient
import com.music.aurabeat.data.providers.core.ProviderPlaylist
import com.music.aurabeat.data.providers.core.ProviderResult
import com.music.aurabeat.data.providers.core.ProviderSourceRef
import com.music.aurabeat.data.providers.core.ProviderTestStatus
import com.music.aurabeat.data.providers.core.ProviderTrack
import io.ktor.http.encodeURLParameter
import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock

/**
 * Spotify Web metadata-only provider adapter adapted from Mornye `spotify-web.sflx` v1.10.10.
 *
 * Strictly matches `PROVIDER_API_INDEX.json`: `types: ["metadata_provider"]`,
 * `qualityOptions: []`. Uses an authorized Spotify Bearer token when supplied,
 * and honestly returns `AUTH_REQUIRED` when Spotify rejects anonymous access.
 * Never attempts DRM bypass or unauthorized audio extraction.
 */
class SpotifyWebProviderAdapter(
    private val http: ProviderHttpClient = ProviderHttpClient(),
) : MusicProvider {

    override val descriptor = ProviderDescriptor(
        id = PROVIDER_ID,
        displayName = "Spotify Web",
        version = "1.10.10",
        origin = "spotify-web.sflx",
        capabilities = setOf(
            ProviderCapability.METADATA_SEARCH,
            ProviderCapability.TRACK_DETAILS,
            ProviderCapability.ALBUM_DETAILS,
            ProviderCapability.PLAYLIST_DETAILS,
            ProviderCapability.ARTIST_DETAILS,
            ProviderCapability.HOME_FEED,
            ProviderCapability.REQUIRES_USER_CREDENTIALS,
        ),
        supportedFormats = emptySet(),
        supportedPlatforms = setOf("android", "ios", "desktop"),
        requiresAuth = true,
        licensingNotes = "Metadata-only provider. Requires authorized Spotify Web API Bearer token.",
        limitations = "No audio streaming or downloads supported (DRM-protected platform).",
    )

    private var config = ProviderConfig(providerId = PROVIDER_ID)
    private var accessToken: String? = null
    private var tokenExpiresAtMs: Long? = null

    override suspend fun initialize(config: ProviderConfig): ProviderResult<Unit> {
        this.config = config
        val creds = config.credentials
        if (creds is ProviderCredentials.BearerToken) {
            accessToken = creds.token.trim().takeIf { it.isNotEmpty() }
            tokenExpiresAtMs = creds.expiresAtEpochMs
        }
        return ProviderResult.Success(Unit)
    }

    override suspend fun dispose() {
        http.cancelAllRequests()
        accessToken = null
    }

    override suspend fun authenticate(credentials: ProviderCredentials): ProviderResult<ProviderAuthState> {
        return when (credentials) {
            is ProviderCredentials.BearerToken -> {
                accessToken = credentials.token.trim().takeIf { it.isNotEmpty() }
                tokenExpiresAtMs = credentials.expiresAtEpochMs
                ProviderResult.Success(authState())
            }
            ProviderCredentials.None -> {
                accessToken = null
                tokenExpiresAtMs = null
                ProviderResult.Success(authState())
            }
            else -> ProviderResult.Failure(
                ProviderError.NotSupported(PROVIDER_ID, "Spotify Web accepts an authorized Bearer token"),
            )
        }
    }

    override fun isAuthenticated(): Boolean {
        val token = accessToken ?: return false
        if (token.isBlank()) return false
        val exp = tokenExpiresAtMs
        return exp == null || Clock.System.now().toEpochMilliseconds() < exp
    }

    override fun authState(): ProviderAuthState = ProviderAuthState(
        isAuthenticated = isAuthenticated(),
        method = if (isAuthenticated()) "bearer" else "none",
        expiresAtEpochMs = tokenExpiresAtMs,
        requiresUserAction = !isAuthenticated(),
        message = if (isAuthenticated()) "Authorized token loaded (metadata only)" else "Spotify Bearer token required",
    )

    override suspend fun testConnection(): ProviderConnectionResult {
        val started = Clock.System.now().toEpochMilliseconds()
        if (!isAuthenticated()) {
            return ProviderConnectionResult(
                ok = false,
                status = ProviderTestStatus.AUTH_REQUIRED,
                latencyMs = Clock.System.now().toEpochMilliseconds() - started,
                message = "Spotify Web requires an authorized Bearer token",
                error = ProviderError.Unauthorized(PROVIDER_ID, "Bearer token required"),
            )
        }
        return searchTracks("test", limit = 1).fold(
            onSuccess = {
                ProviderConnectionResult(
                    ok = true,
                    status = ProviderTestStatus.PASS,
                    latencyMs = Clock.System.now().toEpochMilliseconds() - started,
                    message = "Spotify metadata API reachable (metadata only)",
                )
            },
            onFailure = {
                ProviderConnectionResult(
                    ok = false,
                    status = if (it is ProviderError.Unauthorized) ProviderTestStatus.AUTH_REQUIRED else ProviderTestStatus.FAIL,
                    latencyMs = Clock.System.now().toEpochMilliseconds() - started,
                    message = it.message,
                    error = it,
                )
            },
        )
    }

    override suspend fun searchTracks(query: String, limit: Int, requestId: String?): ProviderResult<List<ProviderTrack>> {
        val token = requireToken() ?: return ProviderResult.Failure(
            ProviderError.Unauthorized(PROVIDER_ID, "Spotify Bearer token required"),
        )
        val url = "$API_BASE/search?q=${query.trim().encodeURLParameter()}&type=track&limit=${limit.coerceIn(1, 50)}"
        return http.getText(PROVIDER_ID, url, headers = authHeaders(token), requestId = requestId).fold(
            onSuccess = { body ->
                val items = AdapterJson.parseObject(body)?.obj("tracks")?.arr("items").orEmpty()
                ProviderResult.Success(items.mapNotNull { (it as? JsonObject)?.let(::mapTrack) })
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun searchAlbums(query: String, limit: Int, requestId: String?): ProviderResult<List<ProviderAlbum>> {
        val token = requireToken() ?: return ProviderResult.Failure(
            ProviderError.Unauthorized(PROVIDER_ID, "Spotify Bearer token required"),
        )
        val url = "$API_BASE/search?q=${query.trim().encodeURLParameter()}&type=album&limit=${limit.coerceIn(1, 30)}"
        return http.getText(PROVIDER_ID, url, headers = authHeaders(token), requestId = requestId).fold(
            onSuccess = { body ->
                val items = AdapterJson.parseObject(body)?.obj("albums")?.arr("items").orEmpty()
                ProviderResult.Success(items.mapNotNull { (it as? JsonObject)?.let(::mapAlbum) })
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun searchArtists(query: String, limit: Int, requestId: String?): ProviderResult<List<ProviderArtist>> {
        val token = requireToken() ?: return ProviderResult.Failure(
            ProviderError.Unauthorized(PROVIDER_ID, "Spotify Bearer token required"),
        )
        val url = "$API_BASE/search?q=${query.trim().encodeURLParameter()}&type=artist&limit=${limit.coerceIn(1, 30)}"
        return http.getText(PROVIDER_ID, url, headers = authHeaders(token), requestId = requestId).fold(
            onSuccess = { body ->
                val items = AdapterJson.parseObject(body)?.obj("artists")?.arr("items").orEmpty()
                ProviderResult.Success(items.mapNotNull { (it as? JsonObject)?.let(::mapArtist) })
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun getTrackDetails(trackId: String, requestId: String?): ProviderResult<ProviderTrack> {
        val token = requireToken() ?: return ProviderResult.Failure(
            ProviderError.Unauthorized(PROVIDER_ID, "Spotify Bearer token required"),
        )
        return http.getText(PROVIDER_ID, "$API_BASE/tracks/${trackId.encodeURLParameter()}", headers = authHeaders(token), requestId = requestId).fold(
            onSuccess = { body ->
                val obj = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid track JSON"))
                mapTrack(obj)?.let { ProviderResult.Success(it) }
                    ?: ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Missing Spotify track fields"))
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun getAlbumDetails(albumId: String, requestId: String?): ProviderResult<ProviderAlbum> {
        val token = requireToken() ?: return ProviderResult.Failure(
            ProviderError.Unauthorized(PROVIDER_ID, "Spotify Bearer token required"),
        )
        return http.getText(PROVIDER_ID, "$API_BASE/albums/${albumId.encodeURLParameter()}", headers = authHeaders(token), requestId = requestId).fold(
            onSuccess = { body ->
                val obj = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid album JSON"))
                val album = mapAlbum(obj)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Missing album fields"))
                val tracks = obj.obj("tracks")?.arr("items").orEmpty().mapNotNull { (it as? JsonObject)?.let(::mapTrack) }
                ProviderResult.Success(album.copy(tracks = tracks))
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun getPlaylistDetails(playlistId: String, requestId: String?): ProviderResult<ProviderPlaylist> {
        val token = requireToken() ?: return ProviderResult.Failure(
            ProviderError.Unauthorized(PROVIDER_ID, "Spotify Bearer token required"),
        )
        return http.getText(PROVIDER_ID, "$API_BASE/playlists/${playlistId.encodeURLParameter()}", headers = authHeaders(token), requestId = requestId).fold(
            onSuccess = { body ->
                val obj = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid playlist JSON"))
                val tracks = obj.obj("tracks")?.arr("items").orEmpty().mapNotNull { elem ->
                    (elem as? JsonObject)?.obj("track")?.let(::mapTrack)
                }
                ProviderResult.Success(
                    ProviderPlaylist(
                        providerId = PROVIDER_ID,
                        providerPlaylistId = obj.str("id") ?: playlistId,
                        title = obj.str("name").orEmpty(),
                        owner = obj.obj("owner")?.str("display_name"),
                        description = obj.str("description"),
                        artworkUrl = obj.arr("images")?.firstOrNull()?.let { (it as? JsonObject)?.str("url") },
                        totalTracks = obj.obj("tracks")?.int("total") ?: tracks.size,
                        tracks = tracks,
                    ),
                )
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun getArtistDetails(artistId: String, requestId: String?): ProviderResult<ProviderArtist> {
        val token = requireToken() ?: return ProviderResult.Failure(
            ProviderError.Unauthorized(PROVIDER_ID, "Spotify Bearer token required"),
        )
        return http.getText(PROVIDER_ID, "$API_BASE/artists/${artistId.encodeURLParameter()}", headers = authHeaders(token), requestId = requestId).fold(
            onSuccess = { body ->
                val obj = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid artist JSON"))
                mapArtist(obj)?.let { ProviderResult.Success(it) }
                    ?: ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Missing artist fields"))
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun getStream(
        trackId: String,
        requestedQuality: AudioQualityTier,
        requestId: String?,
    ): ProviderResult<PlaybackSource> = ProviderResult.Failure(
        ProviderError.NotSupported(PROVIDER_ID, "Spotify Web is metadata-only; DRM-protected playback is not supported"),
    )

    override fun getPlaybackCapabilities(): PlaybackCapabilities = PlaybackCapabilities(
        canStream = false,
        canDownload = false,
        drmRequired = true,
        requiresActiveAuth = true,
        notes = "Metadata-only provider (matches Mornye spotify-web.sflx).",
    )

    override fun cancelRequest(requestId: String): Boolean = http.cancelRequest(requestId)

    private fun requireToken(): String? = if (isAuthenticated()) accessToken else null

    private fun authHeaders(token: String): Map<String, String> = mapOf(
        "Authorization" to "Bearer $token",
        "Accept" to "application/json",
    )

    private fun mapTrack(o: JsonObject): ProviderTrack? {
        val id = o.str("id") ?: return null
        val title = o.str("name") ?: return null
        val artists = o.arr("artists").orEmpty().mapNotNull { (it as? JsonObject)?.str("name") }
        val album = o.obj("album")
        val isrc = o.obj("external_ids")?.str("isrc")
        return ProviderTrack(
            internalId = "$PROVIDER_ID:$id",
            providerId = PROVIDER_ID,
            providerTrackId = id,
            title = title,
            artists = artists.ifEmpty { listOf("Unknown Artist") },
            album = album?.str("name"),
            albumId = album?.str("id"),
            durationMs = o.long("duration_ms"),
            artworkUrl = album?.arr("images")?.firstOrNull()?.let { (it as? JsonObject)?.str("url") },
            isrc = isrc,
            explicit = o.bool("explicit"),
            releaseDate = album?.str("release_date"),
            trackNumber = o.int("track_number"),
            discNumber = o.int("disc_number"),
            qualityTier = AudioQualityTier.UNKNOWN,
            isPlayable = false,
            availableSources = listOf(
                ProviderSourceRef(
                    providerId = PROVIDER_ID,
                    providerTrackId = id,
                    isrc = isrc,
                    externalUrl = "https://open.spotify.com/track/$id",
                ),
            ),
        )
    }

    private fun mapAlbum(o: JsonObject): ProviderAlbum? {
        val id = o.str("id") ?: return null
        return ProviderAlbum(
            providerId = PROVIDER_ID,
            providerAlbumId = id,
            title = o.str("name").orEmpty(),
            artists = o.arr("artists").orEmpty().mapNotNull { (it as? JsonObject)?.str("name") },
            artworkUrl = o.arr("images")?.firstOrNull()?.let { (it as? JsonObject)?.str("url") },
            releaseDate = o.str("release_date"),
            totalTracks = o.int("total_tracks"),
            albumType = o.str("album_type"),
            upc = o.obj("external_ids")?.str("upc"),
            label = o.str("label"),
        )
    }

    private fun mapArtist(o: JsonObject): ProviderArtist? {
        val id = o.str("id") ?: return null
        return ProviderArtist(
            providerId = PROVIDER_ID,
            providerArtistId = id,
            name = o.str("name") ?: return null,
            imageUrl = o.arr("images")?.firstOrNull()?.let { (it as? JsonObject)?.str("url") },
        )
    }

    companion object {
        const val PROVIDER_ID = "spotify-web"
        private const val API_BASE = "https://api.spotify.com/v1"
    }
}
