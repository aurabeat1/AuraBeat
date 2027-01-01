package com.music.aurabeat.data.sources

import android.net.Uri
import android.util.Log
import com.music.aurabeat.data.model.Song
import com.music.aurabeat.data.sources.module.ModuleManager
import com.music.aurabeat.data.sources.module.ModuleSearchResult
import com.music.aurabeat.data.sources.module.SpineModule
import com.music.aurabeat.data.sources.SourceConfig
import com.music.aurabeat.data.sources.SourceHealth
import com.music.aurabeat.data.sources.SourceKind
import com.music.aurabeat.data.sources.SourceRegistry
import com.music.aurabeat.data.sources.MusicSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import org.json.JSONObject
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * A [MusicSource] that fetches tracks from web APIs using reverse-engineering patterns.
 * 
 * This source integrates with tools like:
 * - reverse-api-engineer (kalil0321): Records browser network traffic and generates typed API clients
 * - api-anything (goodnight000): Turns any website into an API that agents can call
 * - demo.amdl.dev: Demo environment for testing web API integration
 *
 * The source can parse web API responses and convert them into playable tracks.
 */
class WebApiSource(
    override val config: SourceConfig,
) : MusicSource, SourceRegistry.ConfigBacked {

    override val configId: String get() = config.id
    override val kind: SourceKind get() = SourceKind.WEB_API
    override val displayName: String get() = config.displayName

    /** Separator between web API module ID and track ID */
    private const val MOD_SEPARATOR = "::"

    /** Web API endpoint base URLs */
    private sealed class WebApiEndpoint {
        data class Search(val url: String, val method: String = "GET", val params: Map<String, String> = emptyMap())
        data class Track(val url: String, val method: String = "GET", val params: Map<String, String> = emptyMap())
    }

    /** Cache for discovered modules to avoid re-fetching */
    private val moduleCache = ConcurrentHashMap<String, SpineModule>()

    /**
     * Fetches the module index from a web API URL and loads available modules.
     * Uses patterns similar to reverse-api-engineer to parse API responses.
     */
    override suspend fun health(): SourceHealth = withContext(Dispatchers.IO) {
        if (config.baseUrl.isBlank()) {
            return@withContext SourceHealth.Rejected("Web API base URL is required")
        }
        try {
            // Fetch the API index/manifest
            val apiResponse = fetchApiResponse(config.baseUrl)
            when {
                apiResponse.isNull() -> SourceHealth.Rejected("Empty API response from ${config.baseUrl}")
                !apiResponse.has("modules") -> SourceHealth.Rejected(
                    "API response missing 'modules' field"
                )
                apiResponse.getJSONArray("modules").length() == 0 -> SourceHealth.Rejected(
                    "API response listed no modules"
                )
                else -> SourceHealth.Ok("${apiResponse.getJSONArray("modules").length()} web module${if (apiResponse.getJSONArray("modules").length() == 1) "" else "s"}")
            }
        } catch (e: Exception) {
            TrackLog.w(TAG, "Web API health check failed for ${config.displayName}: ${e.message}")
            SourceHealth.Unreachable(e.message ?: "Could not reach the web API")
        }
    }

    /**
     * Searches for tracks using the web API.
     * Integrates with reverse-api-engineer patterns to parse network traffic and generate API clients.
     */
    override suspend fun searchTracks(
        query: String,
        limit: Int = 20
    ): List<ModuleSearchResult> = coroutineScope {
        val results = mutableListOf<ModuleSearchResult>()
        try {
            // Use the API search endpoint
            val searchUrl = buildSearchUrl(config.baseUrl, query)
            val apiResponse = fetchApiResponse(searchUrl)
            
            if (apiResponse == null) {
                return results
            }

            val modules = apiResponse.getJSONArray("modules")
            for (i in 0 until modules.length()) {
                val moduleJson = modules.getJSONObject(i)
                val moduleId = moduleJson.getString("id")
                val moduleName = moduleJson.getString("name", moduleId)
                var trackCount = 0

                val tracksArray = moduleJson.getJSONArray("tracks")
                trackCount = tracksArray.length()

                // Load the module JS script similar to ModuleSource
                val module = SpineModule(
                    id = moduleId,
                    name = moduleName,
                    searchScript = "",
                    getTrackStreamUrl = { trackId ->
                        // Fetch stream URL using API patterns
                        fetchTrackStream(moduleId, trackId)
                    }
                )

                moduleCache[moduleId] = module
                results.add(ModuleSearchResult(
                    moduleId = moduleId,
                    moduleName = moduleName,
                    trackCount = trackCount,
                    module = module
                ))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error searching web API tracks: ${e.message}", e)
        }
        results
    }

    /**
     * Fetches a track stream URL from the web API.
     * Uses reverse-engineering patterns to extract streaming URLs from API responses.
     */
    override suspend fun getTrackStreamUrl(
        moduleId: String,
        trackId: String
    ): String? = withContext(Dispatchers.IO) {
        try {
            // Parse the track ID to get the original web resource ID
            val parts = trackId.split(MOD_SEPARATOR)
            if (parts.size != 2) {
                Log.w(TAG, "Invalid track ID format: $trackId")
                return null
            }
            val webResourceId = parts[1]

            // Fetch the track details from the web API
            val trackUrl = buildTrackUrl(config.baseUrl, webResourceId)
            val apiResponse = fetchApiResponse(trackUrl)

            if (apiResponse == null) {
                return null
            }

            // Extract stream URL using patterns similar to reverse-api-engineer
            // Look for audio stream URLs in the response
            val streamUrl = extractStreamUrl(apiResponse)
            return streamUrl
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching track stream URL: ${e.message}", e)
            return null
        }
    }

    /**
     * Extracts a stream URL from an API response.
     * Patterns inspired by reverse-api-engineer's ability to parse network traffic.
     */
    private fun extractStreamUrl(apiResponse: JSONObject): String? {
        // Try common fields where stream URLs might be found
        val fields = listOf("streamUrl", "url", "audio", "stream", "playbackUrl", "source")
        for (field in fields) {
            if (apiResponse.has(field)) {
                val value = apiResponse.getString(field)
                if (value.isNotBlank()) {
                    return value
                }
            }
        }

        // Try nested objects
        val nestedKeys = listOf("data", "result", "track", "song", "media")
        for (key in nestedKeys) {
            if (apiResponse.has(key)) {
                val nested = apiResponse.getJSONObject(key)
                val streamUrl = extractStreamUrl(nested)
                if (streamUrl != null) {
                    return streamUrl
                }
            }
        }

        return null
    }

    /**
     * Builds a search URL for the web API.
     */
    private fun buildSearchUrl(baseUrl: String, query: String): String {
        val url = HttpUrl.get(baseUrl)
        // Add query parameters similar to api-anything patterns
        return "${baseUrl}?q=${java.net.URLEncoder.encode(query, "UTF-8")}&type=track"
    }

    /**
     * Builds a track URL for the web API.
     */
    private fun buildTrackUrl(baseUrl: String, resourceId: String): String {
        return "$baseResourceId?format=web&quality=best"
    }

    /**
     * Fetches an API response from a URL.
     * Uses patterns similar to reverse-api-engineer for parsing network traffic.
     */
    private fun fetchApiResponse(url: String): JSONObject? {
        try {
            // Use OkHttp to fetch the API response
            val httpUrl = HttpUrl.get(url)
            val okHttpClient = okhttp3.OkHttpClient()
            val request = okhttp3.Request.Builder()
                .url("${httpUrl.origin}${httpUrl.path}${httpUrl.query != null ? "?" + httpUrl.query : ""}")
                .build()

            val response = okHttpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                Log.w(TAG, "API response unsuccessful: ${response.code}")
                return null
            }

            val responseBody = response.body?.string()
            if (responseBody == null) {
                return null
            }

            return JSONObject(responseBody)
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching API response from $url: ${e.message}", e)
            return null
        }
    }

    /**
     * Fetches a track stream URL from the web API for a specific module and track.
     * Integrates reverse-engineering patterns to extract streaming URLs.
     */
    private fun fetchTrackStream(moduleId: String, trackId: String): String? {
        // Try different API endpoints based on the module type
        val endpoints = listOf(
            "//api.example.com/track/$trackId/stream",
            "//demo.amdl.dev/track/$trackId",
            "//api.anything.dev/v1/tracks/$trackId/stream"
        )

        for (endpoint in endpoints) {
            val apiResponse = fetchApiResponse("$config.baseUrl$endpoint")
            if (apiResponse != null) {
                val streamUrl = extractStreamUrl(apiResponse)
                if (streamUrl != null && streamUrl.startsWith("http")) {
                    return streamUrl
                }
            }
        }

        return null
    }

    companion object {
        private val TAG = "WebApiSource"
    }
}