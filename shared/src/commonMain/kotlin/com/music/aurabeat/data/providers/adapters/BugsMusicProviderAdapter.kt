package com.music.aurabeat.data.providers.adapters

import com.fleeksoft.ksoup.Ksoup
import com.music.aurabeat.data.providers.core.AudioQualityTier
import com.music.aurabeat.data.providers.core.MusicProvider
import com.music.aurabeat.data.providers.core.PlaybackCapabilities
import com.music.aurabeat.data.providers.core.PlaybackSource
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
import io.ktor.http.encodeURLParameter
import kotlin.time.Clock

/**
 * Bugs Music metadata-only adapter ported from Mornye `bugs-music.sflx` v2.0.7.
 * Uses `ksoup` (KMP HTML parser already shipped in `shared`).
 */
class BugsMusicProviderAdapter(
    private val http: ProviderHttpClient = ProviderHttpClient(),
) : MusicProvider {

    override val descriptor = ProviderDescriptor(
        id = PROVIDER_ID,
        displayName = "Bugs Music",
        version = "2.0.7",
        origin = "bugs-music.sflx",
        capabilities = setOf(
            ProviderCapability.METADATA_SEARCH,
            ProviderCapability.TRACK_DETAILS,
            ProviderCapability.HOME_FEED,
        ),
        supportedFormats = emptySet(),
        supportedPlatforms = setOf("android", "ios", "desktop"),
        requiresAuth = false,
        licensingNotes = "Public Bugs Music web metadata only.",
        limitations = "Metadata-only provider (no streaming or downloads).",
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
        return http.getText(PROVIDER_ID, BASE_URL, headers = defaultHeaders()).fold(
            onSuccess = {
                ProviderConnectionResult(
                    ok = true,
                    status = ProviderTestStatus.PASS,
                    latencyMs = Clock.System.now().toEpochMilliseconds() - started,
                    message = "Bugs Music metadata reachable",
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

    override suspend fun searchTracks(query: String, limit: Int, requestId: String?): ProviderResult<List<ProviderTrack>> {
        val q = query.trim()
        if (q.isEmpty()) return ProviderResult.Success(emptyList())
        val url = "$BASE_URL/search/track?q=${q.encodeURLParameter()}"
        return http.getText(PROVIDER_ID, url, headers = defaultHeaders(), requestId = requestId).fold(
            onSuccess = { html -> ProviderResult.Success(parseSearchHtml(html, limit)) },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun getTrackDetails(trackId: String, requestId: String?): ProviderResult<ProviderTrack> {
        val id = trackId.trim()
        if (!id.all(Char::isDigit) || id.isEmpty()) {
            return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid Bugs track ID"))
        }
        return http.getText(PROVIDER_ID, "$BASE_URL/track/$id", headers = defaultHeaders(), requestId = requestId).fold(
            onSuccess = { html ->
                val doc = Ksoup.parse(html)
                val title = doc.selectFirst("header.sectionPadding h1, meta[property=og:title]")
                    ?.let { if (it.tagName() == "meta") it.attr("content") else it.text() }
                    ?.trim().orEmpty()
                if (title.isEmpty()) {
                    return ProviderResult.Failure(ProviderError.NotFound(PROVIDER_ID, "Bugs track not found: $id"))
                }
                val artist = doc.selectFirst("a[href*='/artist/']")?.text()?.trim().orEmpty().ifBlank { "Unknown Artist" }
                val album = doc.selectFirst("a[href*='/album/']")?.text()?.trim()
                val cover = doc.selectFirst("meta[property=og:image]")?.attr("content")?.let(::upgradeCover)
                ProviderResult.Success(
                    ProviderTrack(
                        internalId = "$PROVIDER_ID:$id",
                        providerId = PROVIDER_ID,
                        providerTrackId = id,
                        title = title,
                        artists = listOf(artist),
                        album = album,
                        artworkUrl = cover,
                        isPlayable = false,
                        availableSources = listOf(ProviderSourceRef(PROVIDER_ID, id, externalUrl = "$BASE_URL/track/$id")),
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
    ): ProviderResult<PlaybackSource> = ProviderResult.Failure(
        ProviderError.NotSupported(PROVIDER_ID, "Bugs Music is a metadata-only provider"),
    )

    override fun getPlaybackCapabilities(): PlaybackCapabilities = PlaybackCapabilities(
        canStream = false,
        canDownload = false,
        notes = "Metadata-only Korean music catalogue provider.",
    )

    override fun cancelRequest(requestId: String): Boolean = http.cancelRequest(requestId)

    private fun defaultHeaders(): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "text/html,application/xhtml+xml",
        "Accept-Language" to "ko-KR,ko;q=0.9,en;q=0.8",
    )

    companion object {
        const val PROVIDER_ID = "bugs-music"
        private const val BASE_URL = "https://music.bugs.co.kr"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

        internal fun parseSearchHtml(html: String, limit: Int): List<ProviderTrack> {
            val doc = Ksoup.parse(html)
            val rows = doc.select("table.trackList tbody tr[trackid], tr[data-track-id]")
            val out = mutableListOf<ProviderTrack>()
            for (row in rows) {
                if (out.size >= limit) break
                val id = row.attr("trackid").ifBlank { row.attr("data-track-id") }.trim()
                if (id.isEmpty()) continue
                val title = row.selectFirst("p.title a, .title a")?.text()?.trim().orEmpty()
                if (title.isEmpty()) continue
                val artists = row.select("p.artist a, .artist a").map { it.text().trim() }.filter { it.isNotBlank() }
                val album = row.selectFirst("a.album")?.text()?.trim()
                val cover = row.selectFirst("a.thumbnail img")?.attr("src")?.let(::upgradeCover)
                out += ProviderTrack(
                    internalId = "$PROVIDER_ID:$id",
                    providerId = PROVIDER_ID,
                    providerTrackId = id,
                    title = title,
                    artists = artists.ifEmpty { listOf("Unknown Artist") },
                    album = album,
                    artworkUrl = cover,
                    qualityTier = AudioQualityTier.UNKNOWN,
                    isPlayable = false,
                    availableSources = listOf(ProviderSourceRef(PROVIDER_ID, id, externalUrl = "$BASE_URL/track/$id")),
                )
            }
            return out
        }

        private fun upgradeCover(url: String): String =
            url.replace(Regex("""/album/images/(?:50|60|100|130|148|170|200|500)/""", RegexOption.IGNORE_CASE), "/album/images/1000/")
    }
}
