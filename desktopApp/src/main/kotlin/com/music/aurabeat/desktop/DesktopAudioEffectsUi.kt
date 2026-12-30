package com.music.aurabeat.desktop

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.music.aurabeat.ui.components.AudioEffectsControls

/**
 * Desktop settings dialog exposing all 10 shared audio effects via [AudioEffectsControls].
 */
@Composable
internal fun DesktopAudioEffectsDialog(onDismiss: () -> Unit) {
    val settings by DesktopAudioEffectsSettings.settings.collectAsState()

    DesktopDialogPanel(onDismiss = onDismiss, maxWidth = 600) {
        Row(
            Modifier.fillMaxWidth().padding(start = panelInset(22.dp), end = panelInset(18.dp), top = 18.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    DesktopStrings["audio_effects", "Audio effects"],
                    style = MaterialTheme.typography.titleLarge,
                    color = Color.White,
                )
                Text(
                    DesktopStrings["audio_effects_subtitle", "8D Spatial, 3D Binaural, Dolby-style, Bass, Shimmer, Doppler & more"],
                    style = MaterialTheme.typography.bodySmall,
                    color = DesktopSecondary,
                )
            }
        }

        Column(
            Modifier
                .then(desktopPanelBody(cardMax = 560.dp))
                .verticalScroll(rememberScrollState())
                .padding(horizontal = panelInset(22.dp), vertical = 14.dp),
        ) {
            AudioEffectsControls(
                settings = settings,
                onChange = DesktopAudioEffectsSettings::setSettings,
            )
        }

        Row(Modifier.fillMaxWidth().padding(horizontal = panelInset(20.dp), vertical = 14.dp)) {
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onDismiss) { Text(DesktopStrings["done", "Done"], color = Color.White) }
        }
    }
}
