package com.music.aurabeat.desktop

import com.music.aurabeat.data.model.Song
import com.music.aurabeat.data.providers.adapters.AmazonMusicProviderAdapter
import com.music.aurabeat.data.providers.adapters.AppleMusicProviderAdapter
import com.music.aurabeat.data.providers.adapters.BeatportProviderAdapter
import com.music.aurabeat.data.providers.adapters.BugsMusicProviderAdapter
import com.music.aurabeat.data.providers.adapters.DeezerProviderAdapter
import com.music.aurabeat.data.providers.adapters.GenieMusicProviderAdapter
import com.music.aurabeat.data.providers.adapters.JellyfinProviderAdapter
import com.music.aurabeat.data.providers.adapters.MelonMusicProviderAdapter
import com.music.aurabeat.data.providers.adapters.SoundCloudProviderAdapter
import com.music.aurabeat.data.providers.adapters.SpotifyWebProviderAdapter
import com.music.aurabeat.data.providers.authentication.ProviderAuthStore
import com.music.aurabeat.data.providers.core.AudioQualityTier
import com.music.aurabeat.data.providers.core.MusicProvider
import com.music.aurabeat.data.providers.core.ProviderConfig
import com.music.aurabeat.data.providers.core.ProviderCredentials
import com.music.aurabeat.data.providers.core.ProviderResult
import com.music.aurabeat.data.providers.matching.UnifiedTrackMatcher
import com.music.aurabeat.data.providers.streaming.AudioFormatInspector
import com.music.aurabeat.data.sources.lossless.LosslessProvider
import com.music.aurabeat.data.sources.lossless.ZarzSession
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Connects AuraBeat's shared unified KMP providers (`data/providers/`) to
 * Desktop's existing [DesktopSourceRegistry], Search Addons tab, Sources list,
 * and [DesktopAudioEngine] playback — without changing `DesktopSourceKind`
 * (keeping 100% parity with Android) and without redesigning the UI.
 */
internal object DesktopUnifiedProviders {

    const val ID_PREFIX = "__unified_"
    const val TRACK_PREFIX = "unified:"

    const val SOUNDCLOUD_ID = "__unified_soundcloud__"
    const val JELLYFIN_ID = "__unified_jellyfin__"
    const val APPLE_MUSIC_ID = "__unified_apple_music__"
    const val DEEZER_ID = "__unified_deezer__"
    const val SPOTIFY_ID = "__unified_spotify__"
    const val AMAZON_ID = "__unified_amazon__"
    const val BEATPORT_ID = "__unified_beatport__"
    const val BUGS_ID = "__unified_bugs__"
    const val MELON_ID = "__unified_melon__"
    const val GENIE_ID = "__unified_genie__"

    data class TrackRef(val providerId: String, val trackId: String)

    private val mutex = Mutex()
    private val instances = LinkedHashMap<String, Pair<DesktopSourceConfig, MusicProvider>>()
    val beatportSession: ZarzSession by lazy { ZarzSession("beatport@1.0.0") { LosslessProvider.userAgent } }
    val amazonSession: ZarzSession by lazy { ZarzSession("amzn@2.3.12") { LosslessProvider.userAgent } }
    val appleMusicSession: ZarzSession by lazy { ZarzSession("apple-music@1.5.2") { LosslessProvider.userAgent } }
    val deezerSession: ZarzSession by lazy { ZarzSession("deezer@1.3.5") { LosslessProvider.userAgent } }
    private val desktopAuthStore: ProviderAuthStore by lazy {
        val persistence = DesktopPersistence()
        ProviderAuthStore(
            readBacking = { key -> persistence.string("unified_auth_$key").takeIf(String::isNotBlank) },
            writeBacking = { key, value -> persistence.saveString("unified_auth_$key", value.orEmpty()) },
        )
    }

    fun isUnifiedId(id: String): Boolean = id.startsWith(ID_PREFIX)

    fun isUnifiedConfig(config: DesktopSourceConfig): Boolean = isUnifiedId(config.id)

    fun providerIdFor(configId: String): String? = when (configId) {
        SOUNDCLOUD_ID -> SoundCloudProviderAdapter.PROVIDER_ID
        JELLYFIN_ID -> JellyfinProviderAdapter.PROVIDER_ID
        APPLE_MUSIC_ID -> AppleMusicProviderAdapter.PROVIDER_ID
        DEEZER_ID -> DeezerProviderAdapter.PROVIDER_ID
        SPOTIFY_ID -> SpotifyWebProviderAdapter.PROVIDER_ID
        AMAZON_ID -> AmazonMusicProviderAdapter.PROVIDER_ID
        BEATPORT_ID -> BeatportProviderAdapter.PROVIDER_ID
        BUGS_ID -> BugsMusicProviderAdapter.PROVIDER_ID
        MELON_ID -> MelonMusicProviderAdapter.PROVIDER_ID
        GENIE_ID -> GenieMusicProviderAdapter.PROVIDER_ID
        else -> null
    }

    /** Whether this unified provider uses the same ZarzSession browser check as Tidal and Qobuz. */
    fun isZarzBacked(config: DesktopSourceConfig): Boolean =
        config.id == BEATPORT_ID ||
            config.id == AMAZON_ID ||
            config.id == APPLE_MUSIC_ID ||
            config.id == DEEZER_ID

    fun sessionFor(configId: String): ZarzSession? = when (configId) {
        BEATPORT_ID -> beatportSession
        AMAZON_ID -> amazonSession
        APPLE_MUSIC_ID -> appleMusicSession
        DEEZER_ID -> deezerSession
        else -> null
    }

    suspend fun verify(config: DesktopSourceConfig) {
        val session = sessionFor(config.id) ?: error("${config.displayName} does not use browser verification")
        DesktopLossless.verifySession(config.displayName, session)
    }

    fun reloadSessions() {
        beatportSession.reload()
        amazonSession.reload()
        appleMusicSession.reload()
        deezerSession.reload()
    }

    /** Whether this unified provider can return playable full-length audio streams. */
    fun isPlayable(config: DesktopSourceConfig): Boolean = when (config.id) {
        SOUNDCLOUD_ID -> true
        JELLYFIN_ID -> config.baseUrl.isNotBlank() && config.apiKey.isNotBlank()
        BEATPORT_ID -> beatportSession.verified.value
        APPLE_MUSIC_ID -> appleMusicSession.verified.value
        else -> false
    }

    /** Lossy playable providers are allowed on both HIGH and LOSSLESS quality rungs. */
    fun isLossyPlayable(config: DesktopSourceConfig): Boolean = config.id == SOUNDCLOUD_ID

    /** True for server-backed unified providers whose URL/API key can be edited in the existing editor. */
    fun needsUserServerConfig(config: DesktopSourceConfig): Boolean = config.id == JELLYFIN_ID

    /** Truthful capability subtitle shown in the existing Sources row when no live status is set. */
    fun subtitleFor(config: DesktopSourceConfig): String = when (config.id) {
        SOUNDCLOUD_ID -> "Direct streams (AAC/Opus/MP3) · click to test playback"
        JELLYFIN_ID -> if (config.baseUrl.isBlank()) "Setup required · click to configure server" else "Self-hosted server · Original/FLAC/MP3"
        APPLE_MUSIC_ID -> if (appleMusicSession.verified.value) "Verified · ALAC Lossless, Dolby Atmos & AAC" else "Verifies when turned on · ALAC, Dolby Atmos & AAC"
        DEEZER_ID -> if (deezerSession.verified.value) "Verified · metadata/ISRC (encrypted CDN transform not bypassed)" else "Verifies when turned on · metadata & ISRC"
        SPOTIFY_ID -> "Metadata only · requires Spotify Bearer token (no Zarz stream API)"
        AMAZON_ID -> if (amazonSession.verified.value) "Verified · catalog runtime not yet available on Desktop" else "Verifies when turned on · lossless & Dolby Atmos"
        BEATPORT_ID -> if (beatportSession.verified.value) "Verified · FLAC & AAC 256 kbps" else "Verifies when turned on · lossless FLAC & AAC"
        BUGS_ID -> "Metadata only · Korean catalogue"
        MELON_ID -> "Metadata only · Korean catalogue"
        GENIE_ID -> "Metadata only · Korean catalogue"
        else -> config.kind.detail
    }

    /** Built-in unified provider rows seeded once into [DesktopPersistence.sourceConfigs]. */
    fun defaultConfigs(): List<DesktopSourceConfig> = listOf(
        DesktopSourceConfig(
            id = SOUNDCLOUD_ID,
            kind = DesktopSourceKind.ADDON,
            label = "SoundCloud",
            baseUrl = "https://soundcloud.com",
            enabled = true,
            allowDownloads = false,
        ),
        DesktopSourceConfig(
            id = JELLYFIN_ID,
            kind = DesktopSourceKind.ADDON,
            label = "Jellyfin",
            baseUrl = "",
            enabled = false,
            allowDownloads = true,
        ),
        DesktopSourceConfig(
            id = APPLE_MUSIC_ID,
            kind = DesktopSourceKind.ADDON,
            label = "Apple Music (Catalog)",
            baseUrl = "https://music.apple.com",
            enabled = false,
            allowDownloads = false,
        ),
        DesktopSourceConfig(
            id = DEEZER_ID,
            kind = DesktopSourceKind.ADDON,
            label = "Deezer (Metadata)",
            baseUrl = "https://api.deezer.com",
            enabled = false,
            allowDownloads = false,
        ),
        DesktopSourceConfig(
            id = SPOTIFY_ID,
            kind = DesktopSourceKind.ADDON,
            label = "Spotify Web (Metadata)",
            baseUrl = "https://open.spotify.com",
            enabled = false,
            allowDownloads = false,
        ),
        DesktopSourceConfig(
            id = AMAZON_ID,
            kind = DesktopSourceKind.ADDON,
            label = "Amazon Music",
            baseUrl = "https://music.amazon.com",
            enabled = false,
            allowDownloads = false,
        ),
        DesktopSourceConfig(
            id = BEATPORT_ID,
            kind = DesktopSourceKind.ADDON,
            label = "Beatport",
            baseUrl = "https://www.beatport.com",
            enabled = false,
            allowDownloads = false,
        ),
        DesktopSourceConfig(
            id = BUGS_ID,
            kind = DesktopSourceKind.ADDON,
            label = "Bugs Music (Metadata)",
            baseUrl = "https://music.bugs.co.kr",
            enabled = false,
            allowDownloads = false,
        ),
        DesktopSourceConfig(
            id = MELON_ID,
            kind = DesktopSourceKind.ADDON,
            label = "Melon Music (Metadata)",
            baseUrl = "https://www.melon.com",
            enabled = false,
            allowDownloads = false,
        ),
        DesktopSourceConfig(
            id = GENIE_ID,
            kind = DesktopSourceKind.ADDON,
            label = "Genie Music (Metadata)",
            baseUrl = "https://www.genie.co.kr",
            enabled = false,
            allowDownloads = false,
        ),
    )

    fun trackKey(providerId: String, trackId: String): String = "$TRACK_PREFIX$providerId:$trackId"

    fun parseTrack(videoId: String): TrackRef? {
        if (!videoId.startsWith(TRACK_PREFIX)) return null
        val rest = videoId.removePrefix(TRACK_PREFIX)
        val sep = rest.indexOf(':')
        if (sep <= 0 || sep >= rest.lastIndex) return null
        return TrackRef(rest.substring(0, sep), rest.substring(sep + 1))
    }

    fun owns(config: DesktopSourceConfig, song: Song): Boolean {
        val pid = providerIdFor(config.id) ?: return false
        return parseTrack(song.videoId)?.providerId == pid
    }

    private suspend fun providerFor(config: DesktopSourceConfig): MusicProvider? {
        val pid = providerIdFor(config.id) ?: return null
        return mutex.withLock {
            val cached = instances[config.id]
            if (cached != null && cached.first == config) return@withLock cached.second
            cached?.second?.let { runCatching { it.dispose() } }
            val created: MusicProvider = when (config.id) {
                SOUNDCLOUD_ID -> SoundCloudProviderAdapter(authStore = desktopAuthStore)
                JELLYFIN_ID -> JellyfinProviderAdapter(authStore = desktopAuthStore)
                APPLE_MUSIC_ID -> AppleMusicProviderAdapter(session = appleMusicSession)
                DEEZER_ID -> DeezerProviderAdapter(session = deezerSession)
                SPOTIFY_ID -> SpotifyWebProviderAdapter()
                AMAZON_ID -> AmazonMusicProviderAdapter(session = amazonSession)
                BEATPORT_ID -> BeatportProviderAdapter(session = beatportSession)
                BUGS_ID -> BugsMusicProviderAdapter()
                MELON_ID -> MelonMusicProviderAdapter()
                GENIE_ID -> GenieMusicProviderAdapter()
                else -> return@withLock null
            }
            val creds = when {
                config.id == SPOTIFY_ID && config.apiKey.isNotBlank() ->
                    ProviderCredentials.BearerToken(config.apiKey.trim())
                config.apiKey.isNotBlank() ->
                    ProviderCredentials.ApiKey(config.apiKey.trim())
                else -> ProviderCredentials.None
            }
            created.initialize(
                ProviderConfig(
                    providerId = pid,
                    enabled = config.enabled,
                    baseUrl = config.baseUrl,
                    credentials = creds,
                ),
            )
            instances[config.id] = config to created
            created
        }
    }

    suspend fun health(config: DesktopSourceConfig): Result<String> = runCatching {
        val provider = providerFor(config) ?: error("Unknown unified provider")
        val res = provider.testConnection()
        if (res.ok) {
            res.message.ifBlank { "${provider.displayName} connected (${res.latencyMs}ms)" }
        } else {
            error(res.message.ifBlank { "${provider.displayName}: ${res.status.name}" })
        }
    }

    suspend fun search(config: DesktopSourceConfig, query: String, limit: Int = 20): Result<List<Song>> = runCatching {
        val provider = providerFor(config) ?: return@runCatching emptyList()
        if (query.isBlank()) return@runCatching emptyList()
        when (val res = provider.searchTracks(query, limit)) {
            is ProviderResult.Success -> res.value.map { track ->
                track.toSong().copy(
                    videoId = trackKey(track.providerId, track.providerTrackId),
                )
            }
            is ProviderResult.Failure -> {
                DesktopTrackLog.log("${provider.displayName}: search failed: ${res.error.message}")
                emptyList()
            }
        }
    }

    suspend fun matches(config: DesktopSourceConfig, song: Song): List<Song> {
        if (!isPlayable(config) || song.title.isBlank() || song.isVideo) return emptyList()
        val provider = providerFor(config) ?: return emptyList()
        val target = UnifiedTrackMatcher.toTarget(song)
        for (query in UnifiedTrackMatcher.queries(target)) {
            val res = provider.searchTracks(query, limit = 10)
            val rows = res.getOrNull().orEmpty()
            if (rows.isEmpty()) continue
            val ranked = UnifiedTrackMatcher.rank(rows, target)
            if (ranked.isNotEmpty()) {
                return ranked.map { match ->
                    match.candidate.toSong().copy(
                        videoId = trackKey(match.candidate.providerId, match.candidate.providerTrackId),
                    )
                }
            }
        }
        return emptyList()
    }

    suspend fun stream(config: DesktopSourceConfig, song: Song, quality: String?): Result<DesktopStream?> = runCatching {
        if (!isPlayable(config)) return@runCatching null
        val provider = providerFor(config) ?: return@runCatching null
        val ref = parseTrack(song.videoId)
        val pid = providerIdFor(config.id) ?: return@runCatching null
        if (ref == null || ref.providerId != pid) return@runCatching null

        val tier = when (DesktopSourceRegistry.ceiling(quality)) {
            DesktopAudioQuality.LOSSLESS -> AudioQualityTier.LOSSLESS
            DesktopAudioQuality.HIGH -> AudioQualityTier.HIGH
            DesktopAudioQuality.MEDIUM, DesktopAudioQuality.LOW -> AudioQualityTier.STANDARD
        }
        val res = provider.getStream(ref.trackId, tier)
        val src = when (res) {
            is ProviderResult.Success -> res.value
            is ProviderResult.Failure -> {
                DesktopTrackLog.log("${provider.displayName}: stream failed: ${res.error.message}")
                return@runCatching null
            }
        }
        if (src.isPreview || src.drmRequired || src.streamUrl.isBlank()) {
            DesktopTrackLog.log("${provider.displayName}: rejected non-playable/preview/DRM stream")
            return@runCatching null
        }
        val fmt = AudioFormatInspector.toStreamFormat(src)
        DesktopTrackLog.log("${provider.displayName}: streaming ${src.toSafeSummary()}")
        DesktopStream(
            url = src.streamUrl,
            headers = src.requiredHeaders,
            format = DesktopStreamFormat(
                codec = fmt.codec,
                kbps = fmt.kbps,
                sampleRateHz = fmt.sampleRateHz,
                bitDepth = fmt.bitDepth,
            ),
            sourceId = config.id,
            transport = src.transport,
        )
    }
}
