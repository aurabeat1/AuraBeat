package com.music.aurabeat.data.providers.core

import kotlinx.coroutines.Job
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * Common adapter contract implemented by every integrated music provider.
 *
 * Unsupported operations return [ProviderResult.Failure] with
 * [ProviderError.NotSupported] rather than throwing or fabricating results.
 */
interface MusicProvider {
    val descriptor: ProviderDescriptor

    val id: String get() = descriptor.id
    val displayName: String get() = descriptor.displayName

    suspend fun initialize(config: ProviderConfig = ProviderConfig(providerId = id)): ProviderResult<Unit>
    suspend fun dispose()

    suspend fun authenticate(credentials: ProviderCredentials): ProviderResult<ProviderAuthState> =
        ProviderResult.Failure(ProviderError.NotSupported(id, "Authentication is not supported by $displayName"))

    suspend fun refreshAuthentication(): ProviderResult<ProviderAuthState> =
        ProviderResult.Failure(ProviderError.NotSupported(id, "Token refresh is not supported by $displayName"))

    fun isAuthenticated(): Boolean = !descriptor.requiresAuth
    fun authState(): ProviderAuthState = ProviderAuthState(isAuthenticated = isAuthenticated())

    suspend fun testConnection(): ProviderConnectionResult

    suspend fun searchTracks(
        query: String,
        limit: Int = 20,
        requestId: String? = null,
    ): ProviderResult<List<ProviderTrack>>

    suspend fun searchAlbums(
        query: String,
        limit: Int = 10,
        requestId: String? = null,
    ): ProviderResult<List<ProviderAlbum>> =
        ProviderResult.Failure(ProviderError.NotSupported(id, "Album search is not supported by $displayName"))

    suspend fun searchArtists(
        query: String,
        limit: Int = 10,
        requestId: String? = null,
    ): ProviderResult<List<ProviderArtist>> =
        ProviderResult.Failure(ProviderError.NotSupported(id, "Artist search is not supported by $displayName"))

    suspend fun getTrackDetails(
        trackId: String,
        requestId: String? = null,
    ): ProviderResult<ProviderTrack> =
        ProviderResult.Failure(ProviderError.NotSupported(id, "Track details are not supported by $displayName"))

    suspend fun getAlbumDetails(
        albumId: String,
        requestId: String? = null,
    ): ProviderResult<ProviderAlbum> =
        ProviderResult.Failure(ProviderError.NotSupported(id, "Album details are not supported by $displayName"))

    suspend fun getPlaylistDetails(
        playlistId: String,
        requestId: String? = null,
    ): ProviderResult<ProviderPlaylist> =
        ProviderResult.Failure(ProviderError.NotSupported(id, "Playlist details are not supported by $displayName"))

    suspend fun getArtistDetails(
        artistId: String,
        requestId: String? = null,
    ): ProviderResult<ProviderArtist> =
        ProviderResult.Failure(ProviderError.NotSupported(id, "Artist details are not supported by $displayName"))

    suspend fun getStream(
        trackId: String,
        requestedQuality: AudioQualityTier = AudioQualityTier.HIGH,
        requestId: String? = null,
    ): ProviderResult<PlaybackSource> =
        ProviderResult.Failure(ProviderError.NotSupported(id, "Audio streaming is not supported by $displayName"))

    fun getPlaybackCapabilities(): PlaybackCapabilities
    fun getAvailableQualities(): List<QualityOption> = emptyList()

    suspend fun getAvailability(track: ProviderTrack): ProviderAvailability {
        val caps = getPlaybackCapabilities()
        if (!caps.canStream && !caps.canPlayOffline && !caps.previewOnly) {
            return ProviderAvailability(
                available = descriptor.capabilities.contains(ProviderCapability.METADATA_SEARCH),
                playable = false,
                downloadable = false,
                reason = "Metadata-only provider",
                status = ProviderTestStatus.NOT_SUPPORTED,
            )
        }
        if (caps.requiresActiveAuth && !isAuthenticated()) {
            return ProviderAvailability(
                available = false,
                playable = false,
                reason = "Authentication required",
                status = ProviderTestStatus.AUTH_REQUIRED,
            )
        }
        return ProviderAvailability(
            available = true,
            playable = caps.canStream || caps.canPlayOffline,
            downloadable = caps.canDownload,
            status = ProviderTestStatus.NOT_TESTED,
        )
    }

    fun cancelRequest(requestId: String): Boolean = false
}

/**
 * Tracks active coroutine jobs by `requestId` so any provider can cleanly
 * cancel in-flight requests and release references on completion.
 */
class ProviderRequestTracker {
    private val lock = SynchronizedObject()
    private val active = LinkedHashMap<String, Job>()

    fun track(requestId: String?, job: Job?) {
        if (requestId.isNullOrBlank() || job == null) return
        synchronized(lock) {
            active.remove(requestId)?.cancel()
            active[requestId] = job
        }
        job.invokeOnCompletion {
            synchronized(lock) {
                if (active[requestId] === job) active.remove(requestId)
            }
        }
    }

    fun cancel(requestId: String): Boolean {
        val job = synchronized(lock) { active.remove(requestId) } ?: return false
        job.cancel()
        return true
    }

    fun cancelAll() {
        val snapshot = synchronized(lock) {
            val copy = active.values.toList()
            active.clear()
            copy
        }
        snapshot.forEach { it.cancel() }
    }

    fun activeCount(): Int = synchronized(lock) { active.size }
}

/**
 * Monotonic playback generation guard preventing stale asynchronous stream
 * resolution responses from replacing a newer track selection.
 */
class PlaybackGenerationGuard {
    private val generation = atomic(0L)

    fun nextGeneration(): Long = generation.incrementAndGet()

    fun current(): Long = generation.value

    fun isCurrent(token: Long): Boolean = generation.value == token

    fun invalidate(): Long = generation.incrementAndGet()
}
