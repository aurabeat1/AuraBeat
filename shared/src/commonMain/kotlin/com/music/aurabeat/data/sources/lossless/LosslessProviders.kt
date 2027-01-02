package com.music.aurabeat.data.sources.lossless

import com.music.aurabeat.data.TrackLog
import com.music.aurabeat.data.sources.SourceRegistry
import com.music.aurabeat.data.sources.StreamFormat
import com.music.aurabeat.data.sources.StreamRequest
import com.music.aurabeat.platform.HttpRequest
import com.music.aurabeat.platform.NetHttp
import com.music.aurabeat.platform.ioDispatcher
import io.ktor.http.encodeURLParameter
import kotlin.io.encoding.Base64
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** One catalogue row from a lossless provider, before a platform turns it into its own Song. */
data class LosslessTrack(
    val id: String,
    val title: String,
    val artist: String,
    val album: String?,
    val durationSec: Int?,
    val coverUrl: String?,
    val explicit: Boolean,
    val isHiRes: Boolean = false,
    val isDolbyAtmos: Boolean = false,
)

/** [transport] is `dash` when [url] is a manifest rather than the file itself. */
data class LosslessStream(
    val url: String,
    val format: StreamFormat,
    val transport: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val decryptionKey: String? = null,
)

/**
 * Built-in ZarzSession-backed lossless providers: catalogue search against each service's own
 * public web API, streams through the broker the Mornye / SpotiFLAC extensions use — see
 * [ZarzSession]. Logic ported from Mornye-Extension (LGPL-3.0).
 */
sealed class LosslessProvider(val id: String, val label: String, appVersion: String) {
    val session = ZarzSession(appVersion) { userAgent }

    abstract suspend fun search(query: String, limit: Int): List<LosslessTrack>

    /** Null when the provider has no lossless copy; throws [VerificationRequired] when unverified. */
    abstract suspend fun stream(
        trackId: String,
        request: StreamRequest = StreamRequest.Lossless,
        preferDolbyAtmos: Boolean = request is StreamRequest.DolbyAtmos && SourceRegistry.host.playsDolbyAtmos,
    ): LosslessStream?

    /** One-use ticket the broker wants before a stream call, bound to the track being asked for. */
    protected suspend fun ticket(provider: String, resource: String, hashPrefix: String = provider): String {
        val payload = session.post(
            "/tickets",
            buildJsonObject {
                put("capability", "download_ticket")
                put("provider", provider)
                put("resource_hash", ZarzSession.sha256Hex("$hashPrefix:track:${resource.lowercase()}"))
            },
        )
        return (payload.str("ticket_id").ifBlank { payload.str("ticket") }).ifBlank {
            throw ZarzException("Ticket response held no ticket")
        }
    }

    data object Tidal : LosslessProvider("tidal", "Tidal", "tidal-web@1.2.5") {
        private const val API = "https://tidal.com/v1"
        private const val CLIENT_ID = "txNoH4kkV41MfH25"
        private const val CLIENT_KEY = "dQjy0MinCEvxi1O4UmxvxWnDjt4cgHBPw8ll6nYBk98="
        private val tokenLock = Mutex()
        private var token = ""
        private var tokenExpires = Instant.DISTANT_PAST

        /** Tidal's signed-out web session: search answers nothing else since 2026-11-20. */
        private suspend fun accessToken(): String = tokenLock.withLock {
            if (token.isNotBlank() && Clock.System.now() < tokenExpires) return token
            val response = http(
                "https://auth.tidal.com/v1/oauth2/token",
                method = "POST",
                body = "client_id=$CLIENT_ID&client_secret=${CLIENT_KEY.encodeURLParameter()}&grant_type=client_credentials",
                contentType = "application/x-www-form-urlencoded",
            )
            val body = response.second?.jsonObject ?: throw ZarzException("Tidal token request failed (HTTP ${response.first})")
            token = body.str("access_token").ifBlank { throw ZarzException("Tidal gave no access token") }
            val lifetime = body["expires_in"]?.jsonPrimitive?.intOrNull ?: 3600
            tokenExpires = Clock.System.now() + (lifetime - 60).coerceAtLeast(60).seconds
            token
        }

        override suspend fun search(query: String, limit: Int): List<LosslessTrack> {
            val url = "$API/search/tracks?query=${query.encodeURLParameter()}&limit=$limit&offset=0" +
                "&countryCode=US&locale=en_US&deviceType=BROWSER"
            val (code, body) = http(url, headers = mapOf("Authorization" to "Bearer ${accessToken()}"))
            if (code == 401) token = ""
            val items = body?.jsonObject?.get("items")?.jsonArray ?: throw ZarzException("Tidal search failed (HTTP $code)")
            return items.mapNotNull { element ->
                val track = element.jsonObject
                if (track["streamReady"]?.jsonPrimitive?.contentOrNull == "false") return@mapNotNull null
                val version = track.str("version")
                val audioModes = track["audioModes"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull?.uppercase() }.orEmpty()
                val tags = (track["mediaMetadata"] as? JsonObject)?.get("tags")?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull?.uppercase() }.orEmpty()
                val qualityText = track.str("audioQuality").uppercase()
                val isDolbyAtmos = "DOLBY_ATMOS" in audioModes || "DOLBY_ATMOS" in tags
                val isHiRes = !isDolbyAtmos && (
                    "HIRES_LOSSLESS" in tags ||
                        "HI_RES_LOSSLESS" in qualityText ||
                        "HI_RES" in qualityText
                    )
                LosslessTrack(
                    id = track.str("id").ifBlank { return@mapNotNull null },
                    title = track.str("title") + if (version.isNotBlank()) " ($version)" else "",
                    artist = track["artists"]?.jsonArray?.joinToString(", ") { it.jsonObject.str("name") }
                        ?.ifBlank { null } ?: track["artist"]?.jsonObject?.str("name").orEmpty(),
                    album = track["album"]?.jsonObject?.str("title")?.ifBlank { null },
                    durationSec = track["duration"]?.jsonPrimitive?.intOrNull,
                    coverUrl = track["album"]?.jsonObject?.str("cover")?.takeIf { it.isNotBlank() }
                        ?.let { "https://resources.tidal.com/images/${it.replace('-', '/')}/640x640.jpg" },
                    explicit = track["explicit"]?.jsonPrimitive?.contentOrNull == "true",
                    isHiRes = isHiRes,
                    isDolbyAtmos = isDolbyAtmos,
                )
            }
        }

        // DOLBY_ATMOS (via endpoint:"manifests" + formats:["EAC3_JOC"], falling back to HI_RES_LOSSLESS -> LOSSLESS),
        // HI_RES_LOSSLESS (up to 24-bit/192 kHz FLAC, falling back to LOSSLESS 16/44.1), or HIGH.
        // The broker answers with a plain FLAC/E-AC-3 URL or, more often now, a DASH manifest of segments,
        // which is saved where the player can open it.
        override suspend fun stream(
            trackId: String,
            request: StreamRequest,
            preferDolbyAtmos: Boolean,
        ): LosslessStream? {
            val atmosAllowed = preferDolbyAtmos && (request is StreamRequest.DolbyAtmos || request is StreamRequest.Lossless)
            val chain = qualityFallbackChain(request, atmosAllowed)
            for (quality in chain) {
                val resolved = runCatching {
                    if (quality == "DOLBY_ATMOS") fetchAtmosStream(trackId) else fetchStream(trackId, quality)
                }.onFailure {
                    if (it is VerificationRequired) throw it
                    TrackLog.w(TAG, "Tidal: $quality failed for $trackId (${it.message})")
                }.getOrNull() ?: continue

                if (quality == "DOLBY_ATMOS" && !resolved.format.isDolbyAtmos) {
                    TrackLog.w(TAG, "Tidal: DOLBY_ATMOS for $trackId returned ${resolved.format.summary}; trying next tier")
                    continue
                }
                return resolved
            }
            return null
        }

        internal fun qualityFallbackChain(request: StreamRequest, atmosAllowed: Boolean): List<String> = when {
            atmosAllowed && (request is StreamRequest.DolbyAtmos || request is StreamRequest.Lossless) ->
                listOf("DOLBY_ATMOS", "HI_RES_LOSSLESS", "LOSSLESS")
            request is StreamRequest.DolbyAtmos ||
                request is StreamRequest.HiRes ||
                request is StreamRequest.Lossless ||
                request is StreamRequest.Best -> listOf("HI_RES_LOSSLESS", "LOSSLESS")
            request is StreamRequest.Capped && request.maxKbps >= 1411 -> listOf("HI_RES_LOSSLESS", "LOSSLESS")
            else -> listOf("HIGH")
        }

        internal fun atmosRequestBody(trackId: String): JsonObject = buildJsonObject {
            put("id", trackId)
            put("endpoint", "manifests")
            put("formats", JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("EAC3_JOC"))))
        }

        /**
         * Mornye `tidal-web` v1.2.18 Atmos flow: `/dl/tid` with `endpoint: "manifests"` and
         * `formats: ["EAC3_JOC"]` returns a signed manifest URI that we fetch as DASH MPD text.
         * Falls back cleanly when the track does not advertise `EAC3_JOC`.
         */
        private suspend fun fetchAtmosStream(trackId: String): LosslessStream? {
            val startedAt = Clock.System.now()
            val ticket = ticket("tid", trackId)
            val ticketAt = Clock.System.now()
            val payload = session.post(
                "/dl/tid",
                atmosRequestBody(trackId),
                mapOf("X-Zarz-Ticket" to ticket),
            )
            slowBroker("Tidal Atmos", trackId, startedAt, ticketAt)

            val manifestData = payload["data"] as? JsonObject
            val attributes = ((manifestData?.get("data") as? JsonObject)?.get("attributes") as? JsonObject)
                ?: (manifestData?.get("attributes") as? JsonObject)
                ?: run {
                    TrackLog.w(TAG, "Tidal: Atmos manifest missing attributes for $trackId (keys=${payload.keys}, dataKeys=${manifestData?.keys})")
                    return null
                }
            val formats = (attributes["formats"] as? JsonArray)
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.uppercase() }
                .orEmpty()
            if (formats.isNotEmpty() && formats.none { it == "EAC3_JOC" || it == "EC-3" || it == "DOLBY_ATMOS" }) {
                TrackLog.d(TAG, "Tidal: track=$trackId does not report EAC3_JOC (formats=$formats)")
                return null
            }
            val manifestUri = attributes.str("uri").ifBlank {
                TrackLog.w(TAG, "Tidal: Atmos manifest URI blank for $trackId (attrKeys=${attributes.keys})")
                return null
            }
            val manifestText = withContext(ioDispatcher) {
                val resp = NetHttp.execute(
                    HttpRequest(
                        url = manifestUri,
                        method = "GET",
                        headers = mapOf(
                            "Accept" to "application/dash+xml,text/xml,application/xml;q=0.9,*/*;q=0.8",
                            "User-Agent" to userAgent,
                        ),
                        callTimeoutMs = 15_000L,
                    ),
                )
                if (resp.isSuccessful) resp.text() else {
                    TrackLog.w(TAG, "Tidal: Atmos manifest fetch returned HTTP ${resp.code} for $trackId")
                    null
                }
            } ?: return null

            val detectedCodec = detectDolbyCodec(manifestText)
            if (formats.isEmpty() && detectedCodec == null) {
                TrackLog.w(TAG, "Tidal: Atmos manifest for $trackId contained no Dolby codec marker; skipping")
                return null
            }
            val manifestCodec = detectedCodec ?: "eac3-joc"
            val manifestRate = parseMaxSampleRateHz(manifestText) ?: 48_000
            val file = LosslessStore.manifestFile("tidal-$trackId-atmos.mpd", manifestText) ?: run {
                TrackLog.w(TAG, "Tidal: Atmos $trackId is a DASH manifest, which this player can't open; skipping")
                return null
            }
            val transport = if (file.endsWith(".m3u8", ignoreCase = true)) null else "dash"
            return LosslessStream(
                url = file,
                format = StreamFormat(codec = manifestCodec, sampleRateHz = manifestRate, bitDepth = null),
                transport = transport,
            )
        }

        private suspend fun fetchStream(trackId: String, quality: String): LosslessStream? {
            val startedAt = Clock.System.now()
            val ticket = ticket("tid", trackId)
            val ticketAt = Clock.System.now()
            val payload = session.post(
                "/dl/tid",
                buildJsonObject {
                    put("id", trackId)
                    put("quality", quality)
                },
                mapOf("X-Zarz-Ticket" to ticket),
            )
            slowBroker("Tidal", trackId, startedAt, ticketAt)
            val data = payload["data"] as? JsonObject ?: return null
            if (data.str("assetPresentation").equals("PREVIEW", ignoreCase = true)) return null
            val manifest = Base64.decode(data.str("manifest").ifBlank { return null }).decodeToString()
            val audioMode = data.str("audioMode").uppercase()
            val isAtmosHint = audioMode == "DOLBY_ATMOS"
            if (quality == "DOLBY_ATMOS") {
                TrackLog.d(
                    TAG,
                    "Tidal: /dl/tid DOLBY_ATMOS track=$trackId audioMode='${audioMode.ifBlank { "?" }}' " +
                        "mime='${data.str("manifestMimeType")}'",
                )
            }
            val baseFormat = StreamFormat(
                codec = if (isAtmosHint) "eac3-joc" else "flac",
                sampleRateHz = data["sampleRate"]?.jsonPrimitive?.intOrNull,
                bitDepth = if (isAtmosHint) null else data["bitDepth"]?.jsonPrimitive?.intOrNull,
            )
            if (!manifest.trimStart().startsWith("{")) {
                val manifestCodec = detectDolbyCodec(manifest) ?: if (isAtmosHint) "eac3-joc" else "flac"
                val manifestRate = parseMaxSampleRateHz(manifest)
                val resolvedRate = when {
                    manifestCodec in DOLBY_CODECS -> manifestRate ?: baseFormat.sampleRateHz ?: 48_000
                    else -> maxOf(baseFormat.sampleRateHz ?: 0, manifestRate ?: 0).takeIf { it > 0 }
                }
                val format = baseFormat.copy(
                    codec = manifestCodec,
                    sampleRateHz = resolvedRate,
                    bitDepth = if (manifestCodec in DOLBY_CODECS) null else baseFormat.bitDepth,
                )
                val file = LosslessStore.manifestFile("tidal-$trackId.mpd", manifest) ?: run {
                    TrackLog.w(TAG, "Tidal: $trackId is a DASH manifest, which this player can't open; skipping")
                    return null
                }
                // iOS's manifestFile rewrites the DASH manifest into an HLS playlist of the same
                // segments and hands back a local .m3u8 it can already open directly — no transport
                // flag to ask the host about. Android/Desktop still save the raw .mpd for their own
                // DASH engines, which do need acceptTransport asked before it is opened.
                val transport = if (file.endsWith(".m3u8", ignoreCase = true)) null else "dash"
                return LosslessStream(url = file, format = format, transport = transport)
            }
            val bts = json.parseToJsonElement(manifest).jsonObject
            val url = bts["urls"]?.jsonArray?.firstOrNull()?.jsonPrimitive?.contentOrNull ?: return null
            val mime = bts.str("mimeType").lowercase()
            val codecs = bts.str("codecs").lowercase()
            val detectedDolby = detectDolbyCodec("$codecs $mime") ?: if (isAtmosHint) "eac3-joc" else null
            val codec = when {
                detectedDolby != null -> detectedDolby
                "flac" in mime || mime.isBlank() -> "flac"
                else -> mime.substringAfter('/')
            }
            return LosslessStream(
                url = url,
                format = baseFormat.copy(
                    codec = codec,
                    bitDepth = if (detectedDolby != null) null else baseFormat.bitDepth,
                ),
            )
        }
    }

    data object Qobuz : LosslessProvider("qobuz", "Qobuz", "qobuz-web@1.2.21") {
        private const val WIDGET_APP_ID = "735532640"
        private const val APP_ID = "798273057"

        /**
         * The broker's signed Qobuz catalogue first, as qobuz-web does; Qobuz's own public API, which
         * answers this app id with nothing for most queries, only when that fails.
         */
        override suspend fun search(query: String, limit: Int): List<LosslessTrack> {
            val params = "query=${query.encodeURLParameter()}&limit=$limit&offset=0"
            val body = runCatching { session.get("/qbz/track/search?$params&app_id=$APP_ID") }
                .onFailure { if (it is VerificationRequired) throw it; TrackLog.w(TAG, "Qobuz: signed search failed: ${it.message}") }
                .getOrNull()
                ?: http("https://www.qobuz.com/api.json/0.2/track/search?$params", headers = mapOf("X-App-Id" to WIDGET_APP_ID)).second?.jsonObject
            val items = body?.get("tracks")?.jsonObject?.get("items")?.jsonArray
                ?: throw ZarzException("Qobuz search returned no track list")
            return items.mapNotNull { element ->
                val track = element.jsonObject
                if (track["streamable"]?.jsonPrimitive?.contentOrNull == "false") return@mapNotNull null
                val version = track.str("version")
                val album = track["album"] as? JsonObject
                val maxBitDepth = track["maximum_bit_depth"]?.jsonPrimitive?.intOrNull
                val isHiRes = track["hires_streamable"]?.jsonPrimitive?.contentOrNull == "true" ||
                    track["hires"]?.jsonPrimitive?.contentOrNull == "true" ||
                    (maxBitDepth != null && maxBitDepth >= 24)
                LosslessTrack(
                    id = track.str("id").ifBlank { return@mapNotNull null },
                    title = track.str("title") + if (version.isNotBlank()) " ($version)" else "",
                    artist = (track["performer"] as? JsonObject)?.str("name")?.ifBlank { null }
                        ?: (album?.get("artist") as? JsonObject)?.str("name").orEmpty(),
                    album = album?.str("title")?.ifBlank { null },
                    durationSec = track["duration"]?.jsonPrimitive?.intOrNull,
                    coverUrl = (album?.get("image") as? JsonObject)?.str("large")?.ifBlank { null },
                    explicit = track["parental_warning"]?.jsonPrimitive?.contentOrNull == "true",
                    isHiRes = isHiRes,
                )
            }
        }

        // Qobuz serves stereo FLAC up to 24-bit/192 kHz (no Dolby Atmos), walking
        // hi-res-max (24/192) -> hi-res (24/96) -> cd (16/44.1) to match Mornye qobuz-web.
        override suspend fun stream(
            trackId: String,
            request: StreamRequest,
            preferDolbyAtmos: Boolean,
        ): LosslessStream? {
            val trackUrl = "https://open.qobuz.com/track/$trackId"
            val chain = qualityFallbackChain(request)
            for (quality in chain) {
                val resolved = runCatching { fetchQobuzStream(trackId, trackUrl, quality) }
                    .onFailure {
                        if (it is VerificationRequired) throw it
                        TrackLog.w(TAG, "Qobuz: $quality failed for $trackId (${it.message})")
                    }
                    .getOrNull()
                if (resolved != null) return resolved
            }
            return null
        }

        internal fun qualityFallbackChain(request: StreamRequest): List<String> = when (request) {
            is StreamRequest.DolbyAtmos,
            is StreamRequest.HiRes,
            is StreamRequest.Lossless,
            is StreamRequest.Best,
            -> listOf("hi-res-max", "hi-res", "cd")
            is StreamRequest.Capped -> if (request.maxKbps >= 1411) listOf("hi-res-max", "hi-res", "cd") else listOf("cd")
        }

        private suspend fun fetchQobuzStream(trackId: String, trackUrl: String, quality: String): LosslessStream? {
            val startedAt = Clock.System.now()
            // The broker hashes the ticket on `url`, not the id — see qobuz-web's fetchProviderDownloadInfo.
            val ticket = ticket("qbz", trackUrl)
            val ticketAt = Clock.System.now()
            val payload = session.post(
                "/dl/qbz",
                buildJsonObject {
                    put("quality", quality)
                    put("upload_to_r2", false)
                    put("id", trackId)
                    put("type", "track")
                    put("url", trackUrl)
                },
                mapOf("X-Zarz-Ticket" to ticket),
            )
            slowBroker("Qobuz ($quality)", trackId, startedAt, ticketAt)
            val nested = payload["data"] as? JsonObject
            val url = listOf(payload, nested).firstNotNullOfOrNull { obj ->
                obj?.let { o -> listOf("download_url", "url", "link").map { o.str(it) }.firstOrNull(String::isNotBlank) }
            } ?: return null
            val rate = (payload["sampling_rate"] ?: nested?.get("sampling_rate"))?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
            return LosslessStream(
                url = url,
                format = StreamFormat(
                    codec = "flac",
                    bitDepth = (payload["bit_depth"] ?: nested?.get("bit_depth"))?.jsonPrimitive?.intOrNull,
                    sampleRateHz = rate?.let { if (it < 1000) (it * 1000).toInt() else it.toInt() },
                ),
            )
        }
    }

    data object AppleMusic : LosslessProvider("apple-music", "Apple Music", "apple-music@1.5.2") {
        private const val ITUNES_SEARCH = "https://itunes.apple.com/search"
        private const val ITUNES_LOOKUP = "https://itunes.apple.com/lookup"
        private val urlLock = Mutex()
        private val trackUrls = mutableMapOf<String, String>()

        override suspend fun search(query: String, limit: Int): List<LosslessTrack> {
            val url = "$ITUNES_SEARCH?term=${query.encodeURLParameter()}&media=music&entity=song&limit=${limit.coerceIn(1, 25)}&country=US"
            val (code, body) = http(url)
            val results = body?.jsonObject?.get("results")?.jsonArray
                ?: throw ZarzException("Apple Music search failed (HTTP $code)")
            return results.mapNotNull { element ->
                val item = element as? JsonObject ?: return@mapNotNull null
                val id = item["trackId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val title = item.str("trackName").ifBlank { return@mapNotNull null }
                val viewUrl = normalizeAppleTrackUrl(item.str("trackViewUrl"))
                if (viewUrl != null) {
                    urlLock.withLock { trackUrls[id] = viewUrl }
                }
                val artwork = item.str("artworkUrl100").ifBlank { item.str("artworkUrl60") }
                    .takeIf { it.isNotBlank() }
                    ?.replace("100x100bb", "600x600bb")
                    ?.replace("60x60bb", "600x600bb")
                LosslessTrack(
                    id = id,
                    title = title,
                    artist = item.str("artistName"),
                    album = item.str("collectionName").ifBlank { null },
                    durationSec = item["trackTimeMillis"]?.jsonPrimitive?.longOrNull?.let { (it / 1000L).toInt() }?.takeIf { it > 0 },
                    coverUrl = artwork,
                    explicit = item.str("trackExplicitness").equals("explicit", ignoreCase = true),
                    isHiRes = false,
                    isDolbyAtmos = false,
                )
            }
        }

        override suspend fun stream(
            trackId: String,
            request: StreamRequest,
            preferDolbyAtmos: Boolean,
        ): LosslessStream? {
            val trackUrl = urlLock.withLock { trackUrls[trackId] }
                ?: lookupTrackViewUrl(trackId)
                ?: "https://music.apple.com/us/song/$trackId"

            val atmosAllowed = preferDolbyAtmos && (request is StreamRequest.DolbyAtmos || request is StreamRequest.Lossless)
            val chain = qualityFallbackChain(request, atmosAllowed)
            for (codec in chain) {
                val resolved = runCatching { fetchAppleStream(trackUrl, codec) }
                    .onFailure {
                        if (it is VerificationRequired) throw it
                        TrackLog.w(TAG, "Apple Music: $codec failed for $trackId (${it.message})")
                    }
                    .getOrNull()
                if (resolved != null) return resolved
            }
            return null
        }

        internal fun qualityFallbackChain(request: StreamRequest, atmosAllowed: Boolean): List<String> = when {
            atmosAllowed && (request is StreamRequest.DolbyAtmos || request is StreamRequest.Lossless) ->
                listOf("atmos", "alac", "aac")
            request is StreamRequest.DolbyAtmos ||
                request is StreamRequest.HiRes ||
                request is StreamRequest.Lossless -> listOf("alac", "aac")
            request is StreamRequest.Capped && request.maxKbps >= 1411 -> listOf("alac", "aac")
            else -> listOf("aac")
        }

        internal fun normalizeAppleTrackUrl(raw: String): String? {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("https://music.apple.com/")) return null
            val base = trimmed.substringBefore('?')
            val query = trimmed.substringAfter('?', "")
            if (query.isBlank()) return base
            val kept = query.split('&')
                .filter { part ->
                    val key = part.substringBefore('=').lowercase()
                    key.isNotBlank() && key != "uo" && key != "at" && key != "ct" && key != "ls" && key != "app"
                }
            return if (kept.isEmpty()) base else "$base?${kept.joinToString("&")}"
        }

        private suspend fun lookupTrackViewUrl(trackId: String): String? {
            val (_, body) = http("$ITUNES_LOOKUP?id=${trackId.encodeURLParameter()}&entity=song")
            val first = body?.jsonObject?.get("results")?.jsonArray?.firstOrNull() as? JsonObject ?: return null
            val viewUrl = normalizeAppleTrackUrl(first.str("trackViewUrl")) ?: return null
            urlLock.withLock { trackUrls[trackId] = viewUrl }
            return viewUrl
        }

        private suspend fun fetchAppleStream(trackUrl: String, codec: String): LosslessStream? {
            val startedAt = Clock.System.now()
            val ticket = ticket("app", trackUrl, hashPrefix = "apple")
            val ticketAt = Clock.System.now()
            val result = session.post(
                "/dl/app/download",
                buildJsonObject {
                    put("url", trackUrl)
                    put("codec", codec)
                },
                mapOf("X-Zarz-Ticket" to ticket),
            )
            slowBroker("Apple Music ($codec)", trackUrl.substringAfterLast('/'), startedAt, ticketAt)

            val nested = result["data"] as? JsonObject
            val directUrl = result.str("download_url").ifBlank { nested?.str("download_url").orEmpty() }
            val completedObj: JsonObject
            val finalUrl: String
            if (directUrl.isNotBlank()) {
                completedObj = nested ?: result
                finalUrl = directUrl
            } else {
                val jobId = result.str("job_id").ifBlank { nested?.str("job_id").orEmpty() }
                if (jobId.isBlank()) {
                    TrackLog.w(TAG, "Apple Music: /dl/app/download returned neither download_url nor job_id (keys=${result.keys})")
                    return null
                }
                val polled = pollAppleJob(jobId) ?: return null
                completedObj = (polled["data"] as? JsonObject) ?: polled
                finalUrl = completedObj.str("download_url").ifBlank { polled.str("download_url") }
                if (finalUrl.isBlank()) return null
            }

            val returnedCodec = completedObj.str("codec").ifBlank { codec }.lowercase()
            val actualCodec = when {
                "atmos" in returnedCodec || "eac3" in returnedCodec || "ec-3" in returnedCodec -> "eac3-joc"
                "ac3" in returnedCodec -> "ac3"
                "aac" in returnedCodec -> "aac"
                else -> "alac"
            }
            val sampleRate = (completedObj["sample_rate"] ?: completedObj["sampleRate"])?.jsonPrimitive?.intOrNull
                ?: if (actualCodec == "alac") 44_100 else if (actualCodec == "eac3-joc") 48_000 else null
            val bitDepth = (completedObj["bit_depth"] ?: completedObj["bitDepth"])?.jsonPrimitive?.intOrNull
                ?: if (actualCodec == "alac") 16 else null
            return LosslessStream(
                url = finalUrl,
                format = StreamFormat(
                    codec = actualCodec,
                    kbps = if (actualCodec == "aac") 256 else null,
                    sampleRateHz = sampleRate,
                    bitDepth = bitDepth,
                ),
                headers = mapOf("User-Agent" to userAgent),
            )
        }

        private suspend fun pollAppleJob(jobId: String): JsonObject? {
            repeat(40) {
                val status = session.get("/dl/app/status/${jobId.encodeURLParameter()}")
                val nested = status["data"] as? JsonObject
                when (status.str("status").ifBlank { nested?.str("status").orEmpty() }.lowercase()) {
                    "completed" -> return status
                    "failed" -> {
                        TrackLog.w(TAG, "Apple Music: job $jobId failed (${status.str("error").ifBlank { nested?.str("error").orEmpty() }})")
                        return null
                    }
                }
                val waitMs = (
                    status["poll_after_ms"]?.jsonPrimitive?.longOrNull
                        ?: nested?.get("poll_after_ms")?.jsonPrimitive?.longOrNull
                        ?: 1_000L
                    ).coerceIn(750L, 5_000L)
                delay(waitMs)
            }
            TrackLog.w(TAG, "Apple Music: job $jobId timed out")
            return null
        }
    }

    data object Amazon : LosslessProvider("amazon", "Amazon Music", "amzn@2.3.12") {
        private const val SKILL_BASE = "https://na.mesk.skill.music.a2z.com/api"
        private const val MUSIC_BASE = "https://music.amazon.com"
        private const val DEFAULT_APP_VERSION = "1.0.9678.0"
        private val ASIN_FIND_REGEX = Regex("""\bB0[A-Z0-9]{8}\b""")
        private val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/152.0.0.0 Safari/537.36"

        private val sessionLock = Mutex()
        private var deviceId = ""
        private var sessionId = ""
        private var csrfToken = ""
        private var csrfTs = ""
        private var csrfRnd = ""
        private var appVersion = DEFAULT_APP_VERSION
        private var displayLanguage = "en_US"
        private var cookieHeader = ""
        private var sessionReady = false

        private suspend fun ensureSearchSession(forceRefresh: Boolean = false) = sessionLock.withLock {
            if (sessionReady && !forceRefresh) return@withLock
            val response = withContext(ioDispatcher) {
                runCatching {
                    NetHttp.execute(
                        HttpRequest(
                            url = "$MUSIC_BASE/config.json?skipToken=false&clientApplication=skyfire",
                            method = "POST",
                            headers = mapOf("User-Agent" to BROWSER_UA, "Accept" to "application/json"),
                            body = ByteArray(0),
                            callTimeoutMs = 15_000L,
                        ),
                    )
                }.getOrNull()
            }
            val cookies = response?.headers
                ?.entries
                ?.filter { it.key.equals("set-cookie", ignoreCase = true) }
                ?.flatMap { it.value }
                ?.mapNotNull { it.substringBefore(';').trim().takeIf(String::isNotBlank) }
                .orEmpty()
            if (cookies.isNotEmpty()) {
                cookieHeader = cookies.joinToString("; ")
            }
            val cfg = response?.takeIf { it.isSuccessful }
                ?.let { runCatching { json.parseToJsonElement(it.text()).jsonObject }.getOrNull() }
            if (cfg != null) {
                deviceId = cfg.str("deviceId")
                sessionId = cfg.str("sessionId")
                appVersion = cfg.str("version").ifBlank { DEFAULT_APP_VERSION }
                displayLanguage = cfg.str("displayLanguage").ifBlank { "en_US" }
                val csrf = cfg["csrf"] as? JsonObject
                csrfToken = csrf?.str("token").orEmpty()
                csrfTs = csrf?.str("ts").orEmpty().ifBlank { (Clock.System.now().toEpochMilliseconds() / 1000L).toString() }
                csrfRnd = csrf?.str("rnd").orEmpty().ifBlank { Random.nextInt(1, 2_000_000_000).toString() }
            } else {
                deviceId = Random.nextLong(10_000_000_000_000_000L, 99_999_999_999_999_999L).toString()
                sessionId = "${Random.nextInt(100, 999)}-${Random.nextInt(1_000_000, 9_999_999)}-${Random.nextInt(1_000_000, 9_999_999)}"
                csrfToken = ""
                csrfTs = (Clock.System.now().toEpochMilliseconds() / 1000L).toString()
                csrfRnd = Random.nextInt(1, 2_000_000_000).toString()
                appVersion = DEFAULT_APP_VERSION
                displayLanguage = "en_US"
            }
            sessionReady = true
        }

        private suspend fun buildAmazonHeadersJson(pageUrl: String): String = sessionLock.withLock {
            val nowMs = Clock.System.now().toEpochMilliseconds()
            val csrfJson = buildJsonObject {
                put("interface", "CSRFInterface.v1_0.CSRFHeaderElement")
                put("token", csrfToken)
                put("timestamp", csrfTs.ifBlank { (nowMs / 1000L).toString() })
                put("rndNonce", csrfRnd.ifBlank { Random.nextInt(1, 2_000_000_000).toString() })
            }.toString()
            val authJson = buildJsonObject {
                put("interface", "ClientAuthenticationInterface.v1_0.ClientTokenElement")
                put("accessToken", "")
            }.toString()
            buildJsonObject {
                put("x-amzn-authentication", authJson)
                put("x-amzn-device-model", "WEBPLAYER")
                put("x-amzn-device-width", "1920")
                put("x-amzn-device-family", "WebPlayer")
                put("x-amzn-device-id", deviceId)
                put("x-amzn-user-agent", BROWSER_UA)
                put("x-amzn-session-id", sessionId)
                put("x-amzn-device-height", "1080")
                put("x-amzn-request-id", "${Random.nextInt(100000, 999999)}-$nowMs")
                put("x-amzn-device-language", displayLanguage)
                put("x-amzn-currency-of-preference", "USD")
                put("x-amzn-os-version", "1.0")
                put("x-amzn-application-version", appVersion)
                put("x-amzn-device-time-zone", "UTC")
                put("x-amzn-timestamp", nowMs.toString())
                put("x-amzn-csrf", csrfJson)
                put("x-amzn-music-domain", "music.amazon.com")
                put("x-amzn-referer", "")
                put("x-amzn-affiliate-tags", "")
                put("x-amzn-ref-marker", "")
                put("x-amzn-page-url", pageUrl)
                put("x-amzn-weblab-id-overrides", "")
                put("x-amzn-video-player-token", "")
                put("x-amzn-feature-flags", "")
                put("x-amzn-has-profile-id", "")
                put("x-amzn-age-band", "")
            }.toString()
        }

        override suspend fun search(query: String, limit: Int): List<LosslessTrack> {
            ensureSearchSession()
            val pageUrl = "$MUSIC_BASE/search/${query.encodeURLParameter()}"
            var data = executeShowSearch(query, pageUrl)
            if (data != null && isServiceErrorDialog(data)) {
                ensureSearchSession(forceRefresh = true)
                data = executeShowSearch(query, pageUrl)
            }
            val root = data ?: throw ZarzException("Amazon Music search failed")
            if (isServiceErrorDialog(root)) throw ZarzException("Amazon Music search refused")
            return parseSearchTracks(root, limit)
        }

        private suspend fun executeShowSearch(keyword: String, pageUrl: String): JsonObject? {
            val payload = buildJsonObject {
                put("filter", """{"IsLibrary":["false"]}""")
                put(
                    "keyword",
                    buildJsonObject {
                        put("interface", "Web.TemplatesInterface.v1_0.Touch.SearchTemplateInterface.SearchKeywordClientInformation")
                        put("keyword", keyword)
                    }.toString(),
                )
                put("suggestedKeyword", keyword)
                put("userHash", """{"level":"LIBRARY_MEMBER"}""")
                put("headers", buildAmazonHeadersJson(pageUrl))
            }.toString()
            val cookie = sessionLock.withLock { cookieHeader }
            val headers = buildMap {
                put("User-Agent", BROWSER_UA)
                put("Origin", MUSIC_BASE)
                put("Referer", pageUrl)
                if (cookie.isNotBlank()) put("Cookie", cookie)
            }
            val response = withContext(ioDispatcher) {
                runCatching {
                    NetHttp.execute(
                        HttpRequest(
                            url = "$SKILL_BASE/showSearch",
                            method = "POST",
                            headers = headers,
                            body = payload.encodeToByteArray(),
                            contentType = "text/plain;charset=UTF-8",
                            callTimeoutMs = 15_000L,
                        ),
                    )
                }.getOrNull()
            } ?: return null
            if (!response.isSuccessful) return null
            return runCatching { json.parseToJsonElement(response.text()).jsonObject }.getOrNull()
        }

        private fun isServiceErrorDialog(data: JsonObject): Boolean {
            val methods = data["methods"] as? JsonArray ?: return false
            var sawDialog = false
            for (method in methods) {
                val template = (method as? JsonObject)?.get("template") as? JsonObject ?: continue
                val iface = template.str("interface")
                if (iface.endsWith("SearchTemplate")) return false
                if (iface.endsWith("DialogTemplate")) sawDialog = true
            }
            return sawDialog
        }

        private fun parseSearchTracks(data: JsonObject, limit: Int): List<LosslessTrack> {
            val results = mutableListOf<LosslessTrack>()
            val seen = mutableSetOf<String>()
            val widgets = mutableListOf<JsonObject>()
            collectWidgets(data, widgets)

            for (widget in widgets) {
                val items = widget["items"] as? JsonArray ?: continue
                for (elem in items) {
                    if (results.size >= limit) return results
                    val item = elem as? JsonObject ?: continue
                    val title = textValue(item["primaryText"]).ifBlank { continue }
                    val deeplink = ((item["primaryTextLink"] as? JsonObject)?.str("deeplink").orEmpty())
                        .ifBlank { (item["primaryLink"] as? JsonObject)?.str("deeplink").orEmpty() }
                    val trackId = extractAsin(deeplink) ?: continue
                    if (!seen.add(trackId)) continue

                    val artist = textValue(item["secondaryText1"])
                        .ifBlank { textValue(item["secondaryText"]) }
                    val durationSec = parseDurationMmSs(textValue(item["secondaryText3"]))
                        ?: parseDurationMmSs(textValue(item["duration"]))
                    val coverUrl = item.str("image")
                        .ifBlank { item.str("images") }
                        .takeIf { it.isNotBlank() }
                    val tags = item["tags"]?.toString()?.uppercase().orEmpty() +
                        item["icon"]?.toString()?.uppercase().orEmpty()
                    val isAtmos = "ATMOS" in tags
                    val isHiRes = !isAtmos && ("ULTRA" in tags || "UHD" in tags)
                    val explicit = item.toString().contains("\"E\"", ignoreCase = false) &&
                        item.toString().contains("explicit", ignoreCase = true)

                    results += LosslessTrack(
                        id = trackId,
                        title = title,
                        artist = artist,
                        album = textValue(item["secondaryText2"]).ifBlank { null },
                        durationSec = durationSec,
                        coverUrl = coverUrl,
                        explicit = explicit,
                        isHiRes = isHiRes,
                        isDolbyAtmos = isAtmos,
                    )
                }
            }
            return results
        }

        private fun collectWidgets(element: JsonElement, out: MutableList<JsonObject>) {
            when (element) {
                is JsonObject -> {
                    val iface = element.str("interface")
                    if (
                        "VisualShovelerWidgetElement" in iface ||
                        "FeaturedShovelerWidgetElement" in iface ||
                        "DescriptiveShowcaseWidgetElement" in iface ||
                        "DescriptiveTableWidgetElement" in iface
                    ) {
                        out += element
                    }
                    element.values.forEach { collectWidgets(it, out) }
                }
                is JsonArray -> element.forEach { collectWidgets(it, out) }
                else -> Unit
            }
        }

        private fun textValue(element: JsonElement?): String = when (element) {
            is JsonObject -> element.str("text").ifBlank { element.str("label") }
            is kotlinx.serialization.json.JsonPrimitive -> element.contentOrNull.orEmpty()
            else -> ""
        }.trim()

        private fun extractAsin(deeplink: String): String? {
            if (deeplink.isBlank()) return null
            val trackParam = Regex("""[?&]trackAsin=(B0[A-Z0-9]{8})""", RegexOption.IGNORE_CASE)
                .find(deeplink)?.groupValues?.getOrNull(1)?.uppercase()
            if (trackParam != null) return trackParam
            val trackPath = Regex("""/tracks?/(B0[A-Z0-9]{8})""", RegexOption.IGNORE_CASE)
                .find(deeplink)?.groupValues?.getOrNull(1)?.uppercase()
            if (trackPath != null) return trackPath
            if ("/albums/" in deeplink.lowercase() || "/artists/" in deeplink.lowercase() || "/playlists/" in deeplink.lowercase()) {
                return null
            }
            return ASIN_FIND_REGEX.find(deeplink.uppercase())?.value
        }

        private fun parseDurationMmSs(text: String): Int? {
            val parts = text.trim().split(':').mapNotNull { it.toIntOrNull() }
            return when (parts.size) {
                2 -> parts[0] * 60 + parts[1]
                3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
                else -> null
            }?.takeIf { it > 0 }
        }

        override suspend fun stream(
            trackId: String,
            request: StreamRequest,
            preferDolbyAtmos: Boolean,
        ): LosslessStream? {
            val atmosAllowed = preferDolbyAtmos && (request is StreamRequest.DolbyAtmos || request is StreamRequest.Lossless)
            val chain = qualityFallbackChain(request, atmosAllowed)
            for (codec in chain) {
                val resolved = runCatching { fetchAmazonStream(trackId, codec) }
                    .onFailure {
                        if (it is VerificationRequired) throw it
                        TrackLog.w(TAG, "Amazon: $codec failed for $trackId (${it.message})")
                    }
                    .getOrNull()
                if (resolved != null) return resolved
            }
            return null
        }

        internal fun qualityFallbackChain(request: StreamRequest, atmosAllowed: Boolean): List<String> = when {
            atmosAllowed && (request is StreamRequest.DolbyAtmos || request is StreamRequest.Lossless) ->
                listOf("eac3", "flac", "opus")
            request is StreamRequest.DolbyAtmos ||
                request is StreamRequest.HiRes ||
                request is StreamRequest.Lossless -> listOf("flac", "opus")
            request is StreamRequest.Capped && request.maxKbps >= 1411 -> listOf("flac", "opus")
            else -> listOf("opus")
        }

        private suspend fun fetchAmazonStream(asin: String, requestedCodec: String): LosslessStream? {
            val startedAt = Clock.System.now()
            val ticket = ticket("amazeamazeamaze", asin)
            val ticketAt = Clock.System.now()
            val payload = session.post(
                "/dl/amazeamazeamaze",
                buildJsonObject {
                    put("asin", asin)
                    put("codec", requestedCodec)
                },
                mapOf("X-Zarz-Ticket" to ticket),
            )
            slowBroker("Amazon ($requestedCodec)", asin, startedAt, ticketAt)

            val item = (payload["data"] as? JsonArray)?.firstOrNull() as? JsonObject
                ?: payload["data"] as? JsonObject
                ?: payload
            val audio = item["audio"] as? JsonObject
                ?: item["stream"] as? JsonObject
                ?: run {
                    TrackLog.w(TAG, "Amazon: /dl/amazeamazeamaze returned no audio object for $asin (keys=${item.keys})")
                    return null
                }
            val url = audio.str("url")
                .ifBlank { audio.str("base_url") }
                .ifBlank { item.str("download_url") }
                .ifBlank {
                    TrackLog.w(TAG, "Amazon: no stream URL for $asin (audioKeys=${audio.keys})")
                    return null
                }
            val key = audio.str("key").replace(Regex("""[\s:-]+"""), "").takeIf { it.isNotBlank() }
            val rawCodec = audio.str("codec").ifBlank { requestedCodec }.lowercase()
            val normalizedCodec = when {
                "ac4" in rawCodec || "ac-4" in rawCodec -> "ac4"
                "eac3" in rawCodec || "ec-3" in rawCodec || "e-ac-3" in rawCodec || "atmos" in rawCodec -> "eac3-joc"
                "opus" in rawCodec -> "opus"
                "alac" in rawCodec -> "alac"
                "aac" in rawCodec || "mp4a" in rawCodec -> "aac"
                else -> "flac"
            }
            val sampleRate = audio["sampleRate"]?.jsonPrimitive?.intOrNull
                ?.let { if (it in 1..999) it * 1000 else it }
            val bitDepth = (audio["bitDepth"] ?: audio["bitsPerSample"])?.jsonPrimitive?.intOrNull
                ?.takeIf { normalizedCodec !in DOLBY_CODECS }

            return LosslessStream(
                url = url,
                format = StreamFormat(
                    codec = normalizedCodec,
                    kbps = if (normalizedCodec == "opus") 320 else null,
                    sampleRateHz = sampleRate,
                    bitDepth = bitDepth,
                ),
                headers = mapOf("User-Agent" to BROWSER_UA),
                decryptionKey = key,
            )
        }
    }

    data object Deezer : LosslessProvider("deezer", "Deezer", "deezer@1.3.5") {
        private const val API = "https://api.deezer.com"
        private val MEDIA_ID_REGEX = Regex("""/media/(?:\d+/){1,6}(\d{3,})/[0-9a-f]{16,}\.[a-z0-9]+(?:[?#]|$)""", RegexOption.IGNORE_CASE)
        private val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"

        override suspend fun search(query: String, limit: Int): List<LosslessTrack> {
            val url = "$API/search/track?q=${query.encodeURLParameter()}&limit=${limit.coerceIn(1, 50)}"
            val (code, body) = http(url)
            val data = body?.jsonObject?.get("data")?.jsonArray
                ?: throw ZarzException("Deezer search failed (HTTP $code)")
            return data.mapNotNull { element ->
                val item = element as? JsonObject ?: return@mapNotNull null
                val id = item["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val title = item.str("title").ifBlank { return@mapNotNull null }
                val version = item.str("title_version")
                val fullTitle = if (version.isNotBlank() && !title.contains(version, ignoreCase = true)) {
                    "$title $version"
                } else {
                    title
                }
                val album = item["album"] as? JsonObject
                val artist = (item["artist"] as? JsonObject)?.str("name").orEmpty()
                val cover = album?.str("cover_big").orEmpty()
                    .ifBlank { album?.str("cover_medium").orEmpty() }
                    .ifBlank { null }
                LosslessTrack(
                    id = id,
                    title = fullTitle,
                    artist = artist,
                    album = album?.str("title")?.ifBlank { null },
                    durationSec = item["duration"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 },
                    coverUrl = cover,
                    explicit = item["explicit_lyrics"]?.jsonPrimitive?.booleanOrNull == true,
                    isHiRes = false,
                )
            }
        }

        override suspend fun stream(
            trackId: String,
            request: StreamRequest,
            preferDolbyAtmos: Boolean,
        ): LosslessStream? {
            val trackUrl = "https://www.deezer.com/track/$trackId"
            val startedAt = Clock.System.now()
            val ticket = ticket("dzr", trackUrl)
            val ticketAt = Clock.System.now()
            val payload = session.post(
                "/dl/dzr",
                buildJsonObject {
                    put("id", trackId)
                    put("type", "track")
                    put("platform", "deezer")
                    put("url", trackUrl)
                },
                mapOf("X-Zarz-Ticket" to ticket),
            )
            slowBroker("Deezer", trackId, startedAt, ticketAt)

            val body = (payload["data"] as? JsonObject) ?: payload
            if (body.bool("success") == false) {
                TrackLog.w(TAG, "Deezer: /dl/dzr failed for $trackId (${body.str("message")})")
                return null
            }

            val directDownloadable = body.bool("direct_downloadable") ?: payload.bool("direct_downloadable")
            val directUrl = body.str("direct_download_url").ifBlank { payload.str("direct_download_url") }
            val downloadUrl = body.str("download_url").ifBlank { payload.str("download_url") }
            val rawUrl = when {
                directDownloadable == true && directUrl.isNotBlank() -> directUrl
                downloadUrl.isNotBlank() -> downloadUrl
                directUrl.isNotBlank() -> directUrl
                else -> {
                    TrackLog.w(TAG, "Deezer: /dl/dzr returned no URL for $trackId (keys=${body.keys})")
                    return null
                }
            }

            val requiresDecryption = body.bool("requires_client_decryption")
                ?: payload.bool("requires_client_decryption")
                ?: directDownloadable?.not()
                ?: (body.bool("deezer_encrypted") == true || payload.bool("deezer_encrypted") == true)

            val streamUrl = if (requiresDecryption) {
                val mediaTrackId = body.str("deezer_track_id")
                    .ifBlank { payload.str("deezer_track_id") }
                    .ifBlank { MEDIA_ID_REGEX.find(rawUrl)?.groupValues?.getOrNull(1) ?: trackId }
                LosslessStore.deezerProxy?.invoke(rawUrl, mediaTrackId, BROWSER_UA) ?: run {
                    TrackLog.w(TAG, "Deezer: $trackId requires client Blowfish decryption, which is unavailable on this platform")
                    return null
                }
            } else {
                rawUrl
            }

            val sourceFormat = body.str("deezer_source_format")
                .ifBlank { body.str("deezer_format") }
                .ifBlank { payload.str("deezer_source_format") }
                .ifBlank { payload.str("deezer_format") }
                .uppercase()
            val format = when {
                sourceFormat.startsWith("MP3") -> StreamFormat(codec = "mp3", kbps = 320, sampleRateHz = 44_100)
                sourceFormat == "FLAC_24" -> StreamFormat(codec = "flac", bitDepth = 24, sampleRateHz = 96_000)
                else -> StreamFormat(codec = "flac", bitDepth = 16, sampleRateHz = 44_100)
            }
            return LosslessStream(
                url = streamUrl,
                format = format,
                headers = if (requiresDecryption) emptyMap() else mapOf("User-Agent" to BROWSER_UA),
            )
        }
    }

    companion object {
        private const val TAG = "aurabeat"
        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Sent on every broker and catalogue call. Matches what Mornye sends to api.zarz.moe
         * (`Mornye/{AppInfo.version}`, no `v`, no platform); bump with Mornye's releases.
         * Set at build time from LOSSLESS_USER_AGENT (local.properties or the environment).
         */
        const val userAgent: String = LOSSLESS_USER_AGENT

        val all: List<LosslessProvider> get() = listOf(Tidal, Qobuz, AppleMusic, Amazon, Deezer)

        fun byId(id: String): LosslessProvider? = all.firstOrNull { it.id == id }

        private fun JsonObject.str(name: String): String =
            (this[name] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()

        private fun JsonObject.bool(name: String): Boolean? =
            (this[name] as? kotlinx.serialization.json.JsonPrimitive)?.let { p ->
                p.booleanOrNull ?: when (p.contentOrNull?.trim()?.lowercase()) {
                    "true", "1", "yes" -> true
                    "false", "0", "no" -> false
                    else -> null
                }
            }

        /** Names a broker stream that took over [SLOW_BROKER_MS], split into its ticket and download calls. */
        private fun slowBroker(label: String, trackId: String, startedAt: Instant, ticketAt: Instant) {
            val now = Clock.System.now()
            val total = (now - startedAt).inWholeMilliseconds
            if (total < SLOW_BROKER_MS) return
            TrackLog.d(
                TAG,
                "  🐢 $label broker took ${total}ms for $trackId " +
                    "(ticket ${(ticketAt - startedAt).inWholeMilliseconds}ms, link ${(now - ticketAt).inWholeMilliseconds}ms)",
            )
        }

        private const val SLOW_BROKER_MS = 3_000L
        private val DOLBY_CODECS = setOf("eac3-joc", "ec3-joc", "dolby-atmos", "ac4")
        private val AC4_PATTERN = Regex("""\bac[-_]?4\b""", RegexOption.IGNORE_CASE)
        private val EAC3_PATTERN = Regex("""\be[-_]?ac[-_]?3\b|\bec[-_+]?3\b|eac3[_-]?joc""", RegexOption.IGNORE_CASE)
        private val SAMPLE_RATE_ATTR = Regex("""audioSamplingRate\s*=\s*"(\d+)"""", RegexOption.IGNORE_CASE)

        internal fun detectDolbyCodec(text: String): String? = when {
            AC4_PATTERN.containsMatchIn(text) -> "ac4"
            EAC3_PATTERN.containsMatchIn(text) -> "eac3-joc"
            else -> null
        }

        internal fun parseMaxSampleRateHz(manifest: String): Int? =
            SAMPLE_RATE_ATTR.findAll(manifest)
                .mapNotNull { it.groupValues[1].toIntOrNull()?.takeIf { hz -> hz > 0 } }
                .maxOrNull()

        private suspend fun http(
            url: String,
            method: String = "GET",
            headers: Map<String, String> = emptyMap(),
            body: String? = null,
            contentType: String? = null,
        ): Pair<Int, JsonElement?> = withContext(ioDispatcher) {
            val response = NetHttp.execute(
                HttpRequest(
                    url = url,
                    method = method,
                    headers = mapOf("Accept" to "application/json", "User-Agent" to userAgent) + headers,
                    body = body?.encodeToByteArray(),
                    contentType = contentType,
                    callTimeoutMs = 15_000L,
                ),
            )
            response.code to if (response.isSuccessful) runCatching { json.parseToJsonElement(response.text()) }.getOrNull() else null
        }
    }
}

