package com.music.aurabeat.data.sources

import com.music.aurabeat.data.settings.DownloadQuality
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

/**
 * Manages download-capable Mornye extensions.
 * Platform-specific implementations should provide the actual logic.
 */
expect class ExtensionDownloadManager {

    val providers: StateFlow<Map<String, DownloadProvider>>

    val selectedProviderId: StateFlow<String?>

    suspend fun refreshRegistry(): Result<List<ExtensionInfo>>

    suspend fun installExtension(info: ExtensionInfo): Result<DownloadProvider>

    suspend fun uninstallExtension(providerId: String): Boolean

    fun selectProvider(providerId: String?)

    fun getSelectedProvider(): DownloadProvider?

    suspend fun refreshProviderHealth()

    suspend fun startDownload(song: com.music.aurabeat.data.model.Song, quality: DownloadQuality): Result<Unit>

    suspend fun handleAuthCallback(uri: java.net.URI): Result<Unit>

    companion object {
        var INSTANCE: ExtensionDownloadManager?
    }
}

/**
 * Information about an available extension from the registry.
 */
@Serializable
data class ExtensionInfo(
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val author: String,
    val downloadUrl: String,
    val sha256: String,
    val hasDownloadCapability: Boolean = true,
)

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
 * Extension manifest metadata.
 */
@Serializable
data class ExtensionManifest(
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val author: String,
    val apiVersion: String,
    val capabilities: List<String> = emptyList(),
    val formats: List<String> = emptyList(),
    val quality: List<String> = emptyList(),
    val requiresAuth: Boolean = false,
    val auth: AuthConfig? = null,
    val settings: List<SettingSchema> = emptyList(),
    val provider: ProviderMetadata? = null,
) {
    val hasDownloadCapability: Boolean
        get() = capabilities.contains("download") || capabilities.contains("downloads")
}

/**
 * Authentication configuration for an extension.
 */
@Serializable
data class AuthConfig(
    val type: String = "manual",
    val authUrl: String? = null,
    val tokenUrl: String? = null,
    val scopes: List<String> = emptyList(),
    val clientId: String? = null,
    val pkce: Boolean = false,
    val callbackScheme: String? = null,
    val instructions: String? = null,
)

/**
 * Setting schema for extension configuration.
 */
@Serializable
data class SettingSchema(
    val key: String,
    val type: String = "string",
    val label: String = "",
    val description: String? = null,
    val default: String? = null,
    val options: List<String> = emptyList(),
    val required: Boolean = false,
)

/**
 * Provider metadata from manifest.
 */
@Serializable
data class ProviderMetadata(
    val website: String? = null,
    val docs: String? = null,
    val lossless: Boolean = false,
    val hires: Boolean = false,
    val atmos: Boolean = false,
    val maxConcurrentDownloads: Int = 1,
    val rateLimit: String? = null,
)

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
 * Result wrapper for operations.
 */
sealed class Result<out T> {
    data class Success<out T>(val value: T) : Result<T>()
    data class Failure(val exception: String) : Result<Nothing>()

    companion object {
        fun <T> success(value: T): Result<T> = Result.Success(value)
        fun <T> failure(exception: Throwable): Result<T> = Result.Failure(exception.message ?: exception.toString())
    }

    fun getOrThrow(): T = when (this) {
        is Success -> value
        is Failure -> throw RuntimeException(exception)
    }
}

