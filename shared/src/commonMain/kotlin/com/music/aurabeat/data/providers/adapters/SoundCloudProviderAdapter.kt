package com.music.aurabeat.data.providers.adapters

import com.music.aurabeat.data.providers.adapters.AdapterJson.arr
import com.music.aurabeat.data.providers.adapters.AdapterJson.bool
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
import io.ktor.http.encodeURLParameter
import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock

/**
 * SoundCloud provider adapter ported from Mornye `soundcloud.sflx` v1.0.16.
 *
 * Uses SoundCloud's public `api-v2.soundcloud.com` endpoints with dynamic
 * `client_id` extraction (or caller-supplied key) and direct unencrypted
 * progressive/HLS streams. Strictly filters out `SNIP`/`BLOCK`/preview tracks.
 */
class SoundCloudProviderAdapter(
    private val http: ProviderHttpClient = ProviderHttpClient(),
    private val authStore: ProviderAuthStore = ProviderAuthStore(),
) : MusicProvider {

    override val descriptor = ProviderDescriptor(
        id = PROVIDER_ID,
        displayName = "SoundCloud",
        version = "1.0.16",
        origin = "soundcloud.sflx",
        capabilities = setOf(
            ProviderCapability.METADATA_SEARCH,
            ProviderCapability.TRACK_DETAILS,
            ProviderCapability.ALBUM_DETAILS,
            ProviderCapability.PLAYLIST_DETAILS,
            ProviderCapability.ARTIST_DETAILS,
            ProviderCapability.STREAM_AUDIO,
        ),
        supportedFormats = setOf("aac", "m4a", "opus", "mp3"),
        supportedPlatforms = setOf("android", "ios", "desktop"),
        requiresAuth = false,
        licensingNotes = "Uses public SoundCloud web client_id and direct unencrypted streams.",
        limitations = "Go+/SNIP/BLOCK tracks are skipped; lossy up to ~160 kbps AAC/Opus/MP3.",
    )

    private var config = ProviderConfig(providerId = PROVIDER_ID)
    private var clientId: String? = null
    private var clientIdExpiryMs: Long = 0L

    override suspend fun initialize(config: ProviderConfig): ProviderResult<Unit> {
        this.config = config
        val explicit = (config.credentials as? ProviderCredentials.ApiKey)?.key
            ?: config.settings["clientId"]
            ?: authStore.readSecret(PROVIDER_ID, "client_id")
        if (!explicit.isNullOrBlank()) {
            clientId = explicit.trim()
            clientIdExpiryMs = Clock.System.now().toEpochMilliseconds() + CLIENT_ID_TTL_MS
        }
        return ProviderResult.Success(Unit)
    }

    override suspend fun dispose() {
        http.cancelAllRequests()
    }

    override suspend fun authenticate(credentials: ProviderCredentials): ProviderResult<ProviderAuthState> {
        return when (credentials) {
            is ProviderCredentials.ApiKey -> {
                clientId = credentials.key.trim()
                clientIdExpiryMs = Clock.System.now().toEpochMilliseconds() + CLIENT_ID_TTL_MS
                authStore.saveSecret(PROVIDER_ID, "client_id", clientId)
                val state = ProviderAuthState(isAuthenticated = !clientId.isNullOrBlank(), method = "client_id")
                authStore.setState(PROVIDER_ID, state)
                ProviderResult.Success(state)
            }
            else -> ProviderResult.Failure(ProviderError.NotSupported(PROVIDER_ID, "Only client_id API key override is supported"))
        }
    }

    override suspend fun refreshAuthentication(): ProviderResult<ProviderAuthState> {
        clientId = null
        clientIdExpiryMs = 0L
        return ensureClientId(null).map {
            ProviderAuthState(isAuthenticated = true, method = "client_id", expiresAtEpochMs = clientIdExpiryMs)
        }
    }

    override fun isAuthenticated(): Boolean = true

    override suspend fun testConnection(): ProviderConnectionResult {
        val started = Clock.System.now().toEpochMilliseconds()
        val cidResult = ensureClientId(null)
        if (cidResult is ProviderResult.Failure) {
            return ProviderConnectionResult(
                ok = false,
                status = ProviderTestStatus.FAIL,
                latencyMs = Clock.System.now().toEpochMilliseconds() - started,
                message = cidResult.error.message,
                error = cidResult.error,
            )
        }
        val tracksResult = searchTracks("daft punk", limit = 3)
        val playable = tracksResult.getOrNull().orEmpty().firstOrNull { it.isPlayable }
            ?: return ProviderConnectionResult(
                ok = false,
                status = ProviderTestStatus.FAIL,
                latencyMs = Clock.System.now().toEpochMilliseconds() - started,
                message = tracksResult.errorOrNull()?.message ?: "SoundCloud returned no playable tracks",
                error = tracksResult.errorOrNull(),
            )
        val streamResult = getStream(playable.providerTrackId)
        val elapsed = Clock.System.now().toEpochMilliseconds() - started
        return streamResult.fold(
            onSuccess = { src ->
                val fmt = listOfNotNull(src.codec?.uppercase(), src.bitrateKbps?.let { "${it}k" }, src.transport?.uppercase())
                    .joinToString(" ")
                    .ifBlank { "audio" }
                ProviderConnectionResult(
                    ok = true,
                    status = ProviderTestStatus.PASS,
                    latencyMs = elapsed,
                    message = "Playback ready · $fmt (${elapsed}ms)",
                )
            },
            onFailure = { err ->
                ProviderConnectionResult(
                    ok = false,
                    status = ProviderTestStatus.FAIL,
                    latencyMs = elapsed,
                    message = "Stream check failed: ${err.message}",
                    error = err,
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
        val capped = limit.coerceIn(1, 50)
        return scGet("search/tracks?q=${q.encodeURLParameter()}&limit=$capped&access=playable", requestId).fold(
            onSuccess = { body ->
                val root = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid SoundCloud search JSON"))
                val tracks = root.arr("collection").orEmpty().mapNotNull { elem ->
                    val o = elem as? JsonObject ?: return@mapNotNull null
                    if (!isFullPlayableTrack(o)) return@mapNotNull null
                    mapTrack(o)
                }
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
        val q = query.trim()
        if (q.isEmpty()) return ProviderResult.Success(emptyList())
        return scGet("search/albums?q=${q.encodeURLParameter()}&limit=${limit.coerceIn(1, 30)}", requestId).fold(
            onSuccess = { body ->
                val root = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid album JSON"))
                val albums = root.arr("collection").orEmpty().mapNotNull { elem ->
                    val o = elem as? JsonObject ?: return@mapNotNull null
                    val id = o.str("id") ?: return@mapNotNull null
                    ProviderAlbum(
                        providerId = PROVIDER_ID,
                        providerAlbumId = id,
                        title = o.str("title").orEmpty(),
                        artists = listOfNotNull(o.obj("user")?.str("username")),
                        artworkUrl = upgradeArtwork(o.str("artwork_url")),
                        releaseDate = o.str("release_date")?.take(10),
                        totalTracks = o.int("track_count"),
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
        val q = query.trim()
        if (q.isEmpty()) return ProviderResult.Success(emptyList())
        return scGet("search/users?q=${q.encodeURLParameter()}&limit=${limit.coerceIn(1, 30)}", requestId).fold(
            onSuccess = { body ->
                val root = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid artist JSON"))
                val artists = root.arr("collection").orEmpty().mapNotNull { elem ->
                    val o = elem as? JsonObject ?: return@mapNotNull null
                    val id = o.str("id") ?: return@mapNotNull null
                    ProviderArtist(
                        providerId = PROVIDER_ID,
                        providerArtistId = id,
                        name = o.str("username") ?: return@mapNotNull null,
                        imageUrl = upgradeArtwork(o.str("avatar_url")),
                        description = o.str("description"),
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
    ): ProviderResult<ProviderTrack> =
        scGet("tracks/${trackId.encodeURLParameter()}", requestId).fold(
            onSuccess = { body ->
                val obj = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid track JSON"))
                mapTrack(obj)?.let { ProviderResult.Success(it) }
                    ?: ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Missing track fields"))
            },
            onFailure = { ProviderResult.Failure(it) },
        )

    override suspend fun getAlbumDetails(
        albumId: String,
        requestId: String?,
    ): ProviderResult<ProviderAlbum> =
        scGet("playlists/${albumId.encodeURLParameter()}", requestId).fold(
            onSuccess = { body ->
                val obj = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid album JSON"))
                val tracks = obj.arr("tracks").orEmpty().mapNotNull { (it as? JsonObject)?.let(::mapTrack) }
                ProviderResult.Success(
                    ProviderAlbum(
                        providerId = PROVIDER_ID,
                        providerAlbumId = obj.str("id") ?: albumId,
                        title = obj.str("title").orEmpty(),
                        artists = listOfNotNull(obj.obj("user")?.str("username")),
                        artworkUrl = upgradeArtwork(obj.str("artwork_url")),
                        releaseDate = obj.str("release_date")?.take(10),
                        totalTracks = obj.int("track_count") ?: tracks.size,
                        tracks = tracks,
                    ),
                )
            },
            onFailure = { ProviderResult.Failure(it) },
        )

    override suspend fun getPlaylistDetails(
        playlistId: String,
        requestId: String?,
    ): ProviderResult<ProviderPlaylist> =
        scGet("playlists/${playlistId.encodeURLParameter()}", requestId).fold(
            onSuccess = { body ->
                val obj = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid playlist JSON"))
                val tracks = obj.arr("tracks").orEmpty().mapNotNull { (it as? JsonObject)?.let(::mapTrack) }
                ProviderResult.Success(
                    ProviderPlaylist(
                        providerId = PROVIDER_ID,
                        providerPlaylistId = obj.str("id") ?: playlistId,
                        title = obj.str("title").orEmpty(),
                        owner = obj.obj("user")?.str("username"),
                        description = obj.str("description"),
                        artworkUrl = upgradeArtwork(obj.str("artwork_url")),
                        totalTracks = obj.int("track_count") ?: tracks.size,
                        tracks = tracks,
                    ),
                )
            },
            onFailure = { ProviderResult.Failure(it) },
        )

    override suspend fun getArtistDetails(
        artistId: String,
        requestId: String?,
    ): ProviderResult<ProviderArtist> =
        scGet("users/${artistId.encodeURLParameter()}", requestId).fold(
            onSuccess = { body ->
                val obj = AdapterJson.parseObject(body)
                    ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid artist JSON"))
                ProviderResult.Success(
                    ProviderArtist(
                        providerId = PROVIDER_ID,
                        providerArtistId = obj.str("id") ?: artistId,
                        name = obj.str("username").orEmpty(),
                        imageUrl = upgradeArtwork(obj.str("avatar_url")),
                        description = obj.str("description"),
                    ),
                )
            },
            onFailure = { ProviderResult.Failure(it) },
        )

    override suspend fun getStream(
        trackId: String,
        requestedQuality: AudioQualityTier,
        requestId: String?,
    ): ProviderResult<PlaybackSource> {
        val trackObj = when (val res = scGet("tracks/${trackId.encodeURLParameter()}", requestId)) {
            is ProviderResult.Success -> AdapterJson.parseObject(res.value)
                ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid track JSON"))
            is ProviderResult.Failure -> return res
        }

        if (!isFullPlayableTrack(trackObj)) {
            return ProviderResult.Failure(
                ProviderError.Forbidden(PROVIDER_ID, "SoundCloud track $trackId is restricted or preview-only"),
            )
        }

        val transcodings = trackObj.obj("media")?.arr("transcodings").orEmpty().mapNotNull { it as? JsonObject }
        val ranked = rankTranscodings(transcodings)
        if (ranked.isEmpty()) {
            return ProviderResult.Failure(
                ProviderError.NotFound(PROVIDER_ID, "No supported full SoundCloud stream transcodings for $trackId"),
            )
        }

        val cid = when (val r = ensureClientId(requestId)) {
            is ProviderResult.Success -> r.value
            is ProviderResult.Failure -> return r
        }
        val trackAuth = trackObj.str("track_authorization")
        val durationSec = trackObj.long("duration")?.let { (it / 1000L).toInt() }

        var lastError: ProviderError? = null
        for (candidate in ranked.take(4)) {
            val baseEndpoint = candidate.str("url") ?: continue
            val sep = if ('?' in baseEndpoint) '&' else '?'
            val fullUrl = buildString {
                append(baseEndpoint)
                append(sep).append("client_id=").append(cid.encodeURLParameter())
                if (!trackAuth.isNullOrBlank()) {
                    append("&track_authorization=").append(trackAuth.encodeURLParameter())
                }
            }
            val resp = http.getText(PROVIDER_ID, fullUrl, headers = defaultHeaders(), requestId = requestId)
            when (resp) {
                is ProviderResult.Success -> {
                    val streamUrl = AdapterJson.parseObject(resp.value)?.str("url") ?: continue
                    val fmt = transcodingCodec(candidate)
                    val protocol = candidate.obj("format")?.str("protocol")?.lowercase()
                    val preset = candidate.str("preset").orEmpty().lowercase()
                    val kbps = Regex("""_(\d+)k""").find(preset)?.groupValues?.get(1)?.toIntOrNull()
                    return ProviderResult.Success(
                        PlaybackSource(
                            providerId = PROVIDER_ID,
                            providerTrackId = trackId,
                            streamUrl = streamUrl,
                            codec = fmt,
                            container = if (protocol == "hls") "m3u8" else fmt,
                            transport = if (protocol == "hls") "hls" else null,
                            mimeType = when {
                                protocol == "hls" -> "application/vnd.apple.mpegurl"
                                fmt == "m4a" || fmt == "aac" -> "audio/mp4"
                                fmt == "opus" -> "audio/opus"
                                else -> "audio/mpeg"
                            },
                            bitrateKbps = kbps,
                            qualityTier = if ((kbps ?: 0) >= 160) AudioQualityTier.STANDARD else AudioQualityTier.STANDARD,
                            durationSec = durationSec,
                            requiredHeaders = mapOf(
                                "User-Agent" to USER_AGENT,
                                "Accept" to "*/*",
                            ),
                        ),
                    )
                }
                is ProviderResult.Failure -> {
                    lastError = resp.error
                }
            }
        }
        return ProviderResult.Failure(
            lastError ?: ProviderError.NotFound(PROVIDER_ID, "Could not resolve any SoundCloud stream URL"),
        )
    }

    override fun getPlaybackCapabilities(): PlaybackCapabilities = PlaybackCapabilities(
        canStream = true,
        canDownload = false,
        supportedCodecs = setOf("aac", "opus", "mp3"),
        supportedContainers = setOf("m4a", "mp3", "m3u8"),
        supportsHls = true,
        supportsSeek = true,
        notes = "Direct unencrypted SoundCloud progressive/HLS streams. Go+/SNIP tracks excluded.",
    )

    override fun getAvailableQualities(): List<QualityOption> = listOf(
        QualityOption("aac_160", "AAC up to 160 kbps", "Direct SoundCloud AAC/M4A stream", AudioQualityTier.STANDARD, "aac", 160),
    )

    override fun cancelRequest(requestId: String): Boolean = http.cancelRequest(requestId)

    private suspend fun scGet(path: String, requestId: String?): ProviderResult<String> {
        for (attempt in 0 until 2) {
            val cid = when (val r = ensureClientId(requestId)) {
                is ProviderResult.Success -> r.value
                is ProviderResult.Failure -> return r
            }
            val sep = if ('?' in path) '&' else '?'
            val url = "$API_BASE/$path${sep}client_id=${cid.encodeURLParameter()}"
            val resp = http.getText(PROVIDER_ID, url, headers = defaultHeaders(), requestId = requestId)
            when (resp) {
                is ProviderResult.Success -> return resp
                is ProviderResult.Failure -> {
                    val err = resp.error
                    if (attempt == 0 && (err is ProviderError.Unauthorized || err is ProviderError.Forbidden)) {
                        clientId = null
                        clientIdExpiryMs = 0L
                        continue
                    }
                    return resp
                }
            }
        }
        return ProviderResult.Failure(ProviderError.Unauthorized(PROVIDER_ID, "SoundCloud client_id rejected"))
    }

    private suspend fun ensureClientId(requestId: String?): ProviderResult<String> {
        val now = Clock.System.now().toEpochMilliseconds()
        val cached = clientId
        if (!cached.isNullOrBlank() && now < clientIdExpiryMs) {
            return ProviderResult.Success(cached)
        }

        val page = http.getText(PROVIDER_ID, WEB_BASE, headers = mapOf("User-Agent" to USER_AGENT), requestId = requestId)
        val html = when (page) {
            is ProviderResult.Success -> page.value
            is ProviderResult.Failure -> return page
        }

        // Strategy 1: direct client_id in HTML
        extractClientId(html)?.let { found ->
            clientId = found
            clientIdExpiryMs = now + CLIENT_ID_TTL_MS
            authStore.saveSecret(PROVIDER_ID, "client_id", found)
            return ProviderResult.Success(found)
        }

        // Strategy 2: scan JS bundle script URLs (reverse order prefers app bundles)
        val scripts = Regex("""<script[^>]+src="(https://a-v2\.sndcdn\.com/assets/[^"]+\.js)"""").findAll(html)
            .map { it.groupValues[1] }
            .toList()
            .reversed()
            .take(8)
        for (bundleUrl in scripts) {
            val bundle = http.getText(PROVIDER_ID, bundleUrl, headers = mapOf("User-Agent" to USER_AGENT), requestId = requestId)
                .getOrNull() ?: continue
            extractClientId(bundle)?.let { found ->
                clientId = found
                clientIdExpiryMs = now + CLIENT_ID_TTL_MS
                authStore.saveSecret(PROVIDER_ID, "client_id", found)
                return ProviderResult.Success(found)
            }
        }

        return ProviderResult.Failure(
            ProviderError.Unauthorized(PROVIDER_ID, "Could not locate SoundCloud public client_id"),
        )
    }

    private fun mapTrack(obj: JsonObject): ProviderTrack? {
        val id = obj.str("id") ?: return null
        val title = obj.str("title") ?: return null
        val user = obj.obj("user")?.str("username")
        val playable = isFullPlayableTrack(obj)
        return ProviderTrack(
            internalId = "$PROVIDER_ID:$id",
            providerId = PROVIDER_ID,
            providerTrackId = id,
            title = title,
            artists = listOfNotNull(user).ifEmpty { listOf("Unknown Artist") },
            durationMs = obj.long("duration"),
            artworkUrl = upgradeArtwork(obj.str("artwork_url") ?: obj.obj("user")?.str("avatar_url")),
            genre = obj.str("genre"),
            releaseDate = obj.str("release_date")?.take(10),
            qualityTier = AudioQualityTier.STANDARD,
            isPlayable = playable,
            isPreviewOnly = !playable && obj.str("policy").equals("SNIP", ignoreCase = true),
            availableSources = listOf(
                ProviderSourceRef(
                    providerId = PROVIDER_ID,
                    providerTrackId = id,
                    externalUrl = obj.str("permalink_url"),
                    qualityTier = AudioQualityTier.STANDARD,
                    isPreviewOnly = !playable,
                ),
            ),
        )
    }

    private fun upgradeArtwork(url: String?): String? =
        url?.takeIf { it.isNotBlank() }?.replace("-large.", "-t500x500.")

    private fun defaultHeaders(): Map<String, String> = mapOf(
        "Accept" to "application/json",
        "User-Agent" to USER_AGENT,
    )

    companion object {
        const val PROVIDER_ID = "soundcloud"
        private const val API_BASE = "https://api-v2.soundcloud.com"
        private const val WEB_BASE = "https://soundcloud.com/"
        private const val CLIENT_ID_TTL_MS = 24 * 60 * 60 * 1000L
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

        internal fun isFullPlayableTrack(track: JsonObject): Boolean {
            if (track.bool("streamable") == false) return false
            val access = track.str("access")
            if (access != null && access != "playable") return false
            val policy = track.str("policy")
            if (policy != null && Regex("""^(SNIP|BLOCK)$""", RegexOption.IGNORE_CASE).matches(policy)) return false
            return true
        }

        internal fun transcodingCodec(t: JsonObject): String {
            val mime = t.obj("format")?.str("mime_type").orEmpty().lowercase()
            val preset = t.str("preset").orEmpty().lowercase()
            return when {
                "aac" in mime || "mp4" in mime || preset.startsWith("aac_") -> "aac"
                "opus" in mime || preset.startsWith("opus_") -> "opus"
                "mpeg" in mime || "mp3" in mime -> "mp3"
                else -> ""
            }
        }

        internal fun rankTranscodings(transcodings: List<JsonObject>): List<JsonObject> =
            transcodings.mapNotNull { t ->
                val url = t.str("url") ?: return@mapNotNull null
                if (url.isBlank()) return@mapNotNull null
                if (t.bool("snipped") == true) return@mapNotNull null
                val preset = t.str("preset").orEmpty().lowercase()
                if ("preview" in preset) return@mapNotNull null
                val protocol = t.obj("format")?.str("protocol")?.lowercase() ?: return@mapNotNull null
                if (protocol != "progressive" && protocol != "hls") return@mapNotNull null
                val codec = transcodingCodec(t)
                if (codec.isEmpty()) return@mapNotNull null
                var score = when (codec) {
                    "aac" -> 60
                    "opus" -> 40
                    else -> 20
                }
                if (protocol == "progressive") score += 10
                val bitrate = Regex("""_(\d+)k""").find(preset)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                score += bitrate.coerceAtMost(320) / 10
                if (t.str("quality") == "hq") score += 5
                t to score
            }.sortedByDescending { it.second }.map { it.first }

        internal fun extractClientId(text: String): String? {
            Regex("""["']?client_id["']?\s*[:=]\s*["']([a-zA-Z0-9]{32})["']""")
                .find(text)?.groupValues?.get(1)?.let { return it }
            Regex("""\("client_id=([a-zA-Z0-9]{32})"\)""")
                .find(text)?.groupValues?.get(1)?.let { return it }
            return null
        }
    }
}
