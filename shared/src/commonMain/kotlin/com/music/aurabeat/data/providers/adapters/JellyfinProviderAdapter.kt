package com.music.aurabeat.data.providers.adapters

import com.music.aurabeat.data.providers.adapters.AdapterJson.arr
import com.music.aurabeat.data.providers.adapters.AdapterJson.int
import com.music.aurabeat.data.providers.adapters.AdapterJson.long
import com.music.aurabeat.data.providers.adapters.AdapterJson.obj
import com.music.aurabeat.data.providers.adapters.AdapterJson.str
import com.music.aurabeat.data.providers.authentication.ProviderAuthStore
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
import com.music.aurabeat.data.providers.streaming.AudioFormatInspector
import io.ktor.http.encodeURLParameter
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Clock
import kotlin.uuid.Uuid

/**
 * Self-hosted Jellyfin music server adapter ported from Mornye `jellyfin.sflx` v1.1.1.
 *
 * Supports API-key and username/password authentication, track/album/artist/playlist
 * search and metadata, lyrics retrieval, and ORIGINAL or transcoded streaming.
 */
class JellyfinProviderAdapter(
    private val http: ProviderHttpClient = ProviderHttpClient(),
    private val authStore: ProviderAuthStore = ProviderAuthStore(),
) : MusicProvider {

    override val descriptor = ProviderDescriptor(
        id = PROVIDER_ID,
        displayName = "Jellyfin",
        version = "1.1.1",
        origin = "jellyfin.sflx",
        capabilities = setOf(
            ProviderCapability.METADATA_SEARCH,
            ProviderCapability.TRACK_DETAILS,
            ProviderCapability.ALBUM_DETAILS,
            ProviderCapability.PLAYLIST_DETAILS,
            ProviderCapability.ARTIST_DETAILS,
            ProviderCapability.STREAM_AUDIO,
            ProviderCapability.DOWNLOAD_AUDIO,
            ProviderCapability.LYRICS,
            ProviderCapability.HOME_FEED,
            ProviderCapability.SELF_HOSTED,
            ProviderCapability.LOSSLESS_AUDIO,
            ProviderCapability.REQUIRES_SERVER_URL,
            ProviderCapability.REQUIRES_USER_CREDENTIALS,
        ),
        supportedFormats = setOf("flac", "alac", "wav", "aiff", "mp3", "aac", "ogg", "opus"),
        supportedPlatforms = setOf("android", "ios", "desktop"),
        requiresAuth = true,
        licensingNotes = "Connects strictly to the user's own authorized Jellyfin server.",
        limitations = "Requires server URL and API key or username/password.",
    )

    private var config = ProviderConfig(providerId = PROVIDER_ID)
    private var serverUrl: String = ""
    private var accessToken: String? = null
    private var userId: String? = null
    private var deviceId: String = "aurabeat-${Uuid.random().toHexString().take(16)}"

    override suspend fun initialize(config: ProviderConfig): ProviderResult<Unit> {
        this.config = config
        serverUrl = normalizeBaseUrl(config.baseUrl.ifBlank { config.settings["server_url"].orEmpty() })
        if (config.credentials !is ProviderCredentials.None) {
            return authenticate(config.credentials).map { Unit }
        }
        val savedToken = authStore.readSecret(PROVIDER_ID, "access_token")
        val savedUserId = authStore.readSecret(PROVIDER_ID, "user_id")
        if (!savedToken.isNullOrBlank() && !savedUserId.isNullOrBlank()) {
            accessToken = savedToken
            userId = savedUserId
        }
        return ProviderResult.Success(Unit)
    }

    override suspend fun dispose() {
        http.cancelAllRequests()
        accessToken = null
        userId = null
    }

    override suspend fun authenticate(credentials: ProviderCredentials): ProviderResult<ProviderAuthState> {
        if (serverUrl.isBlank()) {
            return ProviderResult.Failure(ProviderError.Misconfigured(PROVIDER_ID, "Jellyfin server URL is required"))
        }
        return when (credentials) {
            is ProviderCredentials.ApiKey -> {
                val resp = http.getText(
                    PROVIDER_ID,
                    "$serverUrl/Users",
                    headers = authHeaders(credentials.key),
                    maxRetries = 0,
                )
                resp.fold(
                    onSuccess = { body ->
                        val users = AdapterJson.parseElement(body) as? JsonArray
                            ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Unexpected /Users response"))
                        val wantedUser = config.settings["username"]?.lowercase().orEmpty()
                        val matched = users.mapNotNull { it as? JsonObject }.firstOrNull {
                            wantedUser.isBlank() || it.str("Name")?.lowercase() == wantedUser
                        } ?: return ProviderResult.Failure(ProviderError.Unauthorized(PROVIDER_ID, "No matching Jellyfin user found"))
                        val uid = matched.str("Id")
                            ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "User entry missing Id"))
                        accessToken = credentials.key
                        userId = uid
                        authStore.saveSecret(PROVIDER_ID, "access_token", accessToken)
                        authStore.saveSecret(PROVIDER_ID, "user_id", userId)
                        val state = ProviderAuthState(isAuthenticated = true, method = "api_key")
                        authStore.setState(PROVIDER_ID, state)
                        ProviderResult.Success(state)
                    },
                    onFailure = { ProviderResult.Failure(it) },
                )
            }
            is ProviderCredentials.UsernamePassword -> {
                val payload = buildJsonObject {
                    put("Username", credentials.username)
                    put("Pw", credentials.password)
                }.toString()
                val resp = http.postJson(
                    PROVIDER_ID,
                    "$serverUrl/Users/AuthenticateByName",
                    payload,
                    headers = authHeaders(null),
                    maxRetries = 0,
                )
                resp.fold(
                    onSuccess = { body ->
                        val root = AdapterJson.parseObject(body)
                            ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid login JSON"))
                        val token = root.str("AccessToken")
                        val uid = root.obj("User")?.str("Id")
                        if (token.isNullOrBlank() || uid.isNullOrBlank()) {
                            return ProviderResult.Failure(ProviderError.Unauthorized(PROVIDER_ID, "Login response missing token or user ID"))
                        }
                        accessToken = token
                        userId = uid
                        authStore.saveSecret(PROVIDER_ID, "access_token", token)
                        authStore.saveSecret(PROVIDER_ID, "user_id", uid)
                        val state = ProviderAuthState(isAuthenticated = true, method = "password")
                        authStore.setState(PROVIDER_ID, state)
                        ProviderResult.Success(state)
                    },
                    onFailure = { ProviderResult.Failure(it) },
                )
            }
            ProviderCredentials.None -> {
                accessToken = null
                userId = null
                authStore.clearProvider(PROVIDER_ID, listOf("access_token", "user_id"))
                ProviderResult.Success(ProviderAuthState(isAuthenticated = false, method = "none"))
            }
            else -> ProviderResult.Failure(ProviderError.NotSupported(PROVIDER_ID, "Unsupported credential type for Jellyfin"))
        }
    }

    override fun isAuthenticated(): Boolean =
        serverUrl.isNotBlank() && !accessToken.isNullOrBlank() && !userId.isNullOrBlank()

    override fun authState(): ProviderAuthState = ProviderAuthState(
        isAuthenticated = isAuthenticated(),
        method = if (isAuthenticated()) "jellyfin_token" else "none",
        requiresUserAction = !isAuthenticated(),
        message = when {
            serverUrl.isBlank() -> "Server URL required"
            !isAuthenticated() -> "API key or username/password required"
            else -> "Authenticated"
        },
    )

    override suspend fun testConnection(): ProviderConnectionResult {
        if (serverUrl.isBlank()) {
            return ProviderConnectionResult(
                ok = false,
                status = ProviderTestStatus.AUTH_REQUIRED,
                message = "Jellyfin server URL is not configured",
                error = ProviderError.Misconfigured(PROVIDER_ID, "Server URL is missing"),
            )
        }
        val started = Clock.System.now().toEpochMilliseconds()
        val pub = http.getText(PROVIDER_ID, "$serverUrl/System/Info/Public", headers = mapOf("Accept" to "application/json"))
        val elapsed = Clock.System.now().toEpochMilliseconds() - started
        return pub.fold(
            onSuccess = { body ->
                val info = AdapterJson.parseObject(body)
                val serverName = info?.str("ServerName") ?: "Jellyfin"
                val version = info?.str("Version").orEmpty()
                if (!isAuthenticated()) {
                    ProviderConnectionResult(
                        ok = false,
                        status = ProviderTestStatus.AUTH_REQUIRED,
                        latencyMs = elapsed,
                        message = "Reached $serverName $version; authentication required",
                        error = ProviderError.Unauthorized(PROVIDER_ID, "Credentials required"),
                    )
                } else {
                    ProviderConnectionResult(
                        ok = true,
                        status = ProviderTestStatus.PASS,
                        latencyMs = elapsed,
                        message = "Connected to $serverName $version",
                    )
                }
            },
            onFailure = {
                ProviderConnectionResult(
                    ok = false,
                    status = ProviderTestStatus.FAIL,
                    latencyMs = elapsed,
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
        val uid = requireUserId() ?: return ProviderResult.Failure(
            ProviderError.Unauthorized(PROVIDER_ID, "Jellyfin authentication required"),
        )
        val url = "$serverUrl/Items?UserId=$uid&Recursive=true&IncludeItemTypes=Audio&SearchTerm=${query.encodeURLParameter()}&Limit=${limit.coerceIn(1, 100)}&Fields=MediaSources,Path"
        return apiGet(url, requestId).fold(
            onSuccess = { body ->
                val items = AdapterJson.parseObject(body)?.arr("Items").orEmpty()
                ProviderResult.Success(items.mapNotNull { (it as? JsonObject)?.let(::mapTrack) })
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun searchAlbums(
        query: String,
        limit: Int,
        requestId: String?,
    ): ProviderResult<List<ProviderAlbum>> {
        val uid = requireUserId() ?: return ProviderResult.Failure(
            ProviderError.Unauthorized(PROVIDER_ID, "Jellyfin authentication required"),
        )
        val url = "$serverUrl/Items?UserId=$uid&Recursive=true&IncludeItemTypes=MusicAlbum&SearchTerm=${query.encodeURLParameter()}&Limit=${limit.coerceIn(1, 50)}"
        return apiGet(url, requestId).fold(
            onSuccess = { body ->
                val items = AdapterJson.parseObject(body)?.arr("Items").orEmpty()
                ProviderResult.Success(items.mapNotNull { (it as? JsonObject)?.let(::mapAlbum) })
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun searchArtists(
        query: String,
        limit: Int,
        requestId: String?,
    ): ProviderResult<List<ProviderArtist>> {
        val uid = requireUserId() ?: return ProviderResult.Failure(
            ProviderError.Unauthorized(PROVIDER_ID, "Jellyfin authentication required"),
        )
        val url = "$serverUrl/Artists?UserId=$uid&SearchTerm=${query.encodeURLParameter()}&Limit=${limit.coerceIn(1, 50)}"
        return apiGet(url, requestId).fold(
            onSuccess = { body ->
                val items = AdapterJson.parseObject(body)?.arr("Items").orEmpty()
                ProviderResult.Success(items.mapNotNull { (it as? JsonObject)?.let(::mapArtist) })
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun getTrackDetails(trackId: String, requestId: String?): ProviderResult<ProviderTrack> {
        val uid = requireUserId() ?: return ProviderResult.Failure(
            ProviderError.Unauthorized(PROVIDER_ID, "Jellyfin authentication required"),
        )
        return apiGet("$serverUrl/Items?UserId=$uid&Ids=${trackId.encodeURLParameter()}&Fields=MediaSources,Path", requestId).fold(
            onSuccess = { body ->
                val item = AdapterJson.parseObject(body)?.arr("Items")?.firstOrNull() as? JsonObject
                    ?: return ProviderResult.Failure(ProviderError.NotFound(PROVIDER_ID, "Track not found: $trackId"))
                mapTrack(item)?.let { ProviderResult.Success(it) }
                    ?: ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid track item"))
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun getAlbumDetails(albumId: String, requestId: String?): ProviderResult<ProviderAlbum> {
        val uid = requireUserId() ?: return ProviderResult.Failure(
            ProviderError.Unauthorized(PROVIDER_ID, "Jellyfin authentication required"),
        )
        val albumRes = apiGet("$serverUrl/Items?UserId=$uid&Ids=${albumId.encodeURLParameter()}", requestId)
        val albumObj = albumRes.getOrNull()?.let { AdapterJson.parseObject(it)?.arr("Items")?.firstOrNull() as? JsonObject }
            ?: return ProviderResult.Failure(albumRes.errorOrNull() ?: ProviderError.NotFound(PROVIDER_ID, "Album not found"))
        val tracksRes = apiGet(
            "$serverUrl/Items?UserId=$uid&Recursive=true&ParentId=${albumId.encodeURLParameter()}&IncludeItemTypes=Audio&SortBy=ParentIndexNumber,IndexNumber,SortName&Fields=MediaSources,Path&Limit=500",
            requestId,
        )
        val tracks = tracksRes.getOrNull()?.let {
            AdapterJson.parseObject(it)?.arr("Items").orEmpty().mapNotNull { el -> (el as? JsonObject)?.let(::mapTrack) }
        }.orEmpty()
        return ProviderResult.Success(mapAlbum(albumObj)!!.copy(tracks = tracks, totalTracks = tracks.size))
    }

    override suspend fun getPlaylistDetails(playlistId: String, requestId: String?): ProviderResult<ProviderPlaylist> {
        val uid = requireUserId() ?: return ProviderResult.Failure(
            ProviderError.Unauthorized(PROVIDER_ID, "Jellyfin authentication required"),
        )
        val plObj = apiGet("$serverUrl/Items?UserId=$uid&Ids=${playlistId.encodeURLParameter()}", requestId)
            .getOrNull()?.let { AdapterJson.parseObject(it)?.arr("Items")?.firstOrNull() as? JsonObject }
        val itemsRes = apiGet("$serverUrl/Playlists/${playlistId.encodeURLParameter()}/Items?UserId=$uid&Fields=MediaSources,Path", requestId)
        return itemsRes.fold(
            onSuccess = { body ->
                val tracks = AdapterJson.parseObject(body)?.arr("Items").orEmpty()
                    .mapNotNull { (it as? JsonObject)?.let(::mapTrack) }
                ProviderResult.Success(
                    ProviderPlaylist(
                        providerId = PROVIDER_ID,
                        providerPlaylistId = playlistId,
                        title = plObj?.str("Name") ?: "Playlist",
                        owner = "Jellyfin",
                        artworkUrl = plObj?.let(::coverUrl),
                        totalTracks = tracks.size,
                        tracks = tracks,
                    ),
                )
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun getArtistDetails(artistId: String, requestId: String?): ProviderResult<ProviderArtist> {
        val uid = requireUserId() ?: return ProviderResult.Failure(
            ProviderError.Unauthorized(PROVIDER_ID, "Jellyfin authentication required"),
        )
        val artistRes = apiGet("$serverUrl/Items?UserId=$uid&Ids=${artistId.encodeURLParameter()}", requestId)
        val artistObj = artistRes.getOrNull()?.let { AdapterJson.parseObject(it)?.arr("Items")?.firstOrNull() as? JsonObject }
            ?: return ProviderResult.Failure(artistRes.errorOrNull() ?: ProviderError.NotFound(PROVIDER_ID, "Artist not found"))
        val albums = apiGet(
            "$serverUrl/Items?UserId=$uid&Recursive=true&ArtistIds=${artistId.encodeURLParameter()}&IncludeItemTypes=MusicAlbum&SortBy=ProductionYear,SortName&SortOrder=Descending&Limit=200",
            requestId,
        ).getOrNull()?.let {
            AdapterJson.parseObject(it)?.arr("Items").orEmpty().mapNotNull { el -> (el as? JsonObject)?.let(::mapAlbum) }
        }.orEmpty()
        return ProviderResult.Success(mapArtist(artistObj)!!.copy(albums = albums))
    }

    override suspend fun getStream(
        trackId: String,
        requestedQuality: AudioQualityTier,
        requestId: String?,
    ): ProviderResult<PlaybackSource> {
        val token = accessToken
        if (!isAuthenticated() || token.isNullOrBlank()) {
            return ProviderResult.Failure(ProviderError.Unauthorized(PROVIDER_ID, "Jellyfin authentication required"))
        }
        val uid = userId!!
        val itemObj = apiGet("$serverUrl/Items?UserId=$uid&Ids=${trackId.encodeURLParameter()}&Fields=MediaSources,Path", requestId)
            .getOrNull()?.let { AdapterJson.parseObject(it)?.arr("Items")?.firstOrNull() as? JsonObject }
            ?: return ProviderResult.Failure(ProviderError.NotFound(PROVIDER_ID, "Jellyfin track not found: $trackId"))

        val durationSec = itemObj.long("RunTimeTicks")?.let { (it / 10_000_000L).toInt() }
        val mediaSource = itemObj.arr("MediaSources")?.firstOrNull() as? JsonObject
        val originalPath = mediaSource?.str("Path") ?: itemObj.str("Path").orEmpty()
        val originalExt = AudioFormatInspector.containerFromExtension(originalPath)
            ?: mediaSource?.str("Container")?.substringBefore(',')?.lowercase()
        val originalCodec = AudioFormatInspector.codecFromExtension(originalPath)
            ?: AudioFormatInspector.normalizeCodec(mediaSource?.str("Container"))

        val useTranscode = requestedQuality == AudioQualityTier.STANDARD
        val url = if (!useTranscode) {
            "$serverUrl/Audio/${trackId.encodeURLParameter()}/stream?static=true"
        } else {
            "$serverUrl/Audio/${trackId.encodeURLParameter()}/stream?static=false&container=mp3&audioCodec=mp3&audioBitRate=192000&maxAudioChannels=2"
        }
        val codec = if (useTranscode) "mp3" else originalCodec
        val container = if (useTranscode) "mp3" else originalExt
        val bitrateKbps = if (useTranscode) 192 else mediaSource?.int("Bitrate")?.div(1000)

        return ProviderResult.Success(
            PlaybackSource(
                providerId = PROVIDER_ID,
                providerTrackId = trackId,
                streamUrl = url,
                codec = codec,
                container = container,
                mimeType = AudioFormatInspector.mimeTypeFor(codec, container),
                bitrateKbps = bitrateKbps,
                qualityTier = AudioFormatInspector.classifyTier(codec, bitrateKbps),
                durationSec = durationSec,
                requiredHeaders = authHeaders(token),
            ),
        )
    }

    override fun getPlaybackCapabilities(): PlaybackCapabilities = PlaybackCapabilities(
        canStream = true,
        canDownload = true,
        supportedCodecs = setOf("flac", "alac", "wav", "aiff", "mp3", "aac", "ogg", "opus"),
        supportedContainers = setOf("flac", "m4a", "wav", "aiff", "mp3", "ogg", "opus"),
        supportsSeek = true,
        requiresActiveAuth = true,
        notes = "Requires user-configured Jellyfin server URL and API key or login.",
    )

    override fun getAvailableQualities(): List<QualityOption> = listOf(
        QualityOption("ORIGINAL", "Original", "Unchanged file from the server", AudioQualityTier.LOSSLESS),
        QualityOption("MP3_320", "MP3 320 kbps", "Transcoded by the server", AudioQualityTier.HIGH, "mp3", 320),
        QualityOption("MP3_192", "MP3 192 kbps", "Transcoded by the server", AudioQualityTier.STANDARD, "mp3", 192),
        QualityOption("OPUS_128", "Opus 128 kbps", "Transcoded by the server", AudioQualityTier.STANDARD, "opus", 128),
    )

    override fun cancelRequest(requestId: String): Boolean = http.cancelRequest(requestId)

    private suspend fun apiGet(url: String, requestId: String?): ProviderResult<String> {
        val token = accessToken ?: return ProviderResult.Failure(
            ProviderError.Unauthorized(PROVIDER_ID, "Not authenticated with Jellyfin"),
        )
        return http.getText(PROVIDER_ID, url, headers = authHeaders(token), requestId = requestId)
    }

    private fun requireUserId(): String? = if (isAuthenticated()) userId else null

    private fun authHeaders(token: String?): Map<String, String> {
        val authValue = buildString {
            append("""MediaBrowser Client="AuraBeat", Device="AuraBeat", DeviceId="$deviceId", Version="1.0.0"""")
            if (!token.isNullOrBlank()) append(""", Token="$token"""")
        }
        return buildMap {
            put("Authorization", authValue)
            put("Accept", "application/json")
            if (!token.isNullOrBlank()) put("X-Emby-Token", token)
        }
    }

    private fun coverUrl(item: JsonObject): String? {
        val primaryTag = item.obj("ImageTags")?.str("Primary")
        val id = if (primaryTag != null) item.str("Id") else item.str("AlbumId")
        val tag = primaryTag ?: item.str("AlbumPrimaryImageTag")
        if (id.isNullOrBlank() || tag.isNullOrBlank()) return null
        return "$serverUrl/Items/$id/Images/Primary?maxHeight=600&quality=90&tag=$tag"
    }

    private fun mapTrack(item: JsonObject): ProviderTrack? {
        val id = item.str("Id") ?: return null
        val name = item.str("Name") ?: return null
        val artists = item.arr("Artists").orEmpty().mapNotNull {
            (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf(String::isNotBlank)
        }.ifEmpty { listOfNotNull(item.str("AlbumArtist")) }
        val durationMs = item.long("RunTimeTicks")?.div(10_000L)
        val ms = item.arr("MediaSources")?.firstOrNull() as? JsonObject
        val ext = AudioFormatInspector.containerFromExtension(ms?.str("Path") ?: item.str("Path").orEmpty())
            ?: ms?.str("Container")?.substringBefore(',')?.lowercase()
        val codec = AudioFormatInspector.normalizeCodec(ext)
        val kbps = ms?.int("Bitrate")?.div(1000)
        return ProviderTrack(
            internalId = "$PROVIDER_ID:$id",
            providerId = PROVIDER_ID,
            providerTrackId = id,
            title = name,
            artists = artists.ifEmpty { listOf("Unknown Artist") },
            album = item.str("Album"),
            albumId = item.str("AlbumId"),
            albumArtist = item.str("AlbumArtist"),
            durationMs = durationMs,
            artworkUrl = coverUrl(item),
            releaseDate = item.str("PremiereDate")?.take(10) ?: item.int("ProductionYear")?.toString(),
            trackNumber = item.int("IndexNumber"),
            discNumber = item.int("ParentIndexNumber"),
            mimeType = AudioFormatInspector.mimeTypeFor(codec, ext),
            qualityTier = AudioFormatInspector.classifyTier(codec, kbps),
            availableSources = listOf(ProviderSourceRef(PROVIDER_ID, id)),
        )
    }

    private fun mapAlbum(item: JsonObject): ProviderAlbum? {
        val id = item.str("Id") ?: return null
        return ProviderAlbum(
            providerId = PROVIDER_ID,
            providerAlbumId = id,
            title = item.str("Name").orEmpty(),
            artists = listOfNotNull(item.str("AlbumArtist")),
            artworkUrl = coverUrl(item),
            releaseDate = item.str("PremiereDate")?.take(10) ?: item.int("ProductionYear")?.toString(),
            totalTracks = item.int("ChildCount"),
        )
    }

    private fun mapArtist(item: JsonObject): ProviderArtist? {
        val id = item.str("Id") ?: return null
        return ProviderArtist(
            providerId = PROVIDER_ID,
            providerArtistId = id,
            name = item.str("Name").orEmpty(),
            imageUrl = coverUrl(item),
        )
    }

    companion object {
        const val PROVIDER_ID = "jellyfin"

        internal fun normalizeBaseUrl(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            val withScheme = if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) trimmed else "https://$trimmed"
            return withScheme.trimEnd('/')
        }
    }
}
