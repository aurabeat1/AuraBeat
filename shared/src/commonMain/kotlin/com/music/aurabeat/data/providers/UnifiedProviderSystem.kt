package com.music.aurabeat.data.providers

import com.music.aurabeat.data.model.Song
import com.music.aurabeat.data.providers.adapters.AmazonMusicProviderAdapter
import com.music.aurabeat.data.providers.adapters.AppleMusicProviderAdapter
import com.music.aurabeat.data.providers.adapters.BeatportProviderAdapter
import com.music.aurabeat.data.providers.adapters.BugsMusicProviderAdapter
import com.music.aurabeat.data.providers.adapters.DeezerProviderAdapter
import com.music.aurabeat.data.providers.adapters.GenieMusicProviderAdapter
import com.music.aurabeat.data.providers.adapters.JellyfinProviderAdapter
import com.music.aurabeat.data.providers.adapters.JioSaavnProviderAdapter
import com.music.aurabeat.data.providers.adapters.MelonMusicProviderAdapter
import com.music.aurabeat.data.providers.adapters.QobuzProviderAdapter
import com.music.aurabeat.data.providers.adapters.SoundCloudProviderAdapter
import com.music.aurabeat.data.providers.adapters.SpotifyWebProviderAdapter
import com.music.aurabeat.data.providers.adapters.TidalProviderAdapter
import com.music.aurabeat.data.providers.adapters.YouTubeMusicProviderAdapter
import com.music.aurabeat.data.providers.core.AudioQualityTier
import com.music.aurabeat.data.providers.core.MusicProvider
import com.music.aurabeat.data.providers.core.PlaybackGenerationGuard
import com.music.aurabeat.data.providers.core.ProviderConfig
import com.music.aurabeat.data.providers.core.ProviderHttpClient
import com.music.aurabeat.data.providers.core.ProviderManager
import com.music.aurabeat.data.providers.core.ProviderResult
import com.music.aurabeat.data.providers.offline.LocalLibraryProviderAdapter
import com.music.aurabeat.data.providers.streaming.AudioFormatInspector
import com.music.aurabeat.data.providers.streaming.StreamingResolver
import com.music.aurabeat.data.sources.MusicSource
import com.music.aurabeat.data.sources.SourceConfig
import com.music.aurabeat.data.sources.SourceHealth
import com.music.aurabeat.data.sources.SourceKind
import com.music.aurabeat.data.sources.SourceRegistry
import com.music.aurabeat.data.sources.SourceStream
import com.music.aurabeat.data.sources.StreamRequest

/**
 * Central bootstrapper creating the unified [ProviderManager] and
 * [StreamingResolver] with all 14 Mornye-bundle providers plus the offline
 * local library provider.
 *
 * UI-free: nothing here creates or modifies screens, widgets, or themes.
 */
object UnifiedProviderSystem {

    val manager: ProviderManager by lazy { createDefaultManager() }
    val generationGuard: PlaybackGenerationGuard = PlaybackGenerationGuard()
    val resolver: StreamingResolver by lazy {
        StreamingResolver(
            manager = manager,
            host = SourceRegistry.host,
            generationGuard = generationGuard,
        )
    }

    /** Creates a fresh isolated [ProviderManager] with all 15 adapters registered. */
    fun createDefaultManager(
        http: ProviderHttpClient = ProviderHttpClient(),
        includeBrokerBacked: Boolean = true,
    ): ProviderManager {
        val mgr = ProviderManager()

        // Priority 10–30: Lossless / hi-res providers (active when verified)
        if (includeBrokerBacked) {
            mgr.registerProvider(QobuzProviderAdapter(), enabled = true, priority = 10)
            mgr.registerProvider(TidalProviderAdapter(), enabled = true, priority = 15)
            mgr.registerProvider(AmazonMusicProviderAdapter(), enabled = true, priority = 20)
            mgr.registerProvider(BeatportProviderAdapter(), enabled = true, priority = 25)
        }

        // Priority 30–50: Self-hosted / offline providers
        mgr.registerProvider(LocalLibraryProviderAdapter(), enabled = true, priority = 30)
        mgr.registerProvider(JellyfinProviderAdapter(http = http), enabled = true, priority = 35)

        // Priority 40–60: Direct online playable providers
        mgr.registerProvider(AppleMusicProviderAdapter(http = http), enabled = true, priority = 40)
        mgr.registerProvider(JioSaavnProviderAdapter(http = http), enabled = true, priority = 45)
        mgr.registerProvider(SoundCloudProviderAdapter(http = http), enabled = true, priority = 50)
        mgr.registerProvider(YouTubeMusicProviderAdapter(), enabled = true, priority = 60)

        // Priority 70–90: Metadata / preview-only providers
        mgr.registerProvider(DeezerProviderAdapter(http = http), enabled = true, priority = 70)
        mgr.registerProvider(SpotifyWebProviderAdapter(http = http), enabled = true, priority = 75)
        mgr.registerProvider(BugsMusicProviderAdapter(http = http), enabled = true, priority = 80)
        mgr.registerProvider(MelonMusicProviderAdapter(http = http), enabled = true, priority = 85)
        mgr.registerProvider(GenieMusicProviderAdapter(http = http), enabled = true, priority = 90)

        return mgr
    }

    /** Convenience: converts any [StreamRequest] to the unified [AudioQualityTier]. */
    fun qualityTierFor(request: StreamRequest?): AudioQualityTier = when (request) {
        is StreamRequest.Lossless -> AudioQualityTier.HI_RES_LOSSLESS
        is StreamRequest.Capped -> if (request.maxKbps <= 192) AudioQualityTier.STANDARD else AudioQualityTier.HIGH
        is StreamRequest.Best, null -> AudioQualityTier.HIGH
    }
}

/**
 * Bridges any unified [MusicProvider] into AuraBeat's existing [MusicSource]
 * contract so existing playback (`SourceResolver`, `PlaybackService`,
 * `DesktopSourceRegistry`) can consume new providers without UI or player changes.
 */
class UnifiedMusicSourceBridge(
    val provider: MusicProvider,
    override val config: SourceConfig = SourceConfig(
        id = "unified_${provider.id}",
        kind = SourceKind.ADDON,
        label = provider.displayName,
        enabled = true,
    ),
) : MusicSource, SourceRegistry.ConfigBacked {

    override val configId: String get() = config.id
    override val kind: SourceKind get() = config.kind
    override val displayName: String get() = config.label.ifBlank { provider.displayName }

    override suspend fun health(): SourceHealth {
        val result = provider.testConnection()
        return when {
            result.ok -> SourceHealth.Ok(result.message)
            result.status == com.music.aurabeat.data.providers.core.ProviderTestStatus.AUTH_REQUIRED ->
                SourceHealth.Rejected(result.message)
            else -> SourceHealth.Unreachable(result.message)
        }
    }

    override suspend fun search(
        query: String,
        limit: Int,
        waitForAll: Boolean,
        request: StreamRequest?,
    ): List<Song> = when (val res = provider.searchTracks(query, limit)) {
        is ProviderResult.Success -> res.value.map { it.toSong(configId) }
        is ProviderResult.Failure -> emptyList()
    }

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? {
        val caps = provider.getPlaybackCapabilities()
        if (!caps.canStream && !caps.canPlayOffline) return null
        val tier = UnifiedProviderSystem.qualityTierFor(request)
        val source = provider.getStream(trackId, tier).getOrNull() ?: return null
        if (source.isPreview || source.drmRequired) return null
        val transport = source.transport?.lowercase()
        if (transport != null && (transport == "hls" || transport == "dash")) {
            if (!SourceRegistry.host.acceptTransport(source.streamUrl, transport)) return null
        }
        val format = AudioFormatInspector.toStreamFormat(source)
        if (!SourceRegistry.host.canDecode(format.codec)) return null
        return SourceStream(
            url = source.streamUrl,
            format = format,
            headers = source.requiredHeaders,
            belowRequest = request is StreamRequest.Lossless && !AudioFormatInspector.isLosslessTier(source.qualityTier),
            durationSec = source.durationSec,
            sourceConfigId = configId,
            matchedId = trackId,
        )
    }
}
