package com.music.aurabeat.data.sources

import com.music.aurabeat.data.TrackLog
import com.music.aurabeat.data.model.Song
import com.music.aurabeat.platform.HttpRequest
import com.music.aurabeat.platform.NetHttp
import com.music.aurabeat.platform.ioDispatcher
import io.ktor.http.encodeURLParameter
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

private const val TAG = "aurabeat"
private const val ITUNES_SEARCH_URL = "https://itunes.apple.com/search"
private const val ITUNES_LOOKUP_URL = "https://itunes.apple.com/lookup"
private const val MAX_CACHED_TRACKS = 250
private const val REQUEST_TIMEOUT_MS = 10_000L

/**
 * Native Apple Music / AMDL [MusicSource] — no WebView.
 *
 * Talks directly over HTTP using [NetHttp] and hands playable URLs straight to
 * Media3 / ExoPlayer for full background playback, queue, lockscreen controls,
 * EQ, reverb, and lyrics inside aurabeat.
 *
 * Resolution order:
 *  - If [SourceConfig.baseUrl] is configured (e.g. an `am-hook` or compatible
 *    AMDL HTTP server), searches and streams through it first.
 *  - Falls back to the public Apple Music / iTunes Search & Lookup API so
 *    catalog search and AAC playback work out of the box without any WebView.
 */
class AmdlSource(
    override val config: SourceConfig,
) : MusicSource, SourceRegistry.ConfigBacked {

    override val configId: String get() = config.id
    override val kind: SourceKind get() = SourceKind.AMDL
    override val displayName: String get() = config.label.ifBlank { SourceKind.AMDL.label }

    private val json = Json { ignoreUnknownKeys = true }
    private val cacheLock = SynchronizedObject()
    private val cachedTracks = LinkedHashMap<String, CachedTrack>()

    private data class CachedTrack(
        val id: String,
        val previewUrl: String?,
        val durationSec: Int?,
        val streamUrl: String? = null,
    )

    private fun remember(track: CachedTrack) {
        synchronized(cacheLock) {
            cachedTracks.remove(track.id)
            cachedTracks[track.id] = track
            if (cachedTracks.size > MAX_CACHED_TRACKS) {
                cachedTracks.remove(cachedTracks.keys.first())
            }
        }
    }

    private fun recall(id: String): CachedTrack? = synchronized(cacheLock) {
        cachedTracks.remove(id)?.also { cachedTracks[id] = it }
    }

    private fun baseUrl(): String = config.baseUrl.trim().trimEnd('/')

    private fun authHeaders(): Map<String, String> = buildMap {
        put("Accept", "application/json")
        if (config.userAgent.isNotBlank()) put("User-Agent", config.userAgent.trim())
        if (config.apiKey.isNotBlank()) {
            put("X-API-Key", config.apiKey.trim())
            put("Authorization", "Bearer ${config.apiKey.trim()}")
        }
    }

    override suspend fun health(): SourceHealth = withContext(ioDispatcher) {
        val base = baseUrl()
        if (base.isNotEmpty()) {
            // 1. Check addon / am-hook style manifest or storefronts endpoint.
            val probes = listOf(
                "$base/manifest.json",
                "$base/amp/v1/storefronts",
                base,
            )
            for (probe in probes) {
                val resp = runCatching {
                    NetHttp.execute(
                        HttpRequest(
                            url = probe,
                            headers = authHeaders(),
                            callTimeoutMs = REQUEST_TIMEOUT_MS,
                            connectTimeoutMs = REQUEST_TIMEOUT_MS,
                        ),
                    )
                }.getOrNull()
                if (resp != null && resp.isSuccessful) {
                    return@withContext SourceHealth.Ok("Native server connected")
                }
            }
            // Note: demo.amdl.dev/wrapper returns 404 on plain GET because it is a
            // private Wisp/binary key relay — fall through to verify catalog access.
            TrackLog.d(TAG, "AMDL custom base $base did not answer plain GET; checking Apple catalog")
        }

        val catalogOk = runCatching {
            val resp = NetHttp.execute(
                HttpRequest(
                    url = "$ITUNES_SEARCH_URL?term=test&media=music&entity=song&limit=1",
                    callTimeoutMs = REQUEST_TIMEOUT_MS,
                    connectTimeoutMs = REQUEST_TIMEOUT_MS,
                ),
            )
            resp.isSuccessful
        }.getOrDefault(false)

        if (catalogOk) {
            val detail = if (base.isNotEmpty()) {
                "Apple catalog ready (custom URL needs HTTP /stream)"
            } else {
                "Apple Music catalog"
            }
            SourceHealth.Ok(detail)
        } else {
            SourceHealth.Unreachable("Cannot reach Apple Music catalog")
        }
    }

    override suspend fun search(
        query: String,
        limit: Int,
        waitForAll: Boolean,
        request: StreamRequest?,
    ): List<Song> = withContext(ioDispatcher) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        val cappedLimit = limit.coerceIn(1, 50)
        val encoded = trimmed.encodeURLParameter()

        val base = baseUrl()
        if (base.isNotEmpty()) {
            // Try am-hook / amp-api style catalog search first.
            searchAmpCatalog(base, encoded, cappedLimit)?.takeIf { it.isNotEmpty() }?.let {
                TrackLog.d(TAG, "✓ AMDL amp-api search returned ${it.size} tracks for \"$trimmed\"")
                return@withContext it
            }
            // Try plain JSON /search endpoint.
            searchSimpleJson(base, encoded, cappedLimit)?.takeIf { it.isNotEmpty() }?.let {
                TrackLog.d(TAG, "✓ AMDL server search returned ${it.size} tracks for \"$trimmed\"")
                return@withContext it
            }
        }

        // Fallback: public iTunes / Apple Music catalog search.
        searchItunesCatalog(encoded, cappedLimit).also {
            TrackLog.d(TAG, "✓ AMDL Apple catalog returned ${it.size} tracks for \"$trimmed\"")
        }
    }

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? =
        withContext(ioDispatcher) {
            val cleanId = trackId.trim()
            if (cleanId.isEmpty()) return@withContext null

            val base = baseUrl()
            if (base.isNotEmpty()) {
                resolveServerStream(base, cleanId, request)?.let { return@withContext it }
            }

            // Cached direct stream URL (if the server returned one during search).
            val cached = recall(cleanId)
            if (!cached?.streamUrl.isNullOrBlank()) {
                return@withContext SourceStream(
                    url = cached!!.streamUrl!!,
                    format = StreamFormat(codec = "alac"),
                    headers = authHeaders(),
                    durationSec = cached.durationSec,
                    matchedId = cleanId,
                )
            }

            // Fallback: Apple Music / iTunes preview AAC stream (direct M4A, playable natively in ExoPlayer).
            val resolved = cached?.takeIf { !it.previewUrl.isNullOrBlank() } ?: lookupItunesTrack(cleanId)
            val previewUrl = resolved?.previewUrl?.takeIf { it.isNotBlank() } ?: return@withContext null

            SourceStream(
                url = previewUrl,
                format = StreamFormat(
                    codec = "aac",
                    kbps = 256,
                ),
                belowRequest = request is StreamRequest.Lossless,
                durationSec = resolved.durationSec,
                matchedId = cleanId,
            )
        }

    // ── Search helpers ──────────────────────────────────────────────────

    private fun searchAmpCatalog(base: String, encodedQuery: String, limit: Int): List<Song>? {
        val resp = runCatching {
            NetHttp.execute(
                HttpRequest(
                    url = "$base/amp/v1/catalog/us/search?term=$encodedQuery&types=songs&limit=$limit",
                    headers = authHeaders(),
                    callTimeoutMs = REQUEST_TIMEOUT_MS,
                    connectTimeoutMs = REQUEST_TIMEOUT_MS,
                ),
            )
        }.getOrNull() ?: return null
        if (!resp.isSuccessful) return null

        val root = runCatching { json.parseToJsonElement(resp.text()).jsonObject }.getOrNull() ?: return null
        val data = root["results"]?.jsonObject?.get("songs")?.jsonObject?.get("data")?.jsonArray ?: return null
        return data.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val attrs = obj["attributes"]?.jsonObject ?: return@mapNotNull null
            val title = attrs["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val artist = attrs["artistName"]?.jsonPrimitive?.contentOrNull ?: "Unknown Artist"
            val album = attrs["albumName"]?.jsonPrimitive?.contentOrNull
            val durationMs = attrs["durationInMillis"]?.jsonPrimitive?.longOrNull
            val durationSec = durationMs?.let { (it / 1000L).toInt() }
            val artworkUrl = attrs["artwork"]?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                ?.replace("{w}", "600")
                ?.replace("{h}", "600")
            val previewUrl = attrs["previews"]?.jsonArray?.firstOrNull()?.jsonObject
                ?.get("url")?.jsonPrimitive?.contentOrNull
            val explicit = attrs["contentRating"]?.jsonPrimitive?.contentOrNull
                ?.equals("explicit", ignoreCase = true) == true

            remember(CachedTrack(id = id, previewUrl = previewUrl, durationSec = durationSec))
            Song(
                videoId = SourceRegistry.trackKey(config.id, id),
                title = title,
                artist = artist,
                albumName = album,
                thumbnailUrl = artworkUrl.orEmpty(),
                durationText = durationSec?.let(::formatDuration),
                sourceQuality = "LOSSLESS",
                isExplicit = explicit,
            )
        }
    }

    private fun searchSimpleJson(base: String, encodedQuery: String, limit: Int): List<Song>? {
        val resp = runCatching {
            NetHttp.execute(
                HttpRequest(
                    url = "$base/search?q=$encodedQuery&limit=$limit",
                    headers = authHeaders(),
                    callTimeoutMs = REQUEST_TIMEOUT_MS,
                    connectTimeoutMs = REQUEST_TIMEOUT_MS,
                ),
            )
        }.getOrNull() ?: return null
        if (!resp.isSuccessful) return null

        val root = runCatching { json.parseToJsonElement(resp.text()) }.getOrNull() ?: return null
        val rows: JsonArray = when (root) {
            is JsonArray -> root
            is JsonObject -> root["tracks"]?.jsonArray
                ?: root["results"]?.jsonArray
                ?: root["data"]?.jsonArray
                ?: return null
            else -> return null
        }

        return rows.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val title = (obj["title"] ?: obj["name"])?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val artist = (obj["artist"] ?: obj["artistName"])?.jsonPrimitive?.contentOrNull ?: "Unknown Artist"
            val album = (obj["album"] ?: obj["albumName"])?.jsonPrimitive?.contentOrNull
            val durationSec = obj["duration"]?.jsonPrimitive?.intOrNull
                ?: obj["durationSec"]?.jsonPrimitive?.intOrNull
                ?: obj["durationMs"]?.jsonPrimitive?.longOrNull?.let { (it / 1000L).toInt() }
            val thumb = (obj["artwork"] ?: obj["thumbnail"] ?: obj["cover"])?.jsonPrimitive?.contentOrNull
            val streamUrl = (obj["streamUrl"] ?: obj["streamURL"] ?: obj["url"])?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            val previewUrl = obj["previewUrl"]?.jsonPrimitive?.contentOrNull

            remember(CachedTrack(id = id, previewUrl = previewUrl, durationSec = durationSec, streamUrl = streamUrl))
            Song(
                videoId = SourceRegistry.trackKey(config.id, id),
                title = title,
                artist = artist,
                albumName = album,
                thumbnailUrl = thumb.orEmpty(),
                durationText = durationSec?.let(::formatDuration),
                sourceQuality = "LOSSLESS",
                isExplicit = obj["explicit"]?.jsonPrimitive?.booleanOrNull == true,
            )
        }
    }

    private fun searchItunesCatalog(encodedQuery: String, limit: Int): List<Song> {
        val resp = runCatching {
            NetHttp.execute(
                HttpRequest(
                    url = "$ITUNES_SEARCH_URL?term=$encodedQuery&media=music&entity=song&limit=$limit",
                    callTimeoutMs = REQUEST_TIMEOUT_MS,
                    connectTimeoutMs = REQUEST_TIMEOUT_MS,
                ),
            )
        }.getOrNull() ?: return emptyList()
        if (!resp.isSuccessful) return emptyList()

        val root = runCatching { json.parseToJsonElement(resp.text()).jsonObject }.getOrNull() ?: return emptyList()
        val results = root["results"]?.jsonArray ?: return emptyList()
        return results.mapNotNull(::parseItunesSong)
    }

    private fun lookupItunesTrack(trackId: String): CachedTrack? {
        val resp = runCatching {
            NetHttp.execute(
                HttpRequest(
                    url = "$ITUNES_LOOKUP_URL?id=${trackId.encodeURLParameter()}&entity=song",
                    callTimeoutMs = REQUEST_TIMEOUT_MS,
                    connectTimeoutMs = REQUEST_TIMEOUT_MS,
                ),
            )
        }.getOrNull() ?: return null
        if (!resp.isSuccessful) return null

        val root = runCatching { json.parseToJsonElement(resp.text()).jsonObject }.getOrNull() ?: return null
        val obj = root["results"]?.jsonArray?.firstOrNull() as? JsonObject ?: return null
        val id = obj["trackId"]?.jsonPrimitive?.contentOrNull ?: trackId
        val previewUrl = obj["previewUrl"]?.jsonPrimitive?.contentOrNull
        val durationSec = obj["trackTimeMillis"]?.jsonPrimitive?.longOrNull?.let { (it / 1000L).toInt() }
        return CachedTrack(id = id, previewUrl = previewUrl, durationSec = durationSec).also(::remember)
    }

    private fun parseItunesSong(elem: kotlinx.serialization.json.JsonElement): Song? {
        val obj = elem as? JsonObject ?: return null
        val id = obj["trackId"]?.jsonPrimitive?.contentOrNull ?: return null
        val title = obj["trackName"]?.jsonPrimitive?.contentOrNull ?: return null
        val artist = obj["artistName"]?.jsonPrimitive?.contentOrNull ?: "Unknown Artist"
        val album = obj["collectionName"]?.jsonPrimitive?.contentOrNull
        val durationSec = obj["trackTimeMillis"]?.jsonPrimitive?.longOrNull?.let { (it / 1000L).toInt() }
        val previewUrl = obj["previewUrl"]?.jsonPrimitive?.contentOrNull
        val artwork = obj["artworkUrl100"]?.jsonPrimitive?.contentOrNull
            ?.replace("100x100bb", "600x600bb")
            ?.replace("http://", "https://")
        val explicit = obj["trackExplicitness"]?.jsonPrimitive?.contentOrNull
            ?.equals("explicit", ignoreCase = true) == true

        remember(CachedTrack(id = id, previewUrl = previewUrl, durationSec = durationSec))
        return Song(
            videoId = SourceRegistry.trackKey(config.id, id),
            title = title,
            artist = artist,
            albumName = album,
            thumbnailUrl = artwork.orEmpty(),
            durationText = durationSec?.let(::formatDuration),
            sourceQuality = "HIGH",
            isExplicit = explicit,
        )
    }

    // ── Stream helpers ──────────────────────────────────────────────────

    private fun resolveServerStream(base: String, trackId: String, request: StreamRequest): SourceStream? {
        val quality = when (request) {
            StreamRequest.Lossless -> "lossless"
            StreamRequest.HiRes -> "hires"
            StreamRequest.DolbyAtmos -> "atmos"
            is StreamRequest.Capped -> "${request.maxKbps}kbps"
            StreamRequest.Best -> "high"
        }
        val resp = runCatching {
            NetHttp.execute(
                HttpRequest(
                    url = "$base/stream?id=${trackId.encodeURLParameter()}&quality=$quality",
                    headers = authHeaders(),
                    callTimeoutMs = REQUEST_TIMEOUT_MS,
                    connectTimeoutMs = REQUEST_TIMEOUT_MS,
                ),
            )
        }.getOrNull() ?: return null
        if (!resp.isSuccessful) return null

        val root = runCatching { json.parseToJsonElement(resp.text()).jsonObject }.getOrNull() ?: return null
        val payload = root["streams"]?.jsonArray?.firstOrNull() as? JsonObject ?: root
        val streamUrl = (payload["url"] ?: payload["streamUrl"] ?: payload["streamURL"])
            ?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: return null

        val codec = payload["codec"]?.jsonPrimitive?.contentOrNull?.lowercase()
        val lossless = payload["lossless"]?.jsonPrimitive?.booleanOrNull
            ?: (codec == "alac" || codec == "flac")
        val sampleRateHz = payload["sampleRate"]?.jsonPrimitive?.intOrNull
        val bitDepth = payload["bitDepth"]?.jsonPrimitive?.intOrNull
        val bitrateKbps = payload["bitrate"]?.jsonPrimitive?.intOrNull
        val transport = payload["transport"]?.jsonPrimitive?.contentOrNull?.lowercase()
        if (transport == "hls" || transport == "dash") {
            if (!SourceRegistry.host.acceptTransport(streamUrl, transport)) return null
        }
        val headers = payload["headers"]?.jsonObject
            ?.mapNotNull { (k, v) -> v.jsonPrimitive.contentOrNull?.let { k to it } }
            ?.toMap()
            ?: emptyMap()

        return SourceStream(
            url = streamUrl,
            format = StreamFormat(
                codec = codec,
                kbps = bitrateKbps,
                sampleRateHz = sampleRateHz,
                bitDepth = bitDepth,
            ),
            headers = headers,
            belowRequest = request is StreamRequest.Lossless && !lossless,
            durationSec = recall(trackId)?.durationSec,
            matchedId = trackId,
        )
    }

    private fun formatDuration(seconds: Int): String {
        val m = seconds / 60
        val s = seconds % 60
        return "$m:${s.toString().padStart(2, '0')}"
    }
}
