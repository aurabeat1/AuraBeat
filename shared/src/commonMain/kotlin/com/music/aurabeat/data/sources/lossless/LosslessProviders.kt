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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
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
data class LosslessStream(val url: String, val format: StreamFormat, val transport: String? = null)

/**
 * The built-in Tidal and Qobuz sources: catalogue search against each service's own public web
 * API, streams through the broker the SpotiFLAC extensions use — see [ZarzSession]. Logic ported
 * from SpotiFLAC-Extension `tidal-web` and `qobuz-web` (LGPL-3.0).
 */
sealed class LosslessProvider(val id: String, val label: String, appVersion: String) {
    val session = ZarzSession(appVersion) { userAgent }

    abstract suspend fun search(query: String, limit: Int): List<LosslessTrack>

    /** Null when the provider has no lossless copy; throws [VerificationRequired] when unverified. */
    abstract suspend fun stream(trackId: String, request: StreamRequest = StreamRequest.Lossless): LosslessStream?

    /** One-use ticket the broker wants before a stream call, bound to the track being asked for. */
    protected suspend fun ticket(provider: String, resource: String): String {
        val payload = session.post(
            "/tickets",
            buildJsonObject {
                put("capability", "download_ticket")
                put("provider", provider)
                put("resource_hash", ZarzSession.sha256Hex("$provider:track:${resource.lowercase()}"))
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

        // LOSSLESS (16/44.1), HI_RES (up to 24/192), or DOLBY_ATMOS (E-AC-3 JOC / AC-4, falling back to HI_RES).
        // The broker answers with a plain FLAC/E-AC-3 URL or, more often now, a DASH manifest of segments,
        // which is saved where the player can open it.
        override suspend fun stream(trackId: String, request: StreamRequest): LosslessStream? {
            if (request is StreamRequest.DolbyAtmos && SourceRegistry.host.playsDolbyAtmos) {
                val atmos = runCatching { fetchStream(trackId, "DOLBY_ATMOS") }
                    .onFailure {
                        if (it is VerificationRequired) throw it
                        TrackLog.w(TAG, "Tidal: DOLBY_ATMOS request failed for $trackId (${it.message}); falling back to HI_RES")
                    }
                    .getOrNull()
                if (atmos != null && atmos.format.isDolbyAtmos) return atmos
                if (atmos != null) {
                    TrackLog.w(
                        TAG,
                        "Tidal: DOLBY_ATMOS for $trackId returned ${atmos.format.summary} (not Atmos — broker may not serve Atmos for this track ID); falling back to HI_RES",
                    )
                }
            }
            val quality = when (request) {
                is StreamRequest.DolbyAtmos,
                is StreamRequest.HiRes,
                is StreamRequest.Lossless,
                is StreamRequest.Best,
                -> "HI_RES"
                is StreamRequest.Capped -> if (request.maxKbps >= 1411) "LOSSLESS" else "HIGH"
            }
            return fetchStream(trackId, quality)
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
                val format = baseFormat.copy(
                    codec = manifestCodec,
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

        override suspend fun stream(trackId: String, request: StreamRequest): LosslessStream? {
            val trackUrl = "https://open.qobuz.com/track/$trackId"
            val startedAt = Clock.System.now()
            // The broker hashes the ticket on `url`, not the id — see qobuz-web's fetchProviderDownloadInfo.
            val ticket = ticket("qbz", trackUrl)
            val ticketAt = Clock.System.now()
            // Qobuz serves stereo FLAC up to 24-bit/192 kHz (no Dolby Atmos), so Dolby requests get hi-res-max too.
            val quality = when (request) {
                is StreamRequest.DolbyAtmos,
                is StreamRequest.HiRes,
                is StreamRequest.Lossless,
                is StreamRequest.Best,
                -> "hi-res-max"
                is StreamRequest.Capped -> if (request.maxKbps >= 1411) "hi-res-max" else "lossless"
            }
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
            slowBroker("Qobuz", trackId, startedAt, ticketAt)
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

    companion object {
        private const val TAG = "aurabeat"
        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Sent on every broker and catalogue call. Matches what Mornye sends to api.zarz.moe
         * (`Mornye/{AppInfo.version}`, no `v`, no platform); bump with Mornye's releases.
         * Set at build time from LOSSLESS_USER_AGENT (local.properties or the environment).
         */
        const val userAgent: String = LOSSLESS_USER_AGENT

        val all: List<LosslessProvider> get() = listOf(Tidal, Qobuz)

        fun byId(id: String): LosslessProvider? = all.firstOrNull { it.id == id }

        private fun JsonObject.str(name: String): String =
            (this[name] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()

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

        internal fun detectDolbyCodec(text: String): String? = when {
            AC4_PATTERN.containsMatchIn(text) -> "ac4"
            EAC3_PATTERN.containsMatchIn(text) -> "eac3-joc"
            else -> null
        }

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

