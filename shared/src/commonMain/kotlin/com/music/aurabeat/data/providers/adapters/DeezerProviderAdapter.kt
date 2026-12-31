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
import com.music.aurabeat.data.providers.core.QualityOption
import com.music.aurabeat.data.sources.lossless.LosslessProvider
import com.music.aurabeat.data.sources.lossless.ZarzSession
import io.ktor.http.encodeURLParameter
import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock

/**
 * Deezer provider adapter adapted from Mornye `deezer.sflx` v1.3.15.
 *
 * Uses Deezer's public `api.deezer.com` endpoints for rich metadata, search,
 * ISRC lookups, and official 30-second previews (explicitly flagged
 * `isPreview = true`).
 *
 * IMPORTANT: Does NOT implement Blowfish/DRM decryption of Deezer's protected
 * CDN streams (`patternedFileTransform@1`). Full-track playback is honestly
 * reported as unavailable/AUTH_REQUIRED unless an authorized unencrypted
 * playback backend is provided.
 */
class DeezerProviderAdapter(
    private val http: ProviderHttpClient = ProviderHttpClient(),
    private val session: ZarzSession = ZarzSession("deezer@1.3.5") { LosslessProvider.userAgent },
) : MusicProvider {

    override val descriptor = ProviderDescriptor(
        id = PROVIDER_ID,
        displayName = "Deezer",
        version = "1.3.15",
        origin = "deezer.sflx",
        capabilities = setOf(
            ProviderCapability.METADATA_SEARCH,
            ProviderCapability.TRACK_DETAILS,
            ProviderCapability.ALBUM_DETAILS,
            ProviderCapability.PLAYLIST_DETAILS,
            ProviderCapability.ARTIST_DETAILS,
            ProviderCapability.PREVIEW_ONLY,
        ),
        supportedFormats = setOf("mp3"),
        supportedPlatforms = setOf("android", "ios", "desktop"),
        requiresAuth = false,
        licensingNotes = "Public api.deezer.com metadata + 30s official previews only.",
        limitations = "Full lossless FLAC requires Deezer's encrypted CDN transform (DRM/encryption not bypassed in AuraBeat).",
    )

    private var config = ProviderConfig(providerId = PROVIDER_ID)

    override suspend fun initialize(config: ProviderConfig): ProviderResult<Unit> {
        this.config = config
        session.reload()
        return ProviderResult.Success(Unit)
    }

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
            else -> ProviderResult.Failure(ProviderError.NotSupported(PROVIDER_ID, "Deezer requires a signed session grant"))
        }
    }

    override suspend fun refreshAuthentication(): ProviderResult<ProviderAuthState> {
        val renewed = runCatching { session.renewNow() }.getOrNull()
        return if (renewed != null) {
            ProviderResult.Success(authState())
        } else {
            ProviderResult.Failure(ProviderError.VerificationRequired(PROVIDER_ID, "Deezer session requires verification"))
        }
    }

    override fun isAuthenticated(): Boolean = session.verified.value

    override fun authState(): ProviderAuthState = ProviderAuthState(
        isAuthenticated = session.verified.value,
        method = "zarz_signed_session",
        expiresAtEpochMs = session.expiresAtMs.value,
        requiresUserAction = !session.verified.value,
        message = if (session.verified.value) "Verified (deezer@1.3.5)" else "Signed session verification required",
    )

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
                    message = "Deezer public metadata API reachable (full playback not supported)",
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
        val url = "$API_BASE/search/track?q=${q.encodeURLParameter()}&limit=${limit.coerceIn(1, 50)}"
        return http.getText(PROVIDER_ID, url, headers = defaultHeaders(), requestId = requestId).fold(
            onSuccess = { body ->
                val root = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid Deezer search JSON"))
                root.obj("error")?.let { err ->
                    return ProviderResult.Failure(
                        ProviderError.InvalidResponse(PROVIDER_ID, err.str("message") ?: "Deezer API error"),
                    )
                }
                val tracks = root.arr("data").orEmpty().mapNotNull { (it as? JsonObject)?.let(::mapTrack) }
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
        val url = "$API_BASE/search/album?q=${query.encodeURLParameter()}&limit=${limit.coerceIn(1, 30)}"
        return http.getText(PROVIDER_ID, url, headers = defaultHeaders(), requestId = requestId).fold(
            onSuccess = { body ->
                val root = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid Deezer album JSON"))
                val albums = root.arr("data").orEmpty().mapNotNull { (it as? JsonObject)?.let(::mapAlbum) }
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
        val url = "$API_BASE/search/artist?q=${query.encodeURLParameter()}&limit=${limit.coerceIn(1, 30)}"
        return http.getText(PROVIDER_ID, url, headers = defaultHeaders(), requestId = requestId).fold(
            onSuccess = { body ->
                val root = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid Deezer artist JSON"))
                val artists = root.arr("data").orEmpty().mapNotNull { (it as? JsonObject)?.let(::mapArtist) }
                ProviderResult.Success(artists)
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun getTrackDetails(trackId: String, requestId: String?): ProviderResult<ProviderTrack> {
        val path = if (trackId.startsWith("isrc:", ignoreCase = true)) "track/$trackId" else "track/${trackId.encodeURLParameter()}"
        return http.getText(PROVIDER_ID, "$API_BASE/$path", headers = defaultHeaders(), requestId = requestId).fold(
            onSuccess = { body ->
                val obj = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid track JSON"))
                if (obj.obj("error") != null) {
                    return ProviderResult.Failure(ProviderError.NotFound(PROVIDER_ID, "Deezer track not found: $trackId"))
                }
                mapTrack(obj)?.let { ProviderResult.Success(it) }
                    ?: ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Missing Deezer track fields"))
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun getAlbumDetails(albumId: String, requestId: String?): ProviderResult<ProviderAlbum> {
        return http.getText(PROVIDER_ID, "$API_BASE/album/${albumId.encodeURLParameter()}", headers = defaultHeaders(), requestId = requestId).fold(
            onSuccess = { body ->
                val obj = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid album JSON"))
                val album = mapAlbum(obj)
                    ?: return ProviderResult.Failure(ProviderError.NotFound(PROVIDER_ID, "Deezer album not found: $albumId"))
                val tracks = obj.obj("tracks")?.arr("data").orEmpty().mapNotNull { (it as? JsonObject)?.let(::mapTrack) }
                ProviderResult.Success(album.copy(tracks = tracks))
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun getPlaylistDetails(playlistId: String, requestId: String?): ProviderResult<ProviderPlaylist> {
        return http.getText(PROVIDER_ID, "$API_BASE/playlist/${playlistId.encodeURLParameter()}", headers = defaultHeaders(), requestId = requestId).fold(
            onSuccess = { body ->
                val obj = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid playlist JSON"))
                val id = obj.str("id") ?: return ProviderResult.Failure(ProviderError.NotFound(PROVIDER_ID, "Playlist not found"))
                val tracks = obj.obj("tracks")?.arr("data").orEmpty().mapNotNull { (it as? JsonObject)?.let(::mapTrack) }
                ProviderResult.Success(
                    ProviderPlaylist(
                        providerId = PROVIDER_ID,
                        providerPlaylistId = id,
                        title = obj.str("title").orEmpty(),
                        owner = obj.obj("creator")?.str("name"),
                        description = obj.str("description"),
                        artworkUrl = obj.str("picture_big") ?: obj.str("picture_medium"),
                        totalTracks = obj.int("nb_tracks") ?: tracks.size,
                        tracks = tracks,
                    ),
                )
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun getArtistDetails(artistId: String, requestId: String?): ProviderResult<ProviderArtist> {
        return http.getText(PROVIDER_ID, "$API_BASE/artist/${artistId.encodeURLParameter()}", headers = defaultHeaders(), requestId = requestId).fold(
            onSuccess = { body ->
                val obj = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid artist JSON"))
                mapArtist(obj)?.let { ProviderResult.Success(it) }
                    ?: ProviderResult.Failure(ProviderError.NotFound(PROVIDER_ID, "Artist not found: $artistId"))
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    /**
     * Returns Deezer's official 30-second MP3 preview explicitly marked
     * `isPreview = true` and `AudioQualityTier.PREVIEW`, so callers never
     * mistake it for a full track.
     */
    override suspend fun getStream(
        trackId: String,
        requestedQuality: AudioQualityTier,
        requestId: String?,
    ): ProviderResult<PlaybackSource> {
        if (requestedQuality != AudioQualityTier.PREVIEW) {
            return ProviderResult.Failure(
                ProviderError.DrmProtected(
                    PROVIDER_ID,
                    "Deezer full-track playback requires encrypted CDN transform / authorized Mornye runtime; only 30s previews are available via public API",
                ),
            )
        }
        return http.getText(PROVIDER_ID, "$API_BASE/track/${trackId.encodeURLParameter()}", headers = defaultHeaders(), requestId = requestId).fold(
            onSuccess = { body ->
                val obj = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid track JSON"))
                val preview = obj.str("preview")
                    ?: return ProviderResult.Failure(ProviderError.NotFound(PROVIDER_ID, "No preview URL for Deezer track $trackId"))
                ProviderResult.Success(
                    PlaybackSource(
                        providerId = PROVIDER_ID,
                        providerTrackId = trackId,
                        streamUrl = preview,
                        codec = "mp3",
                        container = "mp3",
                        mimeType = "audio/mpeg",
                        bitrateKbps = 128,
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
        canStream = false,
        canDownload = false,
        previewOnly = true,
        supportedCodecs = setOf("mp3"),
        supportedContainers = setOf("mp3"),
        drmRequired = true,
        requiresActiveAuth = true,
        notes = "Full FLAC requires Deezer's encrypted CDN transform (not bypassed). Public API supplies metadata + 30s preview only.",
    )

    override fun getAvailableQualities(): List<QualityOption> = listOf(
        QualityOption("preview", "30s Preview (MP3)", "Official Deezer public preview clip", AudioQualityTier.PREVIEW, "mp3", 128),
    )

    override fun cancelRequest(requestId: String): Boolean = http.cancelRequest(requestId)

    private fun mapTrack(obj: JsonObject): ProviderTrack? {
        val id = obj.str("id") ?: return null
        val title = obj.str("title") ?: return null
        val artist = obj.obj("artist")?.str("name")
        val album = obj.obj("album")
        return ProviderTrack(
            internalId = "$PROVIDER_ID:$id",
            providerId = PROVIDER_ID,
            providerTrackId = id,
            title = title,
            artists = listOfNotNull(artist).ifEmpty { listOf("Unknown Artist") },
            album = album?.str("title"),
            albumId = album?.str("id"),
            durationMs = obj.long("duration")?.times(1000L),
            artworkUrl = album?.str("cover_xl") ?: album?.str("cover_big") ?: album?.str("cover_medium"),
            isrc = obj.str("isrc"),
            explicit = obj.bool("explicit_lyrics"),
            releaseDate = obj.str("release_date"),
            trackNumber = obj.int("track_position"),
            discNumber = obj.int("disk_number"),
            qualityTier = AudioQualityTier.PREVIEW,
            isPreviewOnly = true,
            isPlayable = false,
            availableSources = listOf(
                ProviderSourceRef(
                    providerId = PROVIDER_ID,
                    providerTrackId = id,
                    isrc = obj.str("isrc"),
                    externalUrl = obj.str("link"),
                    qualityTier = AudioQualityTier.PREVIEW,
                    isPreviewOnly = true,
                ),
            ),
        )
    }

    private fun mapAlbum(obj: JsonObject): ProviderAlbum? {
        val id = obj.str("id") ?: return null
        return ProviderAlbum(
            providerId = PROVIDER_ID,
            providerAlbumId = id,
            title = obj.str("title").orEmpty(),
            artists = listOfNotNull(obj.obj("artist")?.str("name")),
            artworkUrl = obj.str("cover_xl") ?: obj.str("cover_big") ?: obj.str("cover_medium"),
            releaseDate = obj.str("release_date"),
            totalTracks = obj.int("nb_tracks"),
            upc = obj.str("upc"),
            label = obj.str("label"),
            explicit = obj.bool("explicit_lyrics"),
        )
    }

    private fun mapArtist(obj: JsonObject): ProviderArtist? {
        val id = obj.str("id") ?: return null
        return ProviderArtist(
            providerId = PROVIDER_ID,
            providerArtistId = id,
            name = obj.str("name") ?: return null,
            imageUrl = obj.str("picture_xl") ?: obj.str("picture_big") ?: obj.str("picture_medium"),
        )
    }

    private fun defaultHeaders(): Map<String, String> = mapOf("Accept" to "application/json")

    companion object {
        const val PROVIDER_ID = "deezer"
        private const val API_BASE = "https://api.deezer.com"
    }
}
