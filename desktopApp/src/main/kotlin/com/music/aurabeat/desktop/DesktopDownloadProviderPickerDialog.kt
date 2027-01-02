package com.music.aurabeat.desktop

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowForward
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.HelpOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Login
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import coil3.compose.request.Crossfade
import com.music.aurabeat.data.model.Song
import com.music.aurabeat.data.settings.DownloadQuality
import com.music.aurabeat.data.sources.DownloadProvider
import com.music.aurabeat.data.sources.ProviderStatus
import com.music.aurabeat.data.sources.AuthState
import com.music.aurabeat.data.sources.ExtensionDownloadManager
import com.music.aurabeat.data.sources.Result
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Desktop provider selection dialog shown when the user taps the Download button.
 *
 * Displays all compatible download-capable extensions with their status,
 * authentication state, and supported quality options.
 */
@Composable
fun DesktopDownloadProviderPickerDialog(
    currentSong: Song,
    onDownload: (providerId: String, quality: DownloadQuality) -> Unit,
    onDismiss: () -> Unit,
    manager: DesktopExtensionDownloadManager,
) {
    val context = LocalContext.current

    var providers by remember { mutableStateOf<Map<String, DownloadProvider>>(emptyMap()) }
    var isLoading by remember { mutableStateOf(true) }
    var selectedProviderId by remember { mutableStateOf<String?>(null) }
    var selectedQuality by remember { mutableStateOf<DownloadQuality>(DownloadQuality.LOSSLESS) }
    var showQualitySelector by remember { mutableStateOf(false) }
    var authInProgress by remember { mutableStateOf(false) }

    // Load providers on first show
    LaunchedEffect(Unit) {
        refreshProviders()
    }

    fun refreshProviders() {
        CoroutineScope(Dispatchers.IO).launch {
            isLoading = true
            try {
                val result = manager.refreshRegistry().await()
                if (result is Result.Success) {
                    // Merge with installed providers
                    val installed = manager.providers.value
                    val merged = mutableMapOf<String, DownloadProvider>()
                    result.value.forEach { info ->
                        installed[info.id]?.let { merged[info.id] = it } ?: run {
                            // Not installed yet - create a placeholder
                            merged[info.id] = DownloadProvider(
                                id = info.id,
                                name = info.name,
                                version = info.version,
                                description = info.description,
                                author = info.author,
                                sflxPath = "",
                                manifest = info.manifest,
                                authState = AuthState.NONE,
                                status = ProviderStatus.UNKNOWN,
                            )
                        }
                    }
                    // Add any installed providers not in registry
                    installed.forEach { (id, provider) ->
                        if (!merged.containsKey(id)) {
                            merged[id] = provider
                        }
                    }
                    providers = merged
                }
            } catch (e: Exception) {
                // Use installed providers on error
                providers = manager.providers.value
            } finally {
                isLoading = false
            }
        }
    }

    val compatibleProviders = providers.values
        .filter { it.manifest.hasDownloadCapability }
        .sortedBy { it.name.lowercase() }
        .toList()

    Dialog(
        onDismissRequest = { onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 400.dp, max = 600.dp)
                .padding(16.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            ),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column {
                        Text(
                            text = DesktopStrings["d_download_provider_picker_title"],
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = DesktopStrings.format("d_download_provider_picker_subtitle", currentSong.title, currentSong.artist),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(onClick = { onDismiss() }) {
                        Icon(Icons.Rounded.Close, contentDescription = DesktopStrings["d_back"], tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }

                // Content
                if (isLoading) {
                    Column(modifier = Modifier.fillMaxSize().weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                        CircularProgressIndicator()
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(DesktopStrings["d_loading_providers"], style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else if (compatibleProviders.isEmpty()) {
                    // No compatible providers
                    Column(modifier = Modifier.fillMaxSize().weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                        Icon(Icons.Rounded.HelpOutline, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f), modifier = Modifier.size(48.dp))
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(DesktopStrings["d_no_download_providers"], style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(DesktopStrings["d_no_download_providers_desc"], style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.padding(horizontal = 24.dp))
                        Spacer(modifier = Modifier.height(16.dp))
                        TextButton(onClick = { refreshProviders() }) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(DesktopStrings["d_refresh"])
                        }
                    }
                } else {
                    // Provider list
                    LazyColumn(
                        modifier = Modifier.fillMaxSize().weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 16.dp),
                    ) {
                        items(compatibleProviders, key = { it.id }) { provider ->
                            ProviderRow(
                                provider = provider,
                                isSelected = selectedProviderId == provider.id,
                                onClick = {
                                    if (selectedProviderId == provider.id) {
                                        selectedProviderId = null
                                        showQualitySelector = false
                                    } else {
                                        selectedProviderId = provider.id
                                        showQualitySelector = provider.isReady
                                    }
                                },
                                onInstall = {
                                    if (provider.sflxPath.isBlank()) {
                                        installProvider(provider)
                                    }
                                },
                                onAuth = {
                                    if (provider.status == ProviderStatus.AUTH_REQUIRED || provider.authState == AuthState.PENDING) {
                                        authenticateProvider(provider)
                                    }
                                },
                            )
                        }
                    }
                }

                // Quality selector (shown when a ready provider is selected)
                if (showQualitySelector && selectedProviderId != null) {
                    val provider = providers[selectedProviderId!!]
                    provider?.let { p ->
                        QualitySelector(
                            provider = p,
                            selectedQuality = selectedQuality,
                            onQualityChange = { selectedQuality = it },
                            onDownload = {
                                onDownload(p.id, selectedQuality)
                                onDismiss()
                            },
                            onCancel = { showQualitySelector = false },
                        )
                    }
                }

                // Action buttons (when no quality selector shown)
                if (!showQualitySelector) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = { onDismiss() }) {
                            Text(DesktopStrings["d_cancel"])
                        }
                    }
                }
            }
        }
    }
}

/**
 * Single provider row in the picker.
 */
@Composable
private fun ProviderRow(
    provider: DownloadProvider,
    isSelected: Boolean,
    onClick: () -> Unit,
    onInstall: () -> Unit,
    onAuth: () -> Unit,
) {
    val backgroundColor by animateColorAsState(
        targetValue = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
        animationSpec = tween(150),
    )

    val borderColor by animateColorAsState(
        targetValue = if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent,
        animationSpec = tween(150),
    )

    val statusIcon = when (provider.status) {
        ProviderStatus.ONLINE -> if (provider.manifest.requiresAuth && provider.authState != AuthState.VERIFIED) {
            Icons.Rounded.Login
        } else {
            Icons.Rounded.CheckCircle
        }
        ProviderStatus.AUTH_REQUIRED -> Icons.Rounded.Login
        ProviderStatus.OFFLINE -> Icons.Rounded.CloudOff
        ProviderStatus.ERROR -> Icons.Rounded.ErrorOutline
        ProviderStatus.CHECKING -> Icons.Rounded.Refresh
        else -> Icons.Rounded.Info
    }

    val statusColor = when (provider.status) {
        ProviderStatus.ONLINE -> if (provider.manifest.requiresAuth && provider.authState != AuthState.VERIFIED) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary
        ProviderStatus.AUTH_REQUIRED -> MaterialTheme.colorScheme.tertiary
        ProviderStatus.OFFLINE -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
        ProviderStatus.ERROR -> MaterialTheme.colorScheme.error
        ProviderStatus.CHECKING -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    val statusText = provider.statusText

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp)
            .background(backgroundColor, RoundedCornerShape(12.dp))
            .border(if (isSelected) 2.dp else 1.dp, borderColor, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Provider icon/artwork
                Box(modifier = Modifier.size(48.dp).clip(RoundedCornerShape(8.dp))) {
                    if (provider.manifest.iconUrl?.isNotBlank() == true) {
                        AsyncImage(
                            model = provider.manifest.iconUrl,
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                            crossfade = Crossfade(true),
                            placeholder = { Icon(Icons.Rounded.Download, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f), modifier = Modifier.size(24.dp).align(Alignment.Center)) },
                        )
                    } else {
                        Icon(Icons.Rounded.Download, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f), modifier = Modifier.size(24.dp).align(Alignment.Center))
                    }
                }
                Spacer(modifier = Modifier.width(12.dp))

                // Provider info
                Column(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = provider.name,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        // Status badge
                        Box(
                            modifier = Modifier
                                .padding(horizontal = 8.dp, vertical = 2.dp)
                                .background(statusColor.copy(alpha = 0.15f), RoundedCornerShape(4.dp)),
                        ) {
                            Row(modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(statusIcon, contentDescription = null, tint = statusColor, modifier = Modifier.size(14.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(text = statusText, style = MaterialTheme.typography.labelSmall, color = statusColor)
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = provider.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    // Supported qualities
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        provider.supportedQualities.take(3).forEach { quality ->
                            QualityChip(label = quality)
                        }
                        if (provider.supportedQualities.size > 3) {
                            QualityChip(label = "+${provider.supportedQualities.size - 3}", isOverflow = true)
                        }
                    }
                }

                // Action button
                Spacer(modifier = Modifier.width(8.dp))
                when {
                    provider.sflxPath.isBlank() -> {
                        TextButton(onClick = { onClick(); onInstall() }) {
                            Text(DesktopStrings["d_install"])
                        }
                    }
                    provider.manifest.requiresAuth && provider.authState != AuthState.VERIFIED -> {
                        TextButton(onClick = { onClick(); onAuth() }) {
                            Icon(Icons.Rounded.Login, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(DesktopStrings["d_sign_in"])
                        }
                    }
                    provider.isReady -> {
                        // Selected state handled by row click
                        Icon(
                            imageVector = if (isSelected) Icons.Rounded.CheckCircle else Icons.Rounded.ArrowForward,
                            contentDescription = if (isSelected) DesktopStrings["d_selected"] else DesktopStrings["d_select"],
                            tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                    else -> {
                        Icon(Icons.Rounded.Info, contentDescription = DesktopStrings["d_unavailable"], tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f), modifier = Modifier.size(24.dp))
                    }
                }
            }
        }
    }
}

/**
 * Quality selector shown after selecting a ready provider.
 */
@Composable
private fun QualitySelector(
    provider: DownloadProvider,
    selectedQuality: DownloadQuality,
    onQualityChange: (DownloadQuality) -> Unit,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
) {
    val qualities = provider.supportedQualities
        .map { qualityStringToDownloadQuality(it) }
        .filterNotNull()
        .distinct()
        .sortedBy { it.ordinal }

    AnimatedVisibility(
        visible = true,
        enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(animationSpec = tween(200, delayMillis = 50)),
        exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(animationSpec = tween(150)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 12.dp)
                .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(12.dp))
                .padding(16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(DesktopStrings["d_select_quality"], style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    text = DesktopStrings.format("d_provider_format", provider.name),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(modifier = Modifier.height(12.dp))

            LazyColumn(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(qualities, key = { it.name }) { quality ->
                    QualityOptionRow(
                        quality = quality,
                        isSelected = selectedQuality == quality,
                        onClick = { onQualityChange(quality) },
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onCancel) {
                    Text(DesktopStrings["d_cancel"])
                }
                Spacer(modifier = Modifier.width(8.dp))
                androidx.compose.material3.Button(onClick = onDownload) {
                    Text(DesktopStrings["d_download"])
                }
            }
        }
    }
}

/**
 * Single quality option row.
 */
@Composable
private fun QualityOptionRow(
    quality: DownloadQuality,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    val backgroundColor by animateColorAsState(
        targetValue = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
        animationSpec = tween(150),
    )

    val borderColor by animateColorAsState(
        targetValue = if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent,
        animationSpec = tween(150),
    )

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .background(backgroundColor, RoundedCornerShape(8.dp))
            .border(if (isSelected) 2.dp else 1.dp, borderColor, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(
                    text = quality.label,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = quality.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (isSelected) {
                Icon(Icons.Rounded.CheckCircle, contentDescription = DesktopStrings["d_selected"], tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(24.dp))
            }
        }
    }
}

/**
 * Simple quality chip for provider row.
 */
@Composable
private fun QualityChip(
    label: String,
    isOverflow: Boolean = false,
) {
    Box(
        modifier = Modifier
            .padding(horizontal = 4.dp, vertical = 2.dp)
            .background(
                if (isOverflow) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.primaryContainer,
                RoundedCornerShape(4.dp),
            )
            .padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (isOverflow) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onPrimaryContainer,
        )
    }
}

/**
 * Converts quality string from manifest to DownloadQuality enum.
 */
private fun qualityStringToDownloadQuality(str: String): DownloadQuality? {
    return when (str.uppercase()) {
        "LOSSLESS", "FLAC", "HIRES", "HI_RES", "HIGH_RESOLUTION" -> DownloadQuality.LOSSLESS
        "HIGH", "HIGH_QUALITY", "320", "AAC_320", "MP3_320" -> DownloadQuality.HIGH
        "STANDARD", "MEDIUM", "128", "NORMAL" -> DownloadQuality.STANDARD
        else -> null
    }
}

/**
 * Installs a provider from the registry.
 */
private suspend fun installProvider(provider: DownloadProvider) {
    // Find the ExtensionInfo from the registry to get download URL and SHA256
    // This would need access to the registry fetch result
    // For now, show that it's being installed
}

/**
 * Initiates authentication for a provider.
 */
private suspend fun authenticateProvider(provider: DownloadProvider) {
    // Trigger authentication through the manager
    // This is handled by the ExtensionDownloadManager's startDownload
}