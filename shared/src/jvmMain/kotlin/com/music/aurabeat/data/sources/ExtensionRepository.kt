package com.music.aurabeat.data.sources

import com.music.aurabeat.data.TrackLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * Response from the extension registry.
 */
@Serializable
data class RegistryResponse(
    val version: Int,
    val extensions: List<ExtensionInfo>,
    val lastUpdated: String,
)

/**
 * JVM version of ExtensionRepository that loads the registry from bundled resources.
 */
object ExtensionRepository {

    private const val TAG = "aurabeat"

    /** Official Mornye Extension Registry URL (fallback). */
    private const val REGISTRY_URL = "https://raw.githubusercontent.com/mornyeapp/Mornye-Extension/main/registry.json"

    /** Cache TTL: 24 hours. */
    private const val CACHE_TTL_MS = 24 * 60 * 60 * 1000L

    private val json = Json { ignoreUnknownKeys = true }

    /** In-memory cache of the last successful registry fetch. */
    @Volatile
    private var cachedRegistry: RegistryResponse? = null

    @Volatile
    private var cacheTimestamp: Long = 0

    private var assetRegistryLoaded = false

    /**
     * Fetches the official extension registry, loading from bundled resources first.
     *
     * @param forceRefresh if true, bypasses the cache and fetches fresh.
     * @return RegistryResponse with available extensions, or null on failure.
     */
    suspend fun fetchRegistry(forceRefresh: Boolean = false): RegistryResponse? = withContext(Dispatchers.IO) {
        // First, try to load from bundled resources if not already loaded
        if (!assetRegistryLoaded) {
            loadResourceRegistry()
        }

        if (!forceRefresh && cachedRegistry != null && System.currentTimeMillis() - cacheTimestamp < CACHE_TTL_MS) {
            TrackLog.d(TAG, "Returning cached extension registry")
            return@withContext cachedRegistry
        }

        // Fallback to network fetch
        val client = okhttp3.OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()

        val request = okhttp3.Request.Builder()
            .url(REGISTRY_URL)
            .header("Accept", "application/json")
            .build()

        return@withContext try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    TrackLog.w(TAG, "Extension registry fetch failed: HTTP ${response.code}")
                    val cached = cachedRegistry
                    if (cached != null && System.currentTimeMillis() - cacheTimestamp < CACHE_TTL_MS * 7) {
                        cached
                    } else {
                        null
                    }
                } else {
                    val body = response.body?.string()
                    if (body == null) {
                        val cached = cachedRegistry
                        if (cached != null && System.currentTimeMillis() - cacheTimestamp < CACHE_TTL_MS * 7) {
                            cached
                        } else {
                            null
                        }
                    } else {
                        val registry = json.decodeFromString<RegistryResponse>(body)
                        cachedRegistry = registry
                        cacheTimestamp = System.currentTimeMillis()
                        TrackLog.d(TAG, "Fetched extension registry with ${registry.extensions.size} extensions")
                        registry
                    }
                }
            }
        } catch (e: Exception) {
            TrackLog.w(TAG, "Extension registry fetch error: ${e.message}")
            val cached = cachedRegistry
            if (cached != null && System.currentTimeMillis() - cacheTimestamp < CACHE_TTL_MS * 7) {
                cached
            } else {
                null
            }
        }
    }

    /**
     * Loads the extension registry from bundled resources.
     */
    private fun loadResourceRegistry() {
        try {
            val classLoader = ExtensionRepository::class.java.classLoader
            val input: InputStream? = classLoader.getResourceAsStream("mornye_extensions/registry.json")
            if (input == null) {
                TrackLog.w(TAG, "Bundled registry resource not found")
                return
            }
            val jsonStr = input.bufferedReader().use { it.readText() }
            input.close()
            val registry = json.decodeFromString<RegistryResponse>(jsonStr)
            cachedRegistry = registry
            cacheTimestamp = System.currentTimeMillis()
            assetRegistryLoaded = true
            TrackLog.d(TAG, "Loaded bundled extension registry with ${registry.extensions.size} extensions")
        } catch (e: Exception) {
            TrackLog.w(TAG, "Failed to load bundled registry: ${e.message}")
        }
    }

    /**
     * Gets download-capable extensions from the registry.
     *
     * Filters extensions that declare download capability in their manifest.
     */
    suspend fun getDownloadProviders(): List<ExtensionInfo> = withContext(Dispatchers.IO) {
        val registry = fetchRegistry() ?: return@withContext emptyList()
        return@withContext registry.extensions
            .filter { it.hasDownloadCapability }
            .sortedBy { it.name.lowercase() }
    }

    /** Clears the cached registry, forcing a fresh fetch on next call. */
    fun invalidateCache() {
        cachedRegistry = null
        cacheTimestamp = 0
        assetRegistryLoaded = false
    }
}