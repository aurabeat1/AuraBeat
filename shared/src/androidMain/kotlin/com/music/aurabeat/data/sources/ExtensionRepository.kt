package com.music.aurabeat.data.sources

import android.content.Context
import com.music.aurabeat.data.Http
import com.music.aurabeat.data.TrackLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import okhttp3.Request
import java.io.InputStream
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Official Mornye Extension Repository client.
 *
 * Fetches and parses the extension registry from the official Mornye-Extension repository:
 * https://github.com/mornyeapp/Mornye-Extension
 *
 * The registry is a JSON file listing available .sflx extension packages with their manifests.
 */
object ExtensionRepository {

    private const val TAG = "aurabeat"

    /** Official Mornye Extension Registry URL. */
    private const val REGISTRY_URL = "https://raw.githubusercontent.com/mornyeapp/Mornye-Extension/main/registry.json"

    /** Cache TTL: 24 hours. */
    private const val CACHE_TTL_MS = 24 * 60 * 60 * 1000L

    private val json = Json { ignoreUnknownKeys = true }
    private val client = Http.client.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /** In-memory cache of the last successful registry fetch. */
    @Volatile
    private var cachedRegistry: RegistryResponse? = null

    @Volatile
    private var cacheTimestamp: Long = 0

    private var assetRegistryLoaded = false

    /**
     * Fetches the official extension registry.
     *
     * @param forceRefresh if true, bypasses the cache and fetches fresh.
     * @param context Android Context to load bundled registry from assets.
     * @return RegistryResponse with available extensions, or null on failure.
     */
    suspend fun fetchRegistry(forceRefresh: Boolean = false, context: Context? = null): RegistryResponse? = withContext(Dispatchers.IO) {
        // First, try to load from bundled assets if not already loaded
        if (!assetRegistryLoaded && context != null) {
            loadAssetRegistry(context)
        }

        if (!forceRefresh && cachedRegistry != null && System.currentTimeMillis() - cacheTimestamp < CACHE_TTL_MS) {
            TrackLog.d(TAG, "Returning cached extension registry")
            return@withContext cachedRegistry
        }

        val request = Request.Builder()
            .url(REGISTRY_URL)
            .header("Accept", "application/json")
            .build()

        return@withContext try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    TrackLog.w(TAG, "Extension registry fetch failed: HTTP ${response.code}")
                    return@withContext cachedRegistry?.takeIf { System.currentTimeMillis() - cacheTimestamp < CACHE_TTL_MS * 7 }
                }
                val body = response.body?.string() ?: return@withContext cachedRegistry?.takeIf { System.currentTimeMillis() - cacheTimestamp < CACHE_TTL_MS * 7 }
                val registry = json.decodeFromString<RegistryResponse>(body)
                cachedRegistry = registry
                cacheTimestamp = System.currentTimeMillis()
                TrackLog.d(TAG, "Fetched extension registry with ${registry.extensions.size} extensions")
                registry
            }
        } catch (e: Exception) {
            TrackLog.w(TAG, "Extension registry fetch error: ${e.message}")
            cachedRegistry?.takeIf { System.currentTimeMillis() - cacheTimestamp < CACHE_TTL_MS * 7 }
        }
    }

    /**
     * Loads the extension registry from bundled assets.
     */
    private fun loadAssetRegistry(context: Context) {
        try {
            val input: InputStream = context.assets.open("mornye_extensions/registry.json")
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
    }
}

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
 * Extension information from the registry.
 *
 * This mirrors the structure in the Mornye-Extension registry.json.
 */
@Serializable
data class ExtensionInfo(
    /** Unique extension identifier (e.g., "tidal", "qobuz", "spotify"). */
    val id: String,

    /** Human-readable name. */
    val name: String,

    /** Short description. */
    val description: String,

    /** Author/maintainer. */
    val author: String,

    /** Version of the extension package. */
    val version: String,

    /** Minimum Mornye API version required. */
    val minApiVersion: String,

    /** Download URL for the .sflx package. */
    val downloadUrl: String,

    /** SHA-256 checksum of the .sflx file. */
    val sha256: String,

    /** Extension manifest (inline in registry). */
    val manifest: ExtensionManifest,

    /** Icon URL (optional). */
    val iconUrl: String? = null,

    /** Whether this extension is deprecated. */
    val deprecated: Boolean = false,
) {
    /**
     * Whether this extension declares download capability in its manifest.
     */
    val hasDownloadCapability: Boolean
        get() = manifest.capabilities?.contains("download") == true
}

/**
 * Extension manifest structure (subset of Mornye's manifest.json).
 */
@Serializable
data class ExtensionManifest(
    /** Extension ID. */
    val id: String,

    /** Display name. */
    val name: String,

    /** Version. */
    val version: String,

    /** Description. */
    val description: String,

    /** Author. */
    val author: String,

    /** Required Mornye API version. */
    val apiVersion: String,

    /** Capabilities this extension provides. */
    val capabilities: List<String> = emptyList(),

    /** Supported audio formats. */
    val formats: List<String> = emptyList(),

    /** Supported quality tiers. */
    val quality: List<String> = emptyList(),

    /** Whether authentication is required. */
    val requiresAuth: Boolean = false,

    /** Authentication configuration. */
    val auth: AuthConfig? = null,

    /** Settings schema for user configuration. */
    val settings: List<SettingSchema> = emptyList(),

    /** Provider-specific metadata. */
    val provider: ProviderMetadata? = null,
)

/** Authentication configuration from manifest. */
@Serializable
data class AuthConfig(
    /** Type of authentication: "oauth", "apikey", "session", "manual". */
    val type: String,

    /** OAuth authorization URL (for OAuth type). */
    val authUrl: String? = null,

    /** OAuth token URL (for OAuth type). */
    val tokenUrl: String? = null,

    /** OAuth scopes (for OAuth type). */
    val scopes: List<String> = emptyList(),

    /** Client ID (for OAuth type). */
    val clientId: String? = null,

    /** Whether PKCE is required. */
    val pkce: Boolean = false,

    /** Custom callback scheme for desktop/Android. */
    val callbackScheme: String? = null,

    /** Manual authentication instructions. */
    val instructions: String? = null,
)

/** Setting schema from manifest. */
@Serializable
data class SettingSchema(
    val key: String,
    val type: String, // "string", "boolean", "select", "password"
    val label: String,
    val description: String? = null,
    val default: String? = null,
    val options: List<String> = emptyList(),
    val required: Boolean = false,
)

/** Provider metadata from manifest. */
@Serializable
data class ProviderMetadata(
    /** Provider's homepage. */
    val website: String? = null,

    /** Provider's API documentation. */
    val docs: String? = null,

    /** Whether provider supports lossless. */
    val lossless: Boolean = false,

    /** Whether provider supports Hi-Res. */
    val hires: Boolean = false,

    /** Whether provider supports Dolby Atmos. */
    val atmos: Boolean = false,

    /** Maximum concurrent downloads. */
    val maxConcurrentDownloads: Int = 1,

    /** Rate limit info. */
    val rateLimit: String? = null,
)
