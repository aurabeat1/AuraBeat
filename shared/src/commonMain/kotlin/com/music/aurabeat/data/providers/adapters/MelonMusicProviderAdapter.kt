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
 * Melon Music metadata-only adapter ported from Mornye `melon-music.sflx` v2.0.7.
 * Uses `ksoup` (KMP HTML parser already shipped in `shared`).
 */
class MelonMusicProviderAdapter(
    private val http: ProviderHttpClient = ProviderHttpClient(),
) : MusicProvider {

    override val descriptor = ProviderDescriptor(
        id = PROVIDER_ID,
        displayName = "Melon Music",
        version = "2.0.7",
        origin = "melon-music.sflx",
        capabilities = setOf(
            ProviderCapability.METADATA_SEARCH,
            ProviderCapability.TRACK_DETAILS,
            ProviderCapability.HOME_FEED,
        ),
        supportedFormats = emptySet(),
        supportedPlatforms = setOf("android", "ios", "desktop"),
        requiresAuth = false,
        licensingNotes = "Public Melon web metadata only.",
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
                    message = "Melon Music metadata reachable",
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
        val url = "$BASE_URL/search/song/index.htm?q=${q.encodeURLParameter()}"
        return http.getText(PROVIDER_ID, url, headers = defaultHeaders(), requestId = requestId).fold(
            onSuccess = { html -> ProviderResult.Success(parseSearchHtml(html, limit)) },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun getTrackDetails(trackId: String, requestId: String?): ProviderResult<ProviderTrack> {
        val id = trackId.trim()
        if (!id.all(Char::isDigit) || id.isEmpty()) {
            return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid Melon song ID"))
        }
        return http.getText(PROVIDER_ID, "$BASE_URL/song/detail.htm?songId=$id", headers = defaultHeaders(), requestId = requestId).fold(
            onSuccess = { html ->
                val doc = Ksoup.parse(html)
                val title = doc.selectFirst(".song_name")?.text()?.replace("곡명", "")?.trim()
                    ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim().orEmpty()
                if (title.isEmpty()) {
                    return ProviderResult.Failure(ProviderError.NotFound(PROVIDER_ID, "Melon song not found: $id"))
                }
                val artist = doc.selectFirst(".artist a, .artist_name")?.text()?.trim().orEmpty().ifBlank { "Unknown Artist" }
                val cover = doc.selectFirst(".image_typeAll img, meta[property=og:image]")
                    ?.let { if (it.tagName() == "meta") it.attr("content") else it.attr("src") }
                ProviderResult.Success(
                    ProviderTrack(
                        internalId = "$PROVIDER_ID:$id",
                        providerId = PROVIDER_ID,
                        providerTrackId = id,
                        title = title,
                        artists = listOf(artist),
                        artworkUrl = cover,
                        isPlayable = false,
                        availableSources = listOf(ProviderSourceRef(PROVIDER_ID, id, externalUrl = "$BASE_URL/song/detail.htm?songId=$id")),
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
        ProviderError.NotSupported(PROVIDER_ID, "Melon Music is a metadata-only provider"),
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
        const val PROVIDER_ID = "melon-music"
        private const val BASE_URL = "https://www.melon.com"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

        internal fun parseSearchHtml(html: String, limit: Int): List<ProviderTrack> {
            val doc = Ksoup.parse(html)
            val rows = doc.select("table tbody tr")
            val out = mutableListOf<ProviderTrack>()
            for (row in rows) {
                if (out.size >= limit) break
                val id = row.selectFirst("input[name=input_check]")?.attr("value")?.trim()
                    ?: Regex("""goSongDetail\(['"]?(\d+)""").find(row.html())?.groupValues?.get(1)
                    ?: continue
                val title = row.selectFirst("a.fc_gray, .ellipsis.rank01 a, .ellipsis a.btn_icon_detail")
                    ?.text()?.trim()
                    ?: row.selectFirst("a[href*='goSongDetail']")?.attr("title")?.trim().orEmpty()
                if (title.isEmpty()) continue
                val artists = row.select("div#artistName a, .rank02 a").map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
                val album = row.selectFirst("a[href*='goAlbumDetail']")?.text()?.trim()
                out += ProviderTrack(
                    internalId = "$PROVIDER_ID:$id",
                    providerId = PROVIDER_ID,
                    providerTrackId = id,
                    title = title,
                    artists = artists.ifEmpty { listOf("Unknown Artist") },
                    album = album,
                    qualityTier = AudioQualityTier.UNKNOWN,
                    isPlayable = false,
                    availableSources = listOf(ProviderSourceRef(PROVIDER_ID, id, externalUrl = "$BASE_URL/song/detail.htm?songId=$id")),
                )
            }
            return out
        }
    }
}
