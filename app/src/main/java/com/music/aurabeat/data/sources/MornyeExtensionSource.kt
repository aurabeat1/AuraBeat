package com.music.aurabeat.data.sources

import android.content.Context
import com.music.aurabeat.data.TrackLog
import com.music.aurabeat.data.model.Song
import com.music.aurabeat.data.settings.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * A [MusicSource] backed by a Mornye / SpotiFLAC `.sflx` extension package for online playback.
 *
 * `config.baseUrl` may point either directly at a `.sflx` file or at a directory containing one.
 */
class MornyeExtensionSource(
    private val context: Context,
    override val config: SourceConfig,
) : MusicSource, SourceRegistry.ConfigBacked {

    override val configId: String get() = config.id
    override val kind: SourceKind get() = SourceKind.MORNYE_EXTENSION
    override val displayName: String get() = config.displayName

    private val initMutex = Mutex()
    private var jsHost: MornyeJsHost? = null
    private var sessionBridge: MornyeSessionBridge? = null
    private var requiresSignedSession = false
    private var providerAppVersion = ""

    private suspend fun ensureInitialized(): MornyeJsHost = initMutex.withLock {
        jsHost?.let { return@withLock it }

        val sflxFile = resolveSflxFile()
            ?: throw IllegalStateException("No .sflx file found for ${config.displayName}")

        val contents = SflxPackageLoader.loadFromFile(sflxFile)
        val manifest = contents.manifest

        requiresSignedSession = manifest.has("signedSession")
        providerAppVersion = manifest.optJSONObject("signedSession")?.optString("appVersion", "").orEmpty()

        val bridge = MornyeSessionBridge(providerAppVersion.ifBlank { "mornye@5.6.0" })
        bridge.init(providerAppVersion.ifBlank { "mornye@5.6.0" })
        sessionBridge = bridge

        val userSettings = buildMap {
            if (config.apiKey.isNotBlank()) put("api_key", config.apiKey)
            if (config.userAgent.isNotBlank()) put("userAgent", config.userAgent)
        }

        val host = MornyeJsHost(
            context = context,
            extensionId = config.id,
            manifest = manifest,
            jsCode = contents.jsCode,
            userSettings = userSettings,
            sessionBridge = bridge,
        )
        host.init()
        jsHost = host
        TrackLog.d(TAG, "Initialized Mornye extension ${config.displayName} (signedSession=$requiresSignedSession)")
        host
    }

    private fun resolveSflxFile(): File? {
        val configured = config.baseUrl.takeIf { it.isNotBlank() }?.let(::File)
        if (configured != null && configured.isFile && configured.extension.equals("sflx", ignoreCase = true)) {
            return configured
        }
        if (configured != null && configured.isDirectory) {
            return configured.listFiles { file ->
                file.isFile && file.extension.equals("sflx", ignoreCase = true)
            }?.firstOrNull()
        }
        val localDir = File(context.filesDir, "mornye_extensions/${config.id}")
        val direct = File(localDir, "${config.id}.sflx")
        if (direct.isFile) return direct
        return localDir.listFiles { file ->
            file.isFile && file.extension.equals("sflx", ignoreCase = true)
        }?.firstOrNull()
    }

    override suspend fun health(): SourceHealth = withContext(Dispatchers.IO) {
        try {
            ensureInitialized()
            if (requiresSignedSession && sessionBridge?.verified != true) {
                SourceHealth.Rejected("Requires browser verification")
            } else {
                SourceHealth.Ok("Ready")
            }
        } catch (e: Exception) {
            SourceHealth.Unreachable(e.message ?: "Failed to load extension")
        }
    }

    override suspend fun search(
        query: String,
        limit: Int,
        waitForAll: Boolean,
        request: StreamRequest?,
    ): List<Song> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()
        val host = runCatching { ensureInitialized() }.getOrElse { e ->
            TrackLog.w(TAG, "${config.displayName}: init failed — ${e.message}")
            return@withContext emptyList()
        }

        val result = host.searchTracks(query, limit)
        val tracks = result.optJSONArray("tracks") ?: return@withContext emptyList()

        (0 until tracks.length()).mapNotNull { i ->
            val track = tracks.optJSONObject(i) ?: return@mapNotNull null
            val id = track.optString("id", "").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = track.optString("title", "").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val artist = track.optString("artist", "Unknown Artist").ifBlank { "Unknown Artist" }
            val album = track.optString("album", "").ifBlank { null }
            val cover = track.optString("albumCover", "").ifBlank { null }
                ?: track.optString("cover", "").ifBlank { null }
                ?: track.optString("coverUrl", "").ifBlank { null }
            val durationSec = track.optInt("duration", 0).takeIf { it > 0 }
            val explicit = track.optBoolean("explicit", false)
            val hiRes = track.optBoolean("isHiRes", false)
            val dolby = track.optBoolean("isDolbyAtmos", false)

            val audioQuality = track.optString("audioQuality", "").uppercase(Locale.ROOT)
            val sourceQuality = when {
                dolby -> SourceTiers.DOLBY
                "HIRES" in audioQuality || "HI_RES" in audioQuality || "LOSSLESS" in audioQuality || hiRes -> SourceTiers.LOSSLESS
                "HIGH" in audioQuality -> SourceTiers.HIGH
                else -> SourceTiers.LOW
            }

            Song(
                videoId = SourceRegistry.trackKey(config.id, id),
                title = title,
                artist = artist,
                albumName = album,
                thumbnailUrl = cover,
                durationText = durationSec?.let { "${it / 60}:${(it % 60).toString().padStart(2, '0')}" },
                sourceQuality = sourceQuality,
                sourceHiRes = !dolby && hiRes,
                isExplicit = explicit,
            )
        }
    }

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? = withContext(Dispatchers.IO) {
        val host = runCatching { ensureInitialized() }.getOrElse { e ->
            TrackLog.w(TAG, "${config.displayName}: init failed — ${e.message}")
            return@withContext null
        }

        val quality = when (request) {
            is StreamRequest.Lossless -> "LOSSLESS"
            is StreamRequest.HiRes -> "HI_RES"
            is StreamRequest.DolbyAtmos -> "DOLBY_ATMOS"
            is StreamRequest.Capped -> if (request.maxKbps >= 1411) "LOSSLESS" else "HIGH"
            is StreamRequest.Best -> "HIGH"
        }

        val result = host.getStreamUrl(trackId, quality)
        if (!result.optBoolean("success", false)) {
            TrackLog.w(
                TAG,
                "${config.displayName}: getStreamUrl failed — ${result.optString("error_message", result.toString())}",
            )
            return@withContext null
        }

        val streamingUrl = result.optJSONObject("streamingUrl") ?: return@withContext null
        val url = streamingUrl.optString("url", "").takeIf { it.isNotBlank() } ?: return@withContext null
        val contentType = streamingUrl.optString("contentType", "")
        val isHls = streamingUrl.optBoolean("isHls", false) || url.contains(".m3u8", ignoreCase = true)

        val headers = buildMap {
            val headersObj = streamingUrl.optJSONObject("headers")
            if (headersObj != null) {
                val keys = headersObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    put(key, headersObj.optString(key, ""))
                }
            }
        }

        val codec = contentType.substringAfterLast('/').substringBefore(';').trim().lowercase(Locale.ROOT)
            .takeIf { it.isNotEmpty() }
            ?: when {
                isHls -> "aac"
                quality == "DOLBY_ATMOS" -> "eac3-joc"
                quality == "LOSSLESS" || quality == "HI_RES" -> "flac"
                else -> "mp4"
            }

        val format = StreamFormat(
            codec = codec,
            kbps = when (quality) {
                "LOSSLESS", "HI_RES" -> 1411
                "DOLBY_ATMOS" -> 768
                "HIGH" -> 320
                else -> 128
            },
            sampleRateHz = when (quality) {
                "HI_RES" -> 96000
                "LOSSLESS" -> 44100
                else -> null
            },
            bitDepth = when (quality) {
                "HI_RES" -> 24
                "LOSSLESS" -> 16
                else -> null
            },
        )

        val atmosAllowed = DeviceCodecs.atmosPlayable && (
            request is StreamRequest.DolbyAtmos ||
                (request is StreamRequest.Lossless && AppSettings.dolbyAtmos.value)
            )
        if (SourceTiers.unplayable(format, atmosAllowed = atmosAllowed)) {
            TrackLog.w(TAG, "${config.displayName}: returned ${format.summary} which is not playable")
            return@withContext null
        }

        if (isHls && !SourceRegistry.host.acceptTransport(url, "hls")) {
            TrackLog.w(TAG, "${config.displayName}: player cannot handle hls transport")
            return@withContext null
        }

        SourceStream(
            url = url,
            format = format,
            headers = headers,
            sourceConfigId = config.id,
        )
    }

    /** Releases the QuickJS engine and session bridge. */
    fun close() {
        jsHost?.close()
        jsHost = null
        sessionBridge?.forget()
        sessionBridge = null
    }

    companion object {
        private const val TAG = "aurabeat"
    }
}
