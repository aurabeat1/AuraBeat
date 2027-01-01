package com.music.aurabeat.data.sources

import kotlinx.coroutines.flow.StateFlow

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
        @Volatile
        var INSTANCE: ExtensionDownloadManager? = null
            private set
    }
}