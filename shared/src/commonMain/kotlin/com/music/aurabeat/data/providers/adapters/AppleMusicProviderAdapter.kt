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
import com.music.aurabeat.data.providers.core.ProviderAuthState
import com.music.aurabeat.data.providers.core.ProviderCapability
import com.music.aurabeat.data.providers.core.ProviderConfig
import com.music.aurabeat.data.providers.core.ProviderConnectionResult
import com.music.aurabeat.data.providers.core.ProviderCredentials
import com.music.aurabeat.data.providers.core.ProviderDescriptor
import com.music.aurabeat.data.providers.core.ProviderError
import com.music.aurabeat.data.providers.core.ProviderHttpClient
import com.music.aurabeat.data.providers.core.ProviderResult
import com.music.aurabeat.data.providers.core.ProviderSourceRef
import com.music.aurabeat.data.providers.core.ProviderTestStatus
import com.music.aurabeat.data.providers.core.ProviderTrack
import com.music.aurabeat.data.providers.core.QualityOption
import com.music.aurabeat.data.sources.lossless.LosslessProvider
import com.music.aurabeat.data.sources.lossless.VerificationRequired
import com.music.aurabeat.data.sources.lossless.ZarzSession
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
    private val session: ZarzSession = ZarzSession("apple-music@1.5.2") { LosslessProvider.userAgent },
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
            ProviderCapability.STREAM_AUDIO,
            ProviderCapability.LOSSLESS_AUDIO,
            ProviderCapability.DOLBY_ATMOS,
            ProviderCapability.LYRICS,
            ProviderCapability.REQUIRES_SIGNED_SESSION,
        ),
        supportedFormats = setOf("alac", "aac", "eac3-joc"),
        supportedPlatforms = setOf("android", "ios", "desktop"),
        requiresAuth = false,
        licensingNotes = "Public iTunes Search/Lookup API for catalog. Full ALAC/AAC/Atmos streams use verified ZarzSession (apple-music@1.5.2).",
        limitations = "Without active signed-session verification, only 30s AAC previews are available (never labelled full-track).",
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
            else -> ProviderResult.Failure(
                ProviderError.NotSupported(PROVIDER_ID, "Apple Music requires a signed session grant"),
            )
        }
    }

    override suspend fun refreshAuthentication(): ProviderResult<ProviderAuthState> {
        val renewed = runCatching { session.renewNow() }.getOrNull()
        return if (renewed != null) {
            ProviderResult.Success(authState())
        } else {
            ProviderResult.Failure(ProviderError.VerificationRequired(PROVIDER_ID, "Apple Music session requires verification"))
        }
    }

    override fun isAuthenticated(): Boolean = session.verified.value

    override fun authState(): ProviderAuthState = ProviderAuthState(
        isAuthenticated = session.verified.value,
        method = "zarz_signed_session",
        expiresAtEpochMs = session.expiresAtMs.value,
        requiresUserAction = !session.verified.value,
        message = if (session.verified.value) "Verified (apple-music@1.5.2)" else "Signed session verification required",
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
        // Verified ZarzSession -> authorized /dl/app/download stream (ALAC direct or AAC/Atmos job).
        if (requestedQuality != AudioQualityTier.PREVIEW && session.verified.value) {
            return resolveZarzStream(trackId, requestedQuality)
        }
        // Only return preview when explicitly asked for preview; full ALAC/AAC requires verification.
        if (requestedQuality != AudioQualityTier.PREVIEW && config.baseUrl.isBlank()) {
            return ProviderResult.Failure(
                ProviderError.VerificationRequired(
                    PROVIDER_ID,
                    "Full Apple Music playback requires signed session verification (apple-music@1.5.2)",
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

    private suspend fun resolveZarzStream(
        trackId: String,
        requestedQuality: AudioQualityTier,
    ): ProviderResult<PlaybackSource> = try {
        val storefront = config.countryCode.ifBlank { "us" }.lowercase()
        val trackUrl = lookupTrackViewUrl(trackId) ?: "https://music.apple.com/$storefront/song/$trackId"
        val codec = when (requestedQuality) {
            AudioQualityTier.DOLBY_ATMOS, AudioQualityTier.SPATIAL_AUDIO -> "atmos"
            AudioQualityTier.HI_RES_LOSSLESS, AudioQualityTier.LOSSLESS -> "alac"
            else -> "aac"
        }
        val ticket = session.post(
            "/tickets",
            buildJsonObject {
                put("capability", "download_ticket")
                put("provider", "app")
                put("resource_hash", ZarzSession.sha256Hex("apple:track:${trackUrl.lowercase()}"))
            },
        ).str("ticket_id").orEmpty()
        if (ticket.isBlank()) {
            return ProviderResult.Failure(ProviderError.Unauthorized(PROVIDER_ID, "Apple Music ticket missing"))
        }
        val result = session.post(
            "/dl/app/download",
            buildJsonObject {
                put("url", trackUrl)
                put("codec", codec)
            },
            mapOf("X-Zarz-Ticket" to ticket),
        )
        val directUrl = result.str("download_url")
        val finalUrl = if (!directUrl.isNullOrBlank()) {
            directUrl
        } else {
            val jobId = result.str("job_id")
                ?: return ProviderResult.Failure(ProviderError.NotFound(PROVIDER_ID, "Apple Music returned neither stream nor job_id"))
            pollAppleJob(jobId)
                ?: return ProviderResult.Failure(ProviderError.Timeout(PROVIDER_ID, "Apple Music stream job timed out"))
        }
        val actualCodec = if (codec == "atmos") "eac3-joc" else codec
        val tier = when (actualCodec) {
            "alac" -> AudioQualityTier.LOSSLESS
            "eac3-joc" -> AudioQualityTier.DOLBY_ATMOS
            else -> AudioQualityTier.HIGH
        }
        ProviderResult.Success(
            PlaybackSource(
                providerId = PROVIDER_ID,
                providerTrackId = trackId,
                streamUrl = finalUrl,
                codec = actualCodec,
                container = "m4a",
                mimeType = if (actualCodec == "eac3-joc") "audio/eac3-joc" else "audio/mp4",
                qualityTier = tier,
                requiredHeaders = mapOf("User-Agent" to LosslessProvider.userAgent),
            ),
        )
    } catch (e: VerificationRequired) {
        ProviderResult.Failure(ProviderError.VerificationRequired(PROVIDER_ID, "Apple Music verification required", e.url))
    } catch (t: Throwable) {
        ProviderResult.Failure(ProviderError.fromThrowable(PROVIDER_ID, t))
    }

    private suspend fun lookupTrackViewUrl(trackId: String): String? {
        val body = http.getText(PROVIDER_ID, "$ITUNES_LOOKUP?id=${trackId.encodeURLParameter()}&entity=song", headers = defaultHeaders())
            .getOrNull() ?: return null
        val obj = AdapterJson.parseObject(body)?.arr("results")?.firstOrNull() as? JsonObject ?: return null
        return obj.str("trackViewUrl")?.takeIf { it.startsWith("https://music.apple.com/") }
    }

    private suspend fun pollAppleJob(jobId: String): String? {
        repeat(30) {
            val status = session.get("/dl/app/status/${jobId.encodeURLParameter()}")
            when (status.str("status")) {
                "completed" -> return status.str("download_url")
                "failed" -> return null
            }
            val waitMs = (status.long("poll_after_ms") ?: 1_500L).coerceIn(1_000L, 5_000L)
            delay(waitMs)
        }
        return null
    }

    override fun getPlaybackCapabilities(): PlaybackCapabilities = PlaybackCapabilities(
        canStream = true,
        canDownload = false,
        previewOnly = !session.verified.value && config.baseUrl.isBlank(),
        supportedCodecs = setOf("alac", "aac", "eac3-joc"),
        supportedContainers = setOf("m4a"),
        supportsDolbyAtmos = true,
        requiresActiveAuth = true,
        notes = "Public iTunes catalog provides metadata. Full ALAC/AAC/Atmos playback uses verified ZarzSession (apple-music@1.5.2).",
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
