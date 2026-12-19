package com.music.aurabeat.ui.haptics

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import platform.Foundation.NSError
import platform.UIKit.UIImpactFeedbackGenerator
import platform.UIKit.UIImpactFeedbackStyle

actual class Haptics {

    actual fun play(haptic: Haptic) {
        val style = when (haptic) {
            Haptic.Tick -> UIImpactFeedbackStyle.UIImpactFeedbackStyleLight
            Haptic.Tap, Haptic.Select, Haptic.ToggleOff, Haptic.SkipPrevious, Haptic.Pause ->
                UIImpactFeedbackStyle.UIImpactFeedbackStyleMedium
            Haptic.ToggleOn, Haptic.SkipNext, Haptic.Resume, Haptic.Expand ->
                UIImpactFeedbackStyle.UIImpactFeedbackStyleRigid
        }
        UIImpactFeedbackGenerator(style).impactOccurred()
    }
}

private val IosHaptics = Haptics()

@Composable
actual fun rememberHaptics(): Haptics = IosHaptics