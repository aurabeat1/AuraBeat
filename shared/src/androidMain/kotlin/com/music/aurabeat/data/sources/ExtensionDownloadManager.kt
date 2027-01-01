package com.music.aurabeat.data.sources

import android.content.Context
import com.music.aurabeat.data.Http
import com.music.aurabeat.data.TrackLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Manages download-capable Mornye extensions.
 *
 * Handles:
 * - Discovering extensions from the official registry
 * - Installing/updating .sflx packages
 * - Validating extension manifests for download capability
 * - Tracking provider health and authentication status
 * - Coordinating with the download queue
 */
class ExtensionDownloadManager(private val context: Context) {

    private val TAG = "aurabeat"

    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()

    /** Storage directory for installed .sflx packages. */
    private val extensionsDir: File by lazy {
        File(context.filesDir, "mornye_extensions").apply { mkdirs() }
    }

    /** SharedPreferences for extension metadata. */
    private val prefs: android.content.SharedPreferences by lazy {
        context.getSharedPreferences("mornye_extensions", Context.MODE_PRIVATE)
    }

    /** HTTP client for downloads. */
    private val httpClient = Http.client.newBuilder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    // ---- State ----

    private val _providers = MutableStateFlow<Map<String, DownloadProvider>>(emptyMap())
    val providers: StateFlow<Map<String, DownloadProvider>> = _providers.asStateFlow()

    private val _selectedProviderId = MutableStateFlow<String?>(null)
    val selectedProviderId: StateFlow<String?> = _selectedProviderId.asStateFlow()

    /** Currently pending download request awaiting authentication. */
    private val pendingDownload = AtomicReference<PendingDownloadRequest?>(null)

    // ---- Initialization ----

    init {
        loadInstalledExtensions()
    }

    /**
     * Loads installed extensions from disk.
     */
    private fun loadInstalledExtensions() {
        val installed = mutableMapOf<String, DownloadProvider>()
        extensionsDir.listFiles { it.extension.equals("sflx", ignoreCase = true) }
            ?.forEach { file ->
                try {
                    val contents = SflxPackageLoader.loadFromFile(file)
                    val manifest = parseManifest(contents.manifest)
                    if (manifest.hasDownloadCapability) {
                        val provider = createProviderFromManifest(file, manifest)
                        installed[provider.id] = provider
                        TrackLog.d(TAG, "Loaded download provider: ${provider.name} (${provider.id})")
                    } else {
                        TrackLog.d(TAG, "Extension ${file.name} does not support downloads")
                    }
                } catch (e: Exception) {
                    TrackLog.e(TAG, "Failed to load extension ${file.name}: ${e.message}", e)
                }
            }
        _providers.value = installed
        refreshProviderHealth()
    }

    /**
     * Parses the extension manifest into our typed model.
     */
    private fun parseManifest(manifest: org.json.JSONObject): ExtensionManifest {
        return try {
            json.decodeFromString<ExtensionManifest>(manifest.toString())
        } catch (e: Exception) {
            TrackLog.w(TAG, "Failed to parse manifest, using defaults: ${e.message}")
            ExtensionManifest(
                id = manifest.optString("id", "unknown"),
                name = manifest.optString("name", "Unknown"),
                version = manifest.optString("version", "1.0.0"),
                description = manifest.optString("description", ""),
                author = manifest.optString("author", ""),
                apiVersion = manifest.optString("apiVersion", "1.0"),
                capabilities = manifest.optJSONArray("capabilities")?.toStringList() ?: emptyList(),
                formats = manifest.optJSONArray("formats")?.toStringList() ?: emptyList(),
                quality = manifest.optJSONArray("quality")?.toStringList() ?: emptyList(),
                requiresAuth = manifest.optBoolean("requiresAuth", false),
                auth = manifest.optJSONObject("auth")?.let { parseAuthConfig(it) },
                settings = manifest.optJSONArray("settings")?.let { parseSettings(it) } ?: emptyList(),
                provider = manifest.optJSONObject("provider")?.let { parseProviderMetadata(it) },
            )
        }
    }

    private fun org.json.JSONArray.toStringList(): List<String> = (0 until length()).mapNotNull { optString(it).takeIf { it.isNotBlank() } }

    private fun parseAuthConfig(obj: org.json.JSONObject): AuthConfig = AuthConfig(
        type = obj.optString("type", "manual"),
        authUrl = obj.optString("authUrl", null).takeIf { it.isNotBlank() },
        tokenUrl = obj.optString("tokenUrl", null).takeIf { it.isNotBlank() },
        scopes = obj.optJSONArray("scopes")?.toStringList() ?: emptyList(),
        clientId = obj.optString("clientId", null).takeIf { it.isNotBlank() },
        pkce = obj.optBoolean("pkce", false),
        callbackScheme = obj.optString("callbackScheme", null).takeIf { it.isNotBlank() },
        instructions = obj.optString("instructions", null).takeIf { it.isNotBlank() },
    )

    private fun parseSettings(arr: org.json.JSONArray): List<SettingSchema> = (0 until arr.length()).mapNotNull { i ->
        arr.optJSONObject(i)?.let { obj ->
            SettingSchema(
                key = obj.optString("key", "").takeIf { it.isNotBlank() } ?: return@mapNotNull null,
                type = obj.optString("type", "string"),
                label = obj.optString("label", ""),
                description = obj.optString("description", null).takeIf { it.isNotBlank() },
                default = obj.optString("default", null).takeIf { it.isNotBlank() },
                options = obj.optJSONArray("options")?.toStringList() ?: emptyList(),
                required = obj.optBoolean("required", false),
            )
        }
    }

    private fun parseProviderMetadata(obj: org.json.JSONObject): ProviderMetadata = ProviderMetadata(
        website = obj.optString("website", null).takeIf { it.isNotBlank() },
        docs = obj.optString("docs", null).takeIf { it.isNotBlank() },
        lossless = obj.optBoolean("lossless", false),
        hires = obj.optBoolean("hires", false),
        atmos = obj.optBoolean("atmos", false),
        maxConcurrentDownloads = obj.optInt("maxConcurrentDownloads", 1),
        rateLimit = obj.optString("rateLimit", null).takeIf { it.isNotBlank() },
    )

    /**
     * Creates a DownloadProvider from an installed .sflx file and manifest.
     */
    private fun createProviderFromManifest(sflxFile: File, manifest: ExtensionManifest): DownloadProvider {
        val authState = loadAuthState(manifest.id)
        return DownloadProvider(
            id = manifest.id,
            name = manifest.name,
            version = manifest.version,
            description = manifest.description,
            author = manifest.author,
            sflxPath = sflxFile.absolutePath,
            manifest = manifest,
            authState = authState,
            status = ProviderStatus.UNKNOWN,
            installedAt = prefs.getLong("${manifest.id}_installed", System.currentTimeMillis()),
            lastHealthCheck = prefs.getLong("${manifest.id}_health", 0),
        )
    }

    // ---- Public API ----

    /**
     * Refreshes the extension registry and shows available download providers.
     */
    suspend fun refreshRegistry(): Result<List<ExtensionInfo>> = withContext(Dispatchers.IO) {
        try {
            val providers = ExtensionRepository.getDownloadProviders()
            Result.Success(providers)
        } catch (e: Exception) {
            Result.Failure(e)
        }
    }

    /**
     * Installs or updates an extension from the registry.
     */
    suspend fun installExtension(info: ExtensionInfo): Result<DownloadProvider> = mutex.withLock {
        return@withLock withContext(Dispatchers.IO) {
            try {
                // Download the .sflx file
                val targetFile = File(extensionsDir, "${info.id}.sflx")
                val downloaded = downloadSflx(info.downloadUrl, targetFile, info.sha256)
                if (!downloaded) {
                    return@withContext Result.Failure(IllegalStateException("Download failed or checksum mismatch"))
                }

                // Load and validate the package
                val contents = SflxPackageLoader.loadFromFile(targetFile)
                val manifest = parseManifest(contents.manifest)

                // Verify it has download capability
                if (!manifest.hasDownloadCapability) {
                    targetFile.delete()
                    return@withContext Result.Failure(IllegalStateException("Extension does not support downloads"))
                }

                // Verify API version compatibility
                if (!isApiCompatible(manifest.apiVersion)) {
                    targetFile.delete()
                    return@withContext Result.Failure(IllegalStateException(
                        "Extension requires Mornye API ${manifest.apiVersion}, but this version is not supported"
                    ))
                }

                // Create provider
                val provider = createProviderFromManifest(targetFile, manifest)
                _providers.update { it + (provider.id to provider) }
                saveProvider(provider)

                TrackLog.i(TAG, "Installed download provider: ${provider.name}")
                Result.Success(provider)
            } catch (e: Exception) {
                TrackLog.e(TAG, "Failed to install extension ${info.id}: ${e.message}", e)
                Result.Failure(e)
            }
        }
    }

    /**
     * Uninstalls an extension.
     */
    suspend fun uninstallExtension(providerId: String): Boolean = mutex.withLock {
        return@withLock withContext(Dispatchers.IO) {
            val provider = _providers.value[providerId]
            provider?.let {
                File(it.sflxPath).delete()
                clearAuthState(providerId)
                prefs.edit().remove("${providerId}_installed").remove("${providerId}_health").apply()
                _providers.update { it - providerId }
                if (_selectedProviderId.value == providerId) {
                    _selectedProviderId.value = null
                }
                TrackLog.i(TAG, "Uninstalled download provider: $providerId")
                true
            } ?: false
        }
    }

    /**
     * Selects a provider for downloads.
     */
    fun selectProvider(providerId: String?) {
        if (providerId != null && !_providers.value.containsKey(providerId)) {
            return
        }
        _selectedProviderId.value = providerId
    }

    /**
     * Gets the currently selected provider.
     */
    fun getSelectedProvider(): DownloadProvider? {
        _selectedProviderId.value?.let { _providers.value[it] }
    }

    /**
     * Checks health of all installed providers.
     */
    suspend fun refreshProviderHealth() = withContext(Dispatchers.IO) {
        val updated = _providers.value.mapValues { (id, provider) ->
            val health = checkProviderHealth(provider)
            provider.copy(status = health.status, lastHealthCheck = System.currentTimeMillis())
        }
        _providers.value = updated
        updated.forEach { (id, p) ->
            prefs.edit().putLong("${id}_health", p.lastHealthCheck).apply()
        }
    }

    /**
     * Initiates a download through the selected provider.
     *
     * Returns immediately; the actual download is queued via DownloadService.
     * If authentication is required, this will trigger the browser flow.
     */
    suspend fun startDownload(song: com.music.aurabeat.data.model.Song, quality: DownloadQuality): Result<Unit> {
        val provider = getSelectedProvider() ?: return Result.Failure(IllegalStateException("No download provider selected"))

        if (provider.status == ProviderStatus.OFFLINE) {
            return Result.Failure(IllegalStateException("Provider is offline"))
        }

        if (provider.manifest.requiresAuth && provider.authState != AuthState.VERIFIED) {
            // Trigger authentication flow
            return initiateAuthentication(provider, song, quality)
        }

        // Queue the download through the existing download system
        queueDownload(provider, song, quality)
        Result.Success(Unit)
    }

    /**
     * Initiates browser-based authentication for a provider.
     */
    private suspend fun initiateAuthentication(
        provider: DownloadProvider,
        song: com.music.aurabeat.data.model.Song,
        quality: DownloadQuality,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val authConfig = provider.manifest.auth ?: return Result.Failure(IllegalStateException("Auth required but no config"))

        val authUrl = when (authConfig.type) {
            "oauth" -> buildOAuthUrl(provider, authConfig)
            "session" -> buildSessionAuthUrl(provider)
            else -> authConfig.instructions?.let { Result.Failure(IllegalStateException("Manual auth required: $it")) }
                ?: Result.Failure(IllegalStateException("Unsupported auth type: ${authConfig.type}"))
        }

        if (authUrl is Result.Failure) return authUrl

        // Store pending download to resume after auth
        pendingDownload.set(PendingDownloadRequest(
            providerId = provider.id,
            song = song,
            quality = quality,
            timestamp = System.currentTimeMillis(),
        ))

        // Launch browser
        launchAuthBrowser(authUrl.getOrThrow(), provider)

        Result.Success(Unit)
    }

    /**
     * Builds OAuth authorization URL.
     */
    private fun buildOAuthUrl(provider: DownloadProvider, authConfig: AuthConfig): String {
        val baseUrl = authConfig.authUrl ?: return "about:blank"
        val clientId = authConfig.clientId ?: return "about:blank"
        val redirectUri = authConfig.callbackScheme ?: "aurabeat://auth/${provider.id}"
        val scopes = authConfig.scopes.joinToString(" ")
        val state = generateState()

        return "$baseUrl?response_type=code&client_id=$clientId&redirect_uri=${redirectUri}&scope=$scopes&state=$state" +
            (if (authConfig.pkce) "&code_challenge=${generateCodeChallenge()}&code_challenge_method=S256" else "")
    }

    /**
     * Builds session-based auth URL (for providers like Mornye's ZarzSession).
     */
    private suspend fun buildSessionAuthUrl(provider: DownloadProvider): Result<String> {
        // For Mornye extensions with signedSession, use the session bridge
        val bridge = MornyeSessionBridge("mornye@5.6.0")
        return try {
            Result.Success(bridge.verificationUrl().await())
        } catch (e: Exception) {
            Result.Failure(e)
        }
    }

    /**
     * Launches the system browser for authentication.
     */
    private fun launchAuthBrowser(url: String, provider: DownloadProvider) {
        val context = this.context
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            TrackLog.e(TAG, "Failed to launch auth browser: ${e.message}", e)
        }
    }

    /**
     * Handles the authentication callback (called from Activity/Deep Link).
     */
    suspend fun handleAuthCallback(uri: android.net.Uri): Result<Unit> = withContext(Dispatchers.IO) {
        val providerId = uri.getQueryParameter("provider") ?: uri.pathSegments?.firstOrNull()
            ?: return Result.Failure(IllegalStateException("No provider in callback"))

        val provider = _providers.value[providerId] ?: return Result.Failure(IllegalStateException("Provider not found: $providerId"))

        val authConfig = provider.manifest.auth ?: return Result.Failure(IllegalStateException("No auth config"))

        return@withContext when (authConfig.type) {
            "oauth" -> handleOAuthCallback(provider, uri)
            "session" -> handleSessionCallback(provider, uri)
            else -> Result.Failure(IllegalStateException("Unsupported auth type for callback"))
        }
    }

    /**
     * Handles OAuth callback with authorization code.
     */
    private suspend fun handleOAuthCallback(provider: DownloadProvider, uri: android.net.Uri): Result<Unit> {
        val code = uri.getQueryParameter("code") ?: return Result.Failure(IllegalStateException("No authorization code"))
        val state = uri.getQueryParameter("state")
        val error = uri.getQueryParameter("error")

        if (error != null) {
            return Result.Failure(IllegalStateException("OAuth error: $error"))
        }

        // Validate state
        val expectedState = prefs.getString("${provider.id}_oauth_state", null)
        if (expectedState != null && state != expectedState) {
            return Result.Failure(IllegalStateException("Invalid OAuth state"))
        }

        // Exchange code for token
        val authConfig = provider.manifest.auth!!
        val tokenUrl = authConfig.tokenUrl ?: return Result.Failure(IllegalStateException("No token URL"))
        val clientId = authConfig.clientId ?: return Result.Failure(IllegalStateException("No client ID"))
        val redirectUri = authConfig.callbackScheme ?: "aurabeat://auth/${provider.id}"

        val body = "grant_type=authorization_code&code=$code&redirect_uri=$redirectUri&client_id=$clientId"
        val request = Request.Builder()
            .url(tokenUrl)
            .post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()

        return@withContext try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.Failure(IllegalStateException("Token exchange failed: HTTP ${response.code}"))
                }
                val responseBody = response.body?.string() ?: return@withContext Result.Failure(IllegalStateException("Empty token response"))
                val tokenData = json.decodeFromString<OAuthTokenResponse>(responseBody)

                // Save tokens
                saveAuthState(provider.id, AuthState.VERIFIED, tokenData.accessToken, tokenData.refreshToken, tokenData.expiresIn)

                // Update provider
                _providers.update { it + (provider.id to provider.copy(authState = AuthState.VERIFIED)) }

                // Resume pending download
                resumePendingDownload()

                Result.Success(Unit)
            }
        } catch (e: Exception) {
            Result.Failure(e)
        }
    }

    /**
     * Handles session-based callback (ZarzSession grant).
     */
    private suspend fun handleSessionCallback(provider: DownloadProvider, uri: android.net.Uri): Result<Unit> {
        val grant = uri.getQueryParameter("grant") ?: uri.toString().takeIf { it.startsWith("gr_") }
            ?: return Result.Failure(IllegalStateException("No grant in callback"))

        val bridge = MornyeSessionBridge("mornye@5.6.0")
        bridge.init("mornye@5.6.0")

        return@withContext try {
            bridge.completeGrant(grant).await()
            saveAuthState(provider.id, AuthState.VERIFIED, null, null, null)
            _providers.update { it + (provider.id to provider.copy(authState = AuthState.VERIFIED)) }
            resumePendingDownload()
            Result.Success(Unit)
        } catch (e: Exception) {
            Result.Failure(e)
        }
    }

    /**
     * Resumes a pending download after authentication.
     */
    private fun resumePendingDownload() {
        val pending = pendingDownload.getAndSet(null)
        pending?.let { req ->
            val provider = _providers.value[req.providerId]
            provider?.let { queueDownload(it, req.song, req.quality) }
        }
    }

    /**
     * Queues a download through the existing DownloadService.
     */
    private fun queueDownload(provider: DownloadProvider, song: com.music.aurabeat.data.model.Song, quality: DownloadQuality) {
        // The actual download is handled by the existing DownloadService
        // We attach provider metadata to the song for the download pipeline
        val taggedSong = song.copy(
            playbackSource = "Download: ${provider.name}",
            playbackSourceId = provider.id,
        )
        com.music.aurabeat.download.Downloads.enqueue(context, taggedSong, provider.id)
    }

    // ---- Health Checks ----

    /**
     * Checks health of a single provider.
     */
    private suspend fun checkProviderHealth(provider: DownloadProvider): ProviderHealthResult = withContext(Dispatchers.IO) {
        // Try to initialize the JS host to verify the extension loads
        try {
            val contents = SflxPackageLoader.loadFromFile(File(provider.sflxPath))
            val host = MornyeJsHost(
                context = context,
                extensionId = provider.id,
                manifest = contents.manifest,
                jsCode = contents.jsCode,
                userSettings = emptyMap(),
                sessionBridge = MornyeSessionBridge("mornye@5.6.0"),
            )
            host.init().await()

            val health = host.health().await()
            host.close()

            when (health) {
                is SourceHealth.Ok -> ProviderHealthResult(ProviderStatus.ONLINE, health.message)
                is SourceHealth.Rejected -> ProviderHealthResult(ProviderStatus.AUTH_REQUIRED, health.reason)
                is SourceHealth.Unreachable -> ProviderHealthResult(ProviderStatus.OFFLINE, health.reason)
            }
        } catch (e: Exception) {
            ProviderHealthResult(ProviderStatus.ERROR, e.message ?: "Unknown error")
        }
    }

    // ---- Persistence ----

    private fun saveProvider(provider: DownloadProvider) {
        prefs.edit()
            .putLong("${provider.id}_installed", provider.installedAt)
            .putLong("${provider.id}_health", provider.lastHealthCheck)
            .apply()
    }

    private fun saveAuthState(providerId: String, state: AuthState, accessToken: String?, refreshToken: String?, expiresIn: Int?) {
        val key = "${providerId}_auth"
        val authData = AuthStateData(state, accessToken, refreshToken, expiresIn, System.currentTimeMillis())
        prefs.edit().putString(key, json.encodeToString(authData)).apply()
    }

    private fun loadAuthState(providerId: String): AuthState {
        val key = "${providerId}_auth"
        val jsonStr = prefs.getString(key, null) ?: return AuthState.NONE
        return try {
            json.decodeFromString<AuthStateData>(jsonStr).state
        } catch (e: Exception) {
            AuthState.NONE
        }
    }

    private fun clearAuthState(providerId: String) {
        prefs.edit().remove("${providerId}_auth").apply()
    }

    // ---- Utilities ----

    private fun downloadSflx(url: String, target: File, expectedSha256: String): Boolean {
        val request = Request.Builder().url(url).build()
        return try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use false
                val sink = FileOutputStream(target)
                response.body?.byteStream()?.copyTo(sink)
                sink.close()

                // Verify checksum
                val digest = MessageDigest.getInstance("SHA-256")
                target.inputStream().use { input ->
                    val buffer = ByteArray(8192)
                    var len: Int
                    while (input.read(buffer).also { len = it } != -1) {
                        digest.update(buffer, 0, len)
                    }
                }
                val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actualSha256.equals(expectedSha256, ignoreCase = true)) {
                    target.delete()
                    TrackLog.e(TAG, "Checksum mismatch for ${target.name}: expected $expectedSha256, got $actualSha256")
                    return false
                }
                true
            }
        } catch (e: Exception) {
            target.delete()
            TrackLog.e(TAG, "Download failed: ${e.message}", e)
            false
        }
    }

    private fun isApiCompatible(required: String): Boolean {
        // Simple version comparison - in practice, use semantic versioning
        return true // For now, assume compatible
    }

    private fun generateState(): String = java.util.UUID.randomUUID().toString()

    private fun generateCodeChallenge(): String {
        val verifier = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(java.security.SecureRandom().also { it.nextBytes(ByteArray(32)) }.let { it.generateSeed(32) })
        return java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
    }
}

// ---- Data Classes ----

/**
 * A download-capable Mornye extension provider.
 */
@Serializable
data class DownloadProvider(
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val author: String,
    val sflxPath: String,
    val manifest: ExtensionManifest,
    val authState: AuthState = AuthState.NONE,
    val status: ProviderStatus = ProviderStatus.UNKNOWN,
    val installedAt: Long = System.currentTimeMillis(),
    val lastHealthCheck: Long = 0,
) {
    /** Whether this provider is ready for downloads. */
    val isReady: Boolean
        get() = status == ProviderStatus.ONLINE && (manifest.requiresAuth.not() || authState == AuthState.VERIFIED)

    /** Human-readable status text. */
    val statusText: String
        get() = when (status) {
            ProviderStatus.ONLINE -> if (manifest.requiresAuth && authState != AuthState.VERIFIED) "Needs sign-in" else "Ready"
            ProviderStatus.AUTH_REQUIRED -> "Sign in required"
            ProviderStatus.OFFLINE -> "Offline"
            ProviderStatus.ERROR -> "Error"
            ProviderStatus.CHECKING -> "Checking..."
            else -> "Unknown"
        }

    /** Supported quality options from manifest. */
    val supportedQualities: List<String>
        get() = manifest.quality.ifEmpty { listOf("LOSSLESS", "HIGH", "STANDARD") }

    /** Supported formats from manifest. */
    val supportedFormats: List<String>
        get() = manifest.formats.ifEmpty { listOf("FLAC", "MP4", "WEBM") }
}

/**
 * Provider authentication state.
 */
enum class AuthState {
    NONE,          // No auth required or not started
    PENDING,       // Auth flow in progress
    VERIFIED,      // Successfully authenticated
    EXPIRED,       // Token expired, needs refresh
    FAILED,        // Auth failed
}

/**
 * Provider operational status.
 */
enum class ProviderStatus {
    UNKNOWN,
    CHECKING,
    ONLINE,
    OFFLINE,
    AUTH_REQUIRED,
    ERROR,
}

/**
 * Result of a health check.
 */
data class ProviderHealthResult(
    val status: ProviderStatus,
    val message: String,
)

/**
 * Persisted auth state data.
 */
@Serializable
data class AuthStateData(
    val state: AuthState,
    val accessToken: String? = null,
    val refreshToken: String? = null,
    val expiresIn: Int? = null,
    val timestamp: Long = System.currentTimeMillis(),
)

/**
 * OAuth token response.
 */
@Serializable
data class OAuthTokenResponse(
    val accessToken: String,
    val tokenType: String,
    val expiresIn: Int,
    val refreshToken: String? = null,
    val scope: String? = null,
)

/**
 * Pending download request awaiting authentication.
 */
data class PendingDownloadRequest(
    val providerId: String,
    val song: com.music.aurabeat.data.model.Song,
    val quality: com.music.aurabeat.data.settings.DownloadQuality,
    val timestamp: Long,
)

/**
 * Result wrapper for operations.
 */
sealed class Result<out T> {
    data class Success<out T>(val value: T) : Result<T>()
    data class Failure(val exception: Throwable) : Result<Nothing>()

    companion object {
        fun <T> Success(value: T) = Success(value)
        fun <T> Failure(exception: Throwable) = Failure(exception)
    }

    fun getOrThrow(): T = when (this) {
        is Success -> value
        is Failure -> throw exception
    }
}

private fun <T> Result<T>.isSuccess: Boolean = this is Success<T>
private fun <T> Result<T>.isFailure: Boolean = this is Failure
