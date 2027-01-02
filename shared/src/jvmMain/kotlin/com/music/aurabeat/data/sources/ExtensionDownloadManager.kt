package com.music.aurabeat.data.sources

import com.music.aurabeat.data.model.Song
import com.music.aurabeat.data.settings.DownloadQuality
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * JVM actual implementation of ExtensionDownloadManager.
 * This is a stub for the shared module's JVM target.
 * The desktopApp module uses its own DesktopExtensionDownloadManager directly.
 */
actual class ExtensionDownloadManager internal constructor() {

    actual companion object {
        @Volatile
        actual var INSTANCE: ExtensionDownloadManager? = null
    }

    private val _providers = MutableStateFlow<Map<String, DownloadProvider>>(emptyMap())
    actual val providers: StateFlow<Map<String, DownloadProvider>> = _providers.asStateFlow()

    private val _selectedProviderId = MutableStateFlow<String?>(null)
    actual val selectedProviderId: StateFlow<String?> = _selectedProviderId.asStateFlow()

    actual suspend fun refreshRegistry(): Result<List<ExtensionInfo>> = Result.Failure("Use DesktopExtensionDownloadManager on desktop")

    actual suspend fun installExtension(info: ExtensionInfo): Result<DownloadProvider> = Result.Failure("Use DesktopExtensionDownloadManager on desktop")

    actual suspend fun uninstallExtension(providerId: String): Boolean = false

    actual fun selectProvider(providerId: String?) {
        _selectedProviderId.update { providerId }
    }

    actual fun getSelectedProvider(): DownloadProvider? {
        return _selectedProviderId.value?.let { _providers.value[it] }
    }

    actual suspend fun refreshProviderHealth() {
        // No-op for stub
    }

    actual suspend fun startDownload(song: Song, quality: DownloadQuality): Result<Unit> = Result.Failure("Use DesktopExtensionDownloadManager on desktop")

    actual suspend fun handleAuthCallback(uri: java.net.URI): Result<Unit> = Result.Failure("Use DesktopExtensionDownloadManager on desktop")
}