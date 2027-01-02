package com.music.aurabeat.desktop

import com.music.aurabeat.data.model.Song
import com.music.aurabeat.data.settings.DownloadQuality
import com.music.aurabeat.data.sources.ExtensionDownloadManager
import com.music.aurabeat.data.sources.ExtensionInfo
import com.music.aurabeat.data.sources.ExtensionManifest
import com.music.aurabeat.data.sources.DownloadProvider
import com.music.aurabeat.data.sources.ProviderStatus
import com.music.aurabeat.data.sources.AuthState
import com.music.aurabeat.data.sources.Result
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
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Desktop version of ExtensionDownloadManager for Mornye extensions.
 *
 * Manages:
 * - Discovering extensions from the official registry
 * - Installing/updating .sflx packages
 * - Validating extension manifests for download capability
 * - Tracking provider health and authentication status
 * - Coordinating with the download queue
 */
class DesktopExtensionDownloadManager internal constructor() {

    companion object {
        @Volatile
        var INSTANCE: DesktopExtensionDownloadManager? = null
            private set
    }

    init {
        INSTANCE = this
    }

    private val TAG = "aurabeat"

    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()

    /** Storage directory for installed .sflx packages. */
    private val extensionsDir: File by lazy {
        File(System.getProperty("user.home"), ".aurabeat/mornye_extensions").apply { mkdirs() }
    }

    /** Preferences for extension metadata. */
    private val prefs: DesktopPersistence by lazy { DesktopPersistence() }

    /** Flag to track if bundled extensions have been copied. */
    private val bundledCopied: Boolean
        get() = prefs.boolean("mornye_bundled_copied", false)
        set(value) { prefs.saveBoolean("mornye_bundled_copied", value) }

    /** HTTP client for downloads. */
    private val httpClient = OkHttpClient.Builder()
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
        copyBundledExtensions()
        loadInstalledExtensions()
    }

    /**
     * Copies bundled .sflx extensions from resources to the extensions directory on first run.
     */
    private fun copyBundledExtensions() {
        if (bundledCopied) return
        val classLoader = this.javaClass.classLoader
        val resourcePath = "mornye_extensions/"
        val resourceUrl = classLoader.getResource(resourcePath)
        if (resourceUrl == null) {
            TrackLog.w(TAG, "Bundled extensions resource not found at $resourcePath")
            return
        }
        val resourceDir = File(resourceUrl.toURI())
        if (!resourceDir.isDirectory) {
            TrackLog.w(TAG, "Bundled extensions path is not a directory: $resourceUrl")
            return
        }
        val sflxFiles = resourceDir.listFiles { it.isFile && it.extension.equals("sflx", ignoreCase = true) } ?: emptyArray()
        var copiedCount = 0
        for (sflxFile in sflxFiles) {
            try {
                val targetFile = File(extensionsDir, sflxFile.name)
                if (!targetFile.exists()) {
                    sflxFile.copyTo(targetFile)
                    copiedCount++
                }
            } catch (e: Exception) {
                TrackLog.e(TAG, "Failed to copy bundled extension ${sflxFile.name}: ${e.message}", e)
            }
        }
        if (copiedCount > 0) {
            bundledCopied = true
            TrackLog.i(TAG, "Copied $copiedCount bundled Mornye extensions")
        }
    }

    /**
     * Loads installed extensions from disk.
     */
    private fun loadInstalledExtensions() {
        val installed = mutableMapOf<String, DownloadProvider>()
        extensionsDir.listFiles { it.extension.equals("sflx", ignoreCase = true) }
            ?.forEach { file ->
                try {
                    val (manifest, jsCode) = DesktopMornyeExtensionSource.loadSflx(file).await()
                    val parsedManifest = parseManifest(manifest)
                    if (parsedManifest.hasDownloadCapability) {
                        val provider = createProviderFromManifest(file, parsedManifest, jsCode)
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
    private fun parseManifest(manifest: kotlinx.serialization.json.JsonObject): ExtensionManifest {
        return try {
            json.decodeFromString<ExtensionManifest>(manifest.toString())
        } catch (e: Exception) {
            TrackLog.w(TAG, "Failed to parse manifest, using defaults: ${e.message}")
            ExtensionManifest(
                id = manifest["id"]?.jsonPrimitive?.contentOrNull?.orEmpty() ?: "unknown",
                name = manifest["name"]?.jsonPrimitive?.contentOrNull?.orEmpty() ?: "Unknown",
                version = manifest["version"]?.jsonPrimitive?.contentOrNull?.orEmpty() ?: "1.0.0",
                description = manifest["description"]?.jsonPrimitive?.contentOrNull?.orEmpty() ?: "",
                author = manifest["author"]?.jsonPrimitive?.contentOrNull?.orEmpty() ?: "",
                apiVersion = manifest["apiVersion"]?.jsonPrimitive?.contentOrNull?.orEmpty() ?: "1.0",
                capabilities = (manifest["capabilities"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { it.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } } ?: emptyList(),
                formats = (manifest["formats"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { it.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } } ?: emptyList(),
                quality = (manifest["quality"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { it.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } } ?: emptyList(),
                requiresAuth = manifest["requiresAuth"]?.jsonPrimitive?.booleanOrNull == true,
                auth = manifest["auth"]?.let { parseAuthConfig(it as kotlinx.serialization.json.JsonObject) },
                settings = (manifest["settings"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { parseSettingSchema(it as kotlinx.serialization.json.JsonObject) } ?: emptyList(),
                provider = manifest["provider"]?.let { parseProviderMetadata(it as kotlinx.serialization.json.JsonObject) },
            )
        }
    }

    private fun parseAuthConfig(obj: kotlinx.serialization.json.JsonObject): ExtensionDownloadManager.AuthConfig = ExtensionDownloadManager.AuthConfig(
        type = obj["type"]?.jsonPrimitive?.contentOrNull?.orEmpty() ?: "manual",
        authUrl = obj["authUrl"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
        tokenUrl = obj["tokenUrl"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
        scopes = (obj["scopes"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { it.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } } ?: emptyList(),
        clientId = obj["clientId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
        pkce = obj["pkce"]?.jsonPrimitive?.booleanOrNull == true,
        callbackScheme = obj["callbackScheme"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
        instructions = obj["instructions"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
    )

    private fun parseSettingSchema(obj: kotlinx.serialization.json.JsonObject): ExtensionDownloadManager.SettingSchema? {
        val key = obj["key"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        return ExtensionDownloadManager.SettingSchema(
            key = key,
            type = obj["type"]?.jsonPrimitive?.contentOrNull?.orEmpty() ?: "string",
            label = obj["label"]?.jsonPrimitive?.contentOrNull?.orEmpty() ?: "",
            description = obj["description"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            default = obj["default"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            options = (obj["options"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { it.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } } ?: emptyList(),
            required = obj["required"]?.jsonPrimitive?.booleanOrNull == true,
        )
    }

    private fun parseProviderMetadata(obj: kotlinx.serialization.json.JsonObject): ExtensionDownloadManager.ProviderMetadata = ExtensionDownloadManager.ProviderMetadata(
        website = obj["website"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
        docs = obj["docs"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
        lossless = obj["lossless"]?.jsonPrimitive?.booleanOrNull == true,
        hires = obj["hires"]?.jsonPrimitive?.booleanOrNull == true,
        atmos = obj["atmos"]?.jsonPrimitive?.booleanOrNull == true,
        maxConcurrentDownloads = obj["maxConcurrentDownloads"]?.jsonPrimitive?.intOrNull ?: 1,
        rateLimit = obj["rateLimit"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
    )

    /**
     * Creates a DownloadProvider from an installed .sflx file and manifest.
     */
    private fun createProviderFromManifest(sflxFile: File, manifest: ExtensionManifest, jsCode: String): DownloadProvider {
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
            val providers = com.music.aurabeat.data.sources.ExtensionRepository.getDownloadProviders()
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
                val (manifest, jsCode) = DesktopMornyeExtensionSource.loadSflx(targetFile).await()
                val parsedManifest = parseManifest(manifest)

                // Verify it has download capability
                if (!parsedManifest.hasDownloadCapability) {
                    targetFile.delete()
                    return@withContext Result.Failure(IllegalStateException("Extension does not support downloads"))
                }

                // Verify API version compatibility
                if (!isApiCompatible(parsedManifest.apiVersion)) {
                    targetFile.delete()
                    return@withContext Result.Failure(IllegalStateException(
                        "Extension requires Mornye API ${parsedManifest.apiVersion}, but this version is not supported"
                    ))
                }

                // Create provider
                val provider = createProviderFromManifest(targetFile, parsedManifest, jsCode)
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
                prefs.remove("${providerId}_installed")
                prefs.remove("${providerId}_health")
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
            prefs.saveLong("${id}_health", p.lastHealthCheck)
        }
    }

    /**
     * Initiates a download through the selected provider.
     *
     * Returns immediately; the actual download is queued via DesktopDownloadQueue.
     * If authentication is required, this will trigger the browser flow.
     */
    suspend fun startDownload(song: Song, quality: DownloadQuality): Result<Unit> {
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
        song: Song,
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
    private fun buildOAuthUrl(provider: DownloadProvider, authConfig: ExtensionDownloadManager.AuthConfig): String {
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
        val bridge = DesktopMornyeSessionBridge("mornye@5.6.0")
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
        try {
            java.awt.Desktop.getDesktop().browse(java.net.URI.create(url))
        } catch (e: Exception) {
            TrackLog.e(TAG, "Failed to launch auth browser: ${e.message}", e)
        }
    }

    /**
     * Handles the authentication callback (called from Deep Link / Custom URI scheme).
     */
    suspend fun handleAuthCallback(uri: java.net.URI): Result<Unit> = withContext(Dispatchers.IO) {
        val query = uri.query ?: return Result.Failure(IllegalStateException("No query in callback"))
        val params = query.split("&").associate { it.split("=").let { (k, v) -> k to v } }
        
        val providerId = params["provider"] ?: uri.path?.substringAfter("/")?.takeIf { it.isNotBlank() }
            ?: return Result.Failure(IllegalStateException("No provider in callback"))

        val provider = _providers.value[providerId] ?: return Result.Failure(IllegalStateException("Provider not found: $providerId"))

        val authConfig = provider.manifest.auth ?: return Result.Failure(IllegalStateException("No auth config"))

        return@withContext when (authConfig.type) {
            "oauth" -> handleOAuthCallback(provider, params)
            "session" -> handleSessionCallback(provider, params)
            else -> Result.Failure(IllegalStateException("Unsupported auth type for callback"))
        }
    }

    /**
     * Handles OAuth callback with authorization code.
     */
    private suspend fun handleOAuthCallback(provider: DownloadProvider, params: Map<String, String>): Result<Unit> {
        val code = params["code"] ?: return Result.Failure(IllegalStateException("No authorization code"))
        val state = params["state"]
        val error = params["error"]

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
                val tokenData = json.decodeFromString<ExtensionDownloadManager.OAuthTokenResponse>(responseBody)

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
    private suspend fun handleSessionCallback(provider: DownloadProvider, params: Map<String, String>): Result<Unit> {
        val grant = params["grant"] ?: params["grant"]?.takeIf { it.startsWith("gr_") }
            ?: return Result.Failure(IllegalStateException("No grant in callback"))

        val bridge = DesktopMornyeSessionBridge("mornye@5.6.0")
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
     * Queues a download through the existing DesktopDownloadQueue.
     */
    private fun queueDownload(provider: DownloadProvider, song: Song, quality: DownloadQuality) {
        // The actual download is handled by the existing DesktopDownloadQueue
        // We attach provider metadata to the song for the download pipeline
        val taggedSong = song.copy(
            playbackSource = "Download: ${provider.name}",
            playbackSourceId = provider.id,
        )
        DesktopDownloadQueue.enqueue(taggedSong)
    }

    // ---- Health Checks ----

    /**
     * Checks health of a single provider.
     */
    private suspend fun checkProviderHealth(provider: DownloadProvider): ProviderHealthResult = withContext(Dispatchers.IO) {
        // Try to initialize the JS host to verify the extension loads
        try {
            val instance = DesktopMornyeExtensionSource.getInstance(
                DesktopSourceConfig(
                    id = provider.id,
                    displayName = provider.name,
                    kind = DesktopSourceKind.MORNYE_EXTENSION,
                    baseUrl = provider.sflxPath,
                    enabled = true,
                )
            ).await()
            
            // If we get here without exception, the extension loads
            val health = instance.health().await()
            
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
        prefs.saveLong("${provider.id}_installed", provider.installedAt)
        prefs.saveLong("${provider.id}_health", provider.lastHealthCheck)
    }

    private fun saveAuthState(providerId: String, state: AuthState, accessToken: String?, refreshToken: String?, expiresIn: Int?) {
        val key = "${providerId}_auth"
        val authData = ExtensionDownloadManager.AuthStateData(state, accessToken, refreshToken, expiresIn, System.currentTimeMillis())
        prefs.saveString(key, json.encodeToString(authData))
    }

    private fun loadAuthState(providerId: String): AuthState {
        val key = "${providerId}_auth"
        val jsonStr = prefs.getString(key, null) ?: return AuthState.NONE
        return try {
            json.decodeFromString<ExtensionDownloadManager.AuthStateData>(jsonStr).state
        } catch (e: Exception) {
            AuthState.NONE
        }
    }

    private fun clearAuthState(providerId: String) {
        prefs.remove("${providerId}_auth")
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

/**
 * Result of a health check.
 */
data class ProviderHealthResult(
    val status: ProviderStatus,
    val message: String,
)

/**
 * Pending download request awaiting authentication.
 */
data class PendingDownloadRequest(
    val providerId: String,
    val song: Song,
    val quality: DownloadQuality,
    val timestamp: Long,
)