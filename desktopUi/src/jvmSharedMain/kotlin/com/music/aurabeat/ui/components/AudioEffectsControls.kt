package com.music.aurabeat.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.music.aurabeat.playback.AudioEffectId
import com.music.aurabeat.playback.AudioEffectsSettings
import kotlin.math.roundToInt

/**
 * Shared Compose Multiplatform controls for all 10 AuraBeat audio effects.
 * Used identically on Android, iOS (`SettingsSheet`), and Desktop (`DesktopAudioEffectsDialog`).
 */
@Composable
fun AudioEffectsControls(
    settings: AudioEffectsSettings,
    onChange: (AudioEffectsSettings) -> Unit,
    dolbyAtmosActive: Boolean = false,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Quick curated preset chips
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            FilterChip(
                selected = !settings.isAnyEnabled,
                onClick = { onChange(AudioEffectsSettings.DEFAULT) },
                label = { Text("Off") },
            )
            FilterChip(
                selected = settings == AudioEffectsSettings.PRESET_HEADPHONE_3D,
                onClick = { onChange(AudioEffectsSettings.PRESET_HEADPHONE_3D) },
                label = { Text("Headphone 3D") },
            )
            FilterChip(
                selected = settings == AudioEffectsSettings.PRESET_CINEMA,
                onClick = { onChange(AudioEffectsSettings.PRESET_CINEMA) },
                label = { Text("Cinema") },
            )
            FilterChip(
                selected = settings == AudioEffectsSettings.PRESET_BASS_CLARITY,
                onClick = { onChange(AudioEffectsSettings.PRESET_BASS_CLARITY) },
                label = { Text("Bass + Clarity") },
            )
            FilterChip(
                selected = settings == AudioEffectsSettings.PRESET_DREAMY,
                onClick = { onChange(AudioEffectsSettings.PRESET_DREAMY) },
                label = { Text("Dreamy") },
            )
        }

        if (dolbyAtmosActive && settings.isAnySpatialEnabled) {
            Text(
                text = "Spatial effects are paused while Dolby Atmos plays natively.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(vertical = 2.dp),
            )
        }

        Spacer(Modifier.height(2.dp))

        AudioEffectId.entries.forEachIndexed { index, id ->
            val p = settings[id]
            val pausedByAtmos = dolbyAtmosActive && id.isSpatial && p.enabled
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(width = 30.dp, height = 24.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(
                                if (p.enabled && !pausedByAtmos) {
                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)
                                } else {
                                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = id.code,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = if (p.enabled && !pausedByAtmos) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }

                    Column(Modifier.weight(1f)) {
                        Text(
                            text = id.title,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = if (p.enabled) FontWeight.SemiBold else FontWeight.Medium,
                        )
                        Text(
                            text = if (pausedByAtmos) "Paused for Dolby Atmos" else id.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    Switch(
                        checked = p.enabled,
                        onCheckedChange = { on -> onChange(settings.withEnabled(id, on)) },
                        colors = SwitchDefaults.colors(
                            checkedTrackColor = MaterialTheme.colorScheme.primary,
                            checkedBorderColor = MaterialTheme.colorScheme.primary,
                        ),
                    )
                }

                AnimatedVisibility(visible = p.enabled) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 40.dp, end = 4.dp, bottom = 8.dp),
                    ) {
                        EffectSliderRow(
                            label = "Intensity",
                            value = p.intensity,
                            readout = "${(p.intensity * 100).roundToInt()}%",
                            onValueChange = { v ->
                                onChange(settings.withIntensity(id, (v * 100).roundToInt() / 100f))
                            },
                        )
                        if (id.hasSpeedControl) {
                            val speedLabel = when (id) {
                                AudioEffectId.BINAURAL_3D -> "Position"
                                AudioEffectId.SHIMMER_REVERB -> "Shimmer"
                                else -> "Speed"
                            }
                            EffectSliderRow(
                                label = speedLabel,
                                value = p.speed,
                                readout = when (id) {
                                    AudioEffectId.BINAURAL_3D -> {
                                        val deg = ((p.speed * 2f - 1f) * 75f).roundToInt()
                                        if (deg == 0) "Center" else if (deg < 0) "L ${-deg}°" else "R $deg°"
                                    }
                                    else -> "${(p.speed * 100).roundToInt()}%"
                                },
                                onValueChange = { v ->
                                    onChange(settings.withSpeed(id, (v * 100).roundToInt() / 100f))
                                },
                            )
                        }
                    }
                }

                if (index < AudioEffectId.entries.lastIndex) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (settings.isAnyEnabled) "${settings.activeCount} active" else "All effects off",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = { onChange(AudioEffectsSettings.DEFAULT) },
                enabled = settings.isAnyEnabled,
            ) {
                Text("Reset all")
            }
        }
    }
}

@Composable
private fun EffectSliderRow(
    label: String,
    value: Float,
    readout: String,
    onValueChange: (Float) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = readout,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Medium,
            )
        }
        Slider(
            value = value.coerceIn(0f, 1f),
            onValueChange = onValueChange,
            valueRange = 0f..1f,
        )
    }
}
