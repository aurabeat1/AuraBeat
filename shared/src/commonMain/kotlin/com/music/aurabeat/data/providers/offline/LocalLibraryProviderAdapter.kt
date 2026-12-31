package com.music.aurabeat.data.providers.offline

import com.music.aurabeat.data.providers.core.AudioQualityTier
import com.music.aurabeat.data.providers.core.MusicProvider
import com.music.aurabeat.data.providers.core.PlaybackCapabilities
import com.music.aurabeat.data.providers.core.PlaybackSource
import com.music.aurabeat.data.providers.core.ProviderAvailability
import com.music.aurabeat.data.providers.core.ProviderCapability
import com.music.aurabeat.data.providers.core.ProviderConfig
import com.music.aurabeat.data.providers.core.ProviderConnectionResult
import com.music.aurabeat.data.providers.core.ProviderDescriptor
import com.music.aurabeat.data.providers.core.ProviderError
import com.music.aurabeat.data.providers.core.ProviderResult
import com.music.aurabeat.data.providers.core.ProviderSourceRef
import com.music.aurabeat.data.providers.core.ProviderTestStatus
import com.music.aurabeat.data.providers.core.ProviderTrack
import com.music.aurabeat.data.providers.streaming.AudioFormatInspector
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.Clock

/** Platform file inspection backend for [LocalLibraryProviderAdapter]. */
interface LocalFileBackend {
    fun scanFolders(folders: List<String>): List<LocalAudioEntry>
    fun existsAndReadable(path: String): Boolean
    fun fileSizeBytes(path: String): Long?
}

data class LocalAudioEntry(
    val id: String,
    val path: String,
    val title: String,
    val artist: String = "Unknown Artist",
    val album: String? = null,
    val durationMs: Long? = null,
    val artworkUrl: String? = null,
    val sizeBytes: Long? = null,
    val extension: String = "",
)

/**
 * Default platform backend — real filesystem scanner on JVM/Android, no-op on iOS
 * unless wired to platform media library.
 */
expect fun defaultLocalFileBackend(): LocalFileBackend

/**
 * Offline/local audio library provider supporting FLAC, ALAC, WAV, AIFF, MP3,
 * AAC/M4A, OGG, and OPUS with live availability validation, corrupt/empty-file
 * rejection, duplicate detection, and library refresh.
 */
class LocalLibraryProviderAdapter(
    private val backend: LocalFileBackend = defaultLocalFileBackend(),
) : MusicProvider {

    override val descriptor = ProviderDescriptor(
        id = PROVIDER_ID,
        displayName = "Local Library",
        version = "1.0.0",
        origin = "aurabeat-offline",
        capabilities = setOf(
            ProviderCapability.METADATA_SEARCH,
            ProviderCapability.TRACK_DETAILS,
            ProviderCapability.STREAM_AUDIO,
            ProviderCapability.OFFLINE_LOCAL,
            ProviderCapability.LOSSLESS_AUDIO,
        ),
        supportedFormats = AudioFormatInspector.SUPPORTED_LOCAL_EXTENSIONS,
        supportedPlatforms = setOf("android", "ios", "desktop"),
        requiresAuth = false,
        licensingNotes = "User-owned local device files and user-selected folders only.",
        limitations = "Never caches protected online streams as offline files.",
    )

    private val lock = SynchronizedObject()
    private val indexed = LinkedHashMap<String, LocalAudioEntry>()
    private var folders: List<String> = emptyList()

    override suspend fun initialize(config: ProviderConfig): ProviderResult<Unit> {
        folders = config.settings["folders"]
            ?.split(';', '\n')
            ?.map(String::trim)
            ?.filter(String::isNotEmpty)
            .orEmpty()
        refreshLibrary()
        return ProviderResult.Success(Unit)
    }

    override suspend fun dispose() {
        synchronized(lock) { indexed.clear() }
    }

    fun refreshLibrary(): Int {
        val scanned = if (folders.isEmpty()) emptyList() else backend.scanFolders(folders)
        val deduped = LinkedHashMap<String, LocalAudioEntry>()
        val seenKeys = HashSet<String>()
        for (entry in scanned) {
            val ext = entry.extension.lowercase().ifBlank {
                AudioFormatInspector.containerFromExtension(entry.path).orEmpty()
            }
            if (ext !in AudioFormatInspector.SUPPORTED_LOCAL_EXTENSIONS) continue
            if (!backend.existsAndReadable(entry.path)) continue
            val size = entry.sizeBytes ?: backend.fileSizeBytes(entry.path)
            if (size != null && size <= 0L) continue
            val dedupeKey = "${entry.title.lowercase()}|${entry.artist.lowercase()}|${entry.durationMs ?: 0L}|${size ?: 0L}"
            if (!seenKeys.add(dedupeKey)) continue
            deduped[entry.id] = entry.copy(extension = ext, sizeBytes = size)
        }
        synchronized(lock) {
            indexed.clear()
            indexed.putAll(deduped)
        }
        return deduped.size
    }

    fun indexedCount(): Int = synchronized(lock) { indexed.size }

    override suspend fun testConnection(): ProviderConnectionResult {
        val started = Clock.System.now().toEpochMilliseconds()
        val count = refreshLibrary()
        return ProviderConnectionResult(
            ok = true,
            status = ProviderTestStatus.PASS,
            latencyMs = Clock.System.now().toEpochMilliseconds() - started,
            message = "Local library ready ($count indexed tracks across ${folders.size} folder(s))",
        )
    }

    override suspend fun searchTracks(
        query: String,
        limit: Int,
        requestId: String?,
    ): ProviderResult<List<ProviderTrack>> {
        val q = query.trim().lowercase()
        val snapshot = synchronized(lock) { indexed.values.toList() }
        val matches = snapshot.filter { entry ->
            if (!backend.existsAndReadable(entry.path)) return@filter false
            q.isEmpty() ||
                q in entry.title.lowercase() ||
                q in entry.artist.lowercase() ||
                q in entry.album.orEmpty().lowercase()
        }.take(limit.coerceIn(1, 200))
        return ProviderResult.Success(matches.map(::toTrack))
    }

    override suspend fun getTrackDetails(trackId: String, requestId: String?): ProviderResult<ProviderTrack> {
        val entry = synchronized(lock) { indexed[trackId] }
            ?: return ProviderResult.Failure(ProviderError.NotFound(PROVIDER_ID, "Local track not indexed: $trackId"))
        if (!backend.existsAndReadable(entry.path)) {
            synchronized(lock) { indexed.remove(trackId) }
            return ProviderResult.Failure(ProviderError.NotFound(PROVIDER_ID, "Local file missing or unreadable: ${entry.path}"))
        }
        return ProviderResult.Success(toTrack(entry))
    }

    override suspend fun getStream(
        trackId: String,
        requestedQuality: AudioQualityTier,
        requestId: String?,
    ): ProviderResult<PlaybackSource> {
        val entry = synchronized(lock) { indexed[trackId] }
            ?: return ProviderResult.Failure(ProviderError.NotFound(PROVIDER_ID, "Local track not indexed: $trackId"))
        if (!backend.existsAndReadable(entry.path)) {
            synchronized(lock) { indexed.remove(trackId) }
            return ProviderResult.Failure(ProviderError.NotFound(PROVIDER_ID, "Local file missing or moved: ${entry.path}"))
        }
        val size = backend.fileSizeBytes(entry.path)
        if (size != null && size <= 0L) {
            return ProviderResult.Failure(ProviderError.InvalidResponse(PROVIDER_ID, "Local file is empty/corrupt"))
        }
        val ext = entry.extension.lowercase().ifBlank {
            AudioFormatInspector.containerFromExtension(entry.path).orEmpty()
        }
        if (ext !in AudioFormatInspector.SUPPORTED_LOCAL_EXTENSIONS) {
            return ProviderResult.Failure(ProviderError.UnsupportedFormat(PROVIDER_ID, "Unsupported local format: $ext", ext))
        }
        val codec = AudioFormatInspector.codecFromExtension(entry.path)
        val mime = AudioFormatInspector.mimeTypeFor(codec, ext)
        val tier = AudioFormatInspector.classifyTier(codec)
        val uri = if (entry.path.startsWith("file://") || entry.path.startsWith("content://")) {
            entry.path
        } else {
            "file://${entry.path}"
        }
        return ProviderResult.Success(
            PlaybackSource(
                providerId = PROVIDER_ID,
                providerTrackId = trackId,
                streamUrl = uri,
                codec = codec,
                container = ext,
                mimeType = mime,
                qualityTier = tier,
                durationSec = entry.durationMs?.let { (it / 1000L).toInt() },
                isLocalFile = true,
            ),
        )
    }

    override suspend fun getAvailability(track: ProviderTrack): ProviderAvailability {
        val entry = synchronized(lock) { indexed[track.providerTrackId] }
            ?: return ProviderAvailability(available = false, playable = false, reason = "Not in local index")
        val ok = backend.existsAndReadable(entry.path) && (backend.fileSizeBytes(entry.path) ?: 1L) > 0L
        return if (ok) {
            ProviderAvailability(
                available = true,
                playable = true,
                matchedProviderTrackId = entry.id,
                qualityTier = AudioFormatInspector.classifyTier(AudioFormatInspector.codecFromExtension(entry.path)),
                status = ProviderTestStatus.PASS,
            )
        } else {
            ProviderAvailability(
                available = false,
                playable = false,
                reason = "Local file missing or unreadable",
                status = ProviderTestStatus.FAIL,
            )
        }
    }

    override fun getPlaybackCapabilities(): PlaybackCapabilities = PlaybackCapabilities(
        canStream = false,
        canPlayOffline = true,
        supportedCodecs = setOf("flac", "alac", "wav", "aiff", "mp3", "aac", "ogg", "opus"),
        supportedContainers = AudioFormatInspector.SUPPORTED_LOCAL_EXTENSIONS,
        supportsSeek = true,
        notes = "Local file playback with live existence and size validation.",
    )

    private fun toTrack(entry: LocalAudioEntry): ProviderTrack {
        val codec = AudioFormatInspector.codecFromExtension(entry.path)
        val tier = AudioFormatInspector.classifyTier(codec)
        return ProviderTrack(
            internalId = "$PROVIDER_ID:${entry.id}",
            providerId = PROVIDER_ID,
            providerTrackId = entry.id,
            title = entry.title,
            artists = listOf(entry.artist),
            album = entry.album,
            durationMs = entry.durationMs,
            artworkUrl = entry.artworkUrl,
            qualityTier = tier,
            isPlayable = true,
            localPath = entry.path,
            mimeType = AudioFormatInspector.mimeTypeFor(codec, entry.extension),
            availableSources = listOf(ProviderSourceRef(PROVIDER_ID, entry.id, qualityTier = tier)),
        )
    }

    companion object {
        const val PROVIDER_ID = "local"
    }
}
