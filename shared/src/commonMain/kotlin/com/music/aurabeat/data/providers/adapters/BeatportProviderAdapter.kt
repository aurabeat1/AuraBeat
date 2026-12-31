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
import com.music.aurabeat.data.providers.core.ProviderResult
import com.music.aurabeat.data.providers.core.ProviderSourceRef
import com.music.aurabeat.data.providers.core.ProviderTestStatus
import com.music.aurabeat.data.providers.core.ProviderTrack
import com.music.aurabeat.data.providers.core.QualityOption
import com.music.aurabeat.data.sources.lossless.LosslessProvider
import com.music.aurabeat.data.sources.lossless.VerificationRequired
import com.music.aurabeat.data.sources.lossless.ZarzSession
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Clock

/**
 * Beatport provider adapter adapted from Mornye `beatport.sflx` v1.0.4.
 *
 * Uses Beatport's broker-backed `/btp/catalog` and `/dl/btp` endpoints with
 * `signedSession@3` (`beatport@1.0.0`). Strictly rejects quality downgrades
 * and reports `AUTH_REQUIRED` when unverified.
 */
class BeatportProviderAdapter(
    private val session: ZarzSession = ZarzSession("beatport@1.0.0") { LosslessProvider.userAgent },
) : MusicProvider {

    override val descriptor = ProviderDescriptor(
        id = PROVIDER_ID,
        displayName = "Beatport",
        version = "1.0.4",
        origin = "beatport.sflx",
        capabilities = setOf(
            ProviderCapability.METADATA_SEARCH,
            ProviderCapability.TRACK_DETAILS,
            ProviderCapability.ALBUM_DETAILS,
            ProviderCapability.ARTIST_DETAILS,
            ProviderCapability.STREAM_AUDIO,
            ProviderCapability.DOWNLOAD_AUDIO,
            ProviderCapability.LOSSLESS_AUDIO,
            ProviderCapability.REQUIRES_SIGNED_SESSION,
        ),
        supportedFormats = setOf("flac", "aac"),
        supportedPlatforms = setOf("android", "ios", "desktop"),
        requiresAuth = true,
        licensingNotes = "Uses Beatport broker endpoints (/btp/catalog, /dl/btp) with signed session verification.",
        limitations = "Requires active signed-session verification (beatport@1.0.0). Does not fall back silently from FLAC to AAC.",
    )

    private var config = ProviderConfig(providerId = PROVIDER_ID)

    override suspend fun initialize(config: ProviderConfig): ProviderResult<Unit> {
        this.config = config
        session.reload()
        return ProviderResult.Success(Unit)
    }

    override suspend fun dispose() = Unit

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
            else -> ProviderResult.Failure(ProviderError.NotSupported(PROVIDER_ID, "Beatport requires a signed session grant"))
        }
    }

    override suspend fun refreshAuthentication(): ProviderResult<ProviderAuthState> {
        val renewed = runCatching { session.renewNow() }.getOrNull()
        return if (renewed != null) {
            ProviderResult.Success(authState())
        } else {
            ProviderResult.Failure(ProviderError.VerificationRequired(PROVIDER_ID, "Beatport session requires verification"))
        }
    }

    override fun isAuthenticated(): Boolean = session.verified.value

    override fun authState(): ProviderAuthState = ProviderAuthState(
        isAuthenticated = session.verified.value,
        method = "zarz_signed_session",
        expiresAtEpochMs = session.expiresAtMs.value,
        requiresUserAction = !session.verified.value,
        message = if (session.verified.value) "Verified" else "Signed session verification required (beatport@1.0.0)",
    )

    override suspend fun testConnection(): ProviderConnectionResult {
        val started = Clock.System.now().toEpochMilliseconds()
        if (!isAuthenticated()) {
            return ProviderConnectionResult(
                ok = false,
                status = ProviderTestStatus.AUTH_REQUIRED,
                latencyMs = Clock.System.now().toEpochMilliseconds() - started,
                message = "Beatport requires active signed-session verification",
                error = ProviderError.VerificationRequired(PROVIDER_ID, "Verification required"),
            )
        }
        return searchTracks("test", limit = 1).fold(
            onSuccess = {
                ProviderConnectionResult(
                    ok = true,
                    status = ProviderTestStatus.PASS,
                    latencyMs = Clock.System.now().toEpochMilliseconds() - started,
                    message = "Beatport catalog reachable",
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
        if (!isAuthenticated()) {
            return ProviderResult.Failure(ProviderError.VerificationRequired(PROVIDER_ID, "Beatport verification required"))
        }
        val body = buildJsonObject {
            put("action", "search")
            put("q", query.trim())
            put("type", "tracks")
            put("limit", limit.coerceIn(1, 50))
        }
        return callCatalog(body).map { root ->
            root.arr("tracks").orEmpty().ifEmpty { root.arr("results").orEmpty() }
                .mapNotNull { (it as? JsonObject)?.let(::mapTrack) }
        }
    }

    override suspend fun getTrackDetails(trackId: String, requestId: String?): ProviderResult<ProviderTrack> {
        val id = cleanId(trackId) ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid Beatport ID"))
        if (!isAuthenticated()) {
            return ProviderResult.Failure(ProviderError.VerificationRequired(PROVIDER_ID, "Beatport verification required"))
        }
        return callCatalog(buildJsonObject { put("action", "track"); put("id", id) }).fold(
            onSuccess = { root ->
                mapTrack(root.obj("track") ?: root)?.let { ProviderResult.Success(it) }
                    ?: ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid Beatport track response"))
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun getAlbumDetails(albumId: String, requestId: String?): ProviderResult<ProviderAlbum> {
        val id = cleanId(albumId) ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid Beatport album ID"))
        if (!isAuthenticated()) {
            return ProviderResult.Failure(ProviderError.VerificationRequired(PROVIDER_ID, "Beatport verification required"))
        }
        return callCatalog(buildJsonObject { put("action", "release"); put("id", id) }).fold(
            onSuccess = { root ->
                val rel = root.obj("release") ?: root
                val tracks = rel.arr("tracks").orEmpty().mapNotNull { (it as? JsonObject)?.let(::mapTrack) }
                ProviderResult.Success(
                    ProviderAlbum(
                        providerId = PROVIDER_ID,
                        providerAlbumId = id,
                        title = rel.str("name").orEmpty(),
                        artists = rel.arr("artists").orEmpty().mapNotNull { (it as? JsonObject)?.str("name") },
                        artworkUrl = rel.str("cover"),
                        releaseDate = rel.str("release_date"),
                        totalTracks = rel.int("total_tracks") ?: tracks.size,
                        upc = rel.str("upc"),
                        label = rel.str("label"),
                        explicit = rel.bool("explicit"),
                        tracks = tracks,
                    ),
                )
            },
            onFailure = { ProviderResult.Failure(it) },
        )
    }

    override suspend fun getArtistDetails(artistId: String, requestId: String?): ProviderResult<ProviderArtist> {
        val id = cleanId(artistId) ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid Beatport artist ID"))
        if (!isAuthenticated()) {
            return ProviderResult.Failure(ProviderError.VerificationRequired(PROVIDER_ID, "Beatport verification required"))
        }
        return callCatalog(buildJsonObject { put("action", "artist"); put("id", id) }).fold(
            onSuccess = { root ->
                val a = root.obj("artist") ?: root
                ProviderResult.Success(
                    ProviderArtist(
                        providerId = PROVIDER_ID,
                        providerArtistId = id,
                        name = a.str("name").orEmpty(),
                        imageUrl = a.str("image"),
                        description = a.str("description"),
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
        val id = cleanId(trackId) ?: return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Invalid Beatport ID"))
        if (!isAuthenticated()) {
            return ProviderResult.Failure(ProviderError.VerificationRequired(PROVIDER_ID, "Beatport verification required"))
        }
        val quality = if (requestedQuality == AudioQualityTier.LOSSLESS || requestedQuality == AudioQualityTier.HI_RES_LOSSLESS) {
            "lossless"
        } else {
            "high"
        }
        return try {
            val ticketObj = session.post(
                "/tickets",
                buildJsonObject {
                    put("capability", "download_ticket")
                    put("provider", "btp")
                    put("resource_hash", ZarzSession.sha256Hex("btp:track:$id"))
                },
            )
            val ticketId = ticketObj.str("ticket_id").orEmpty()
            if (ticketId.isBlank()) {
                return ProviderResult.Failure(ProviderError.Unauthorized(PROVIDER_ID, "Beatport ticket missing"))
            }
            val result = session.post(
                "/dl/btp",
                buildJsonObject {
                    put("id", id)
                    put("quality", quality)
                    put("allow_fallback", false)
                },
                mapOf("X-Zarz-Ticket" to ticketId),
            )
            val url = result.str("download_url")
                ?: return ProviderResult.Failure(ProviderError.NotFound(PROVIDER_ID, "No Beatport media URL returned"))
            val audio = result.obj("audio")
            val codec = audio?.str("codec") ?: if (quality == "lossless") "flac" else "aac"
            val expectedCodec = if (quality == "lossless") "flac" else "aac"
            if (codec != expectedCodec) {
                return ProviderResult.Failure(
                    ProviderError.UnsupportedFormat(PROVIDER_ID, "Unexpected Beatport codec '$codec' for requested '$quality'", codec),
                )
            }
            ProviderResult.Success(
                PlaybackSource(
                    providerId = PROVIDER_ID,
                    providerTrackId = id,
                    streamUrl = url,
                    codec = codec,
                    container = if (codec == "flac") "flac" else "m4a",
                    mimeType = if (codec == "flac") "audio/flac" else "audio/mp4",
                    bitDepth = audio?.int("bit_depth"),
                    sampleRateHz = audio?.int("sample_rate"),
                    qualityTier = if (codec == "flac") AudioQualityTier.LOSSLESS else AudioQualityTier.HIGH,
                    requiredHeaders = mapOf("User-Agent" to LosslessProvider.userAgent),
                ),
            )
        } catch (e: VerificationRequired) {
            ProviderResult.Failure(ProviderError.VerificationRequired(PROVIDER_ID, "Beatport verification required", e.url))
        } catch (t: Throwable) {
            ProviderResult.Failure(ProviderError.fromThrowable(PROVIDER_ID, t))
        }
    }

    override fun getPlaybackCapabilities(): PlaybackCapabilities = PlaybackCapabilities(
        canStream = true,
        canDownload = true,
        supportedCodecs = setOf("flac", "aac"),
        supportedContainers = setOf("flac", "m4a"),
        requiresActiveAuth = true,
        notes = "Requires verified signed session (beatport@1.0.0). No silent downgrade from FLAC to AAC.",
    )

    override fun getAvailableQualities(): List<QualityOption> = listOf(
        QualityOption("LOSSLESS", "FLAC Lossless", "Original lossless audio", AudioQualityTier.LOSSLESS, "flac"),
        QualityOption("HIGH", "AAC 256 kbps", "Original AAC in M4A", AudioQualityTier.HIGH, "aac", 256),
    )

    private suspend fun callCatalog(body: JsonObject): ProviderResult<JsonObject> = try {
        ProviderResult.Success(session.post("/btp/catalog", body))
    } catch (e: VerificationRequired) {
        ProviderResult.Failure(ProviderError.VerificationRequired(PROVIDER_ID, "Beatport verification required", e.url))
    } catch (t: Throwable) {
        ProviderResult.Failure(ProviderError.fromThrowable(PROVIDER_ID, t))
    }

    private fun mapTrack(t: JsonObject): ProviderTrack? {
        val rawId = t.str("id") ?: return null
        val id = cleanId(rawId) ?: return null
        val baseTitle = t.str("title") ?: t.str("name") ?: return null
        val mix = t.str("mix_name")
        val title = if (!mix.isNullOrBlank() && mix.lowercase() !in baseTitle.lowercase()) "$baseTitle ($mix)" else baseTitle
        val artists = t.arr("artists").orEmpty().mapNotNull { (it as? JsonObject)?.str("name") }
        return ProviderTrack(
            internalId = "$PROVIDER_ID:$id",
            providerId = PROVIDER_ID,
            providerTrackId = id,
            title = title,
            artists = artists.ifEmpty { listOf("Unknown Artist") },
            album = t.str("album"),
            albumId = t.str("album_id"),
            durationMs = t.long("duration_ms"),
            artworkUrl = t.str("cover"),
            isrc = t.str("isrc"),
            upc = t.str("upc"),
            explicit = t.bool("explicit"),
            releaseDate = t.str("release_date"),
            trackNumber = t.int("track_number"),
            versionTag = mix,
            genre = t.str("genre"),
            qualityTier = AudioQualityTier.LOSSLESS,
            isPlayable = isAuthenticated(),
            availableSources = listOf(ProviderSourceRef(PROVIDER_ID, id, isrc = t.str("isrc"), externalUrl = t.str("url"))),
        )
    }

    companion object {
        const val PROVIDER_ID = "beatport"

        internal fun cleanId(raw: String): String? {
            val id = raw.trim().removePrefix("beatport:")
            return id.takeIf { Regex("""^[1-9]\d{0,14}$""").matches(it) }
        }
    }
}
