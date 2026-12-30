package com.music.aurabeat.desktop

import com.music.aurabeat.playback.AudioEffectsSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Persistence and reactive state for all 10 cross-platform audio effects on Desktop,
 * mirroring [DesktopReverbSettings].
 */
internal object DesktopAudioEffectsSettings {

    private val persistence = DesktopPersistence()

    private val _settings = MutableStateFlow(
        AudioEffectsSettings.decode(persistence.string(KEY_SETTINGS, "")),
    )

    val settings: StateFlow<AudioEffectsSettings> = _settings

    fun setSettings(value: AudioEffectsSettings) {
        val clamped = value.clamped()
        _settings.value = clamped
        persistence.saveString(KEY_SETTINGS, clamped.encode())
    }

    private const val KEY_SETTINGS = "audio_effects"
}
