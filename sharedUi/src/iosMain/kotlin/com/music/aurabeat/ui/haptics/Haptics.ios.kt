package com.music.aurabeat.ui.haptics

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import platform.CoreHaptics.CHHapticEngine
import platform.CoreHaptics.CHHapticEvent
import platform.CoreHaptics.CHHapticEventType
import platform.CoreHaptics.CHHapticPattern
import platform.CoreHaptics.CHHapticPatternPlayer
import platform.Foundation.NSError
import platform.Foundation.NSObject
import platform.UIKit.UIImpactFeedbackGenerator
import platform.UIKit.UIImpactFeedbackStyle

actual class Haptics {
    private var engine: CHHapticEngine? = null
    private var engineScope = CoroutineScope(Job() + Dispatchers.Default)
    private var engineReady = false

    init {
        initEngine()
    }

    private fun initEngine() {
        engineScope.launch {
            try {
                engine = CHHapticEngine()
                if (engine != null) {
                    engine!!.startAndReturnError { error: NSError? ->
                        if (error == null) {
                            engineReady = true
                        } else {
                            // Fall back to UIImpactFeedbackGenerator
                            engine = null
                        }
                    }
                }
            } catch (e: Exception) {
                // CHHapticEngine not available, fall back
                engine = null
            }
        }
    }

    actual fun play(haptic: Haptic) {
        // Try CHHapticEngine first for complex patterns
        if (engineReady && engine != null && haptic.needsPattern()) {
            playPattern(haptic)
        } else {
            // Fall back to UIImpactFeedbackGenerator for simple haptics
            playSimple(haptic)
        }
    }

    private fun playPattern(haptic: Haptic) {
        engineScope.launch {
            try {
                val pattern = createPattern(haptic)
                val player = engine!!.makePlayerAndReturnError(pattern) { error: NSError?, player: CHHapticPatternPlayer? ->
                    if (error == null) {
                        player?.startAtTimeAndReturnError(CHHapticTimeImmediate, { error: NSError? ->
                            // Pattern played
                        })
                    }
                }
            } catch (e: Exception) {
                // Fall back to simple
                playSimple(haptic)
            }
        }
    }

    private fun createPattern(haptic: Haptic): CHHapticPattern {
        val events = mutableListOf<CHHapticEvent>()
        var time = 0.0

        val patternEvents = when (haptic) {
            Haptic.Tick -> listOf(Pair(0.0, CHHapticEventType.Transient, 0.3, 0.5))
            Haptic.Tap -> listOf(Pair(0.0, CHHapticEventType.Transient, 0.7, 0.8))
            Haptic.Select -> listOf(
                Pair(0.0, CHHapticEventType.Transient, 0.4, 0.6),
                Pair(0.02, CHHapticEventType.Transient, 0.8, 0.9)
            )
            Haptic.ToggleOn -> listOf(
                Pair(0.0, CHHapticEventType.Transient, 0.4, 0.5),
                Pair(0.015, CHHapticEventType.Transient, 0.9, 1.0)
            )
            Haptic.ToggleOff -> listOf(
                Pair(0.0, CHHapticEventType.Transient, 0.8, 0.9),
                Pair(0.015, CHHapticEventType.Transient, 0.3, 0.4)
            )
            Haptic.SkipNext -> listOf(
                Pair(0.0, CHHapticEventType.Transient, 0.4, 0.5),
                Pair(0.018, CHHapticEventType.Transient, 0.6, 0.7),
                Pair(0.036, CHHapticEventType.Transient, 0.8, 0.9)
            )
            Haptic.SkipPrevious -> listOf(
                Pair(0.0, CHHapticEventType.Transient, 0.8, 0.9),
                Pair(0.018, CHHapticEventType.Transient, 0.6, 0.7),
                Pair(0.036, CHHapticEventType.Transient, 0.4, 0.5)
            )
            Haptic.Resume -> listOf(
                Pair(0.0, CHHapticEventType.Transient, 0.5, 0.6),
                Pair(0.025, CHHapticEventType.Transient, 0.9, 1.0)
            )
            Haptic.Pause -> listOf(
                Pair(0.0, CHHapticEventType.Transient, 0.9, 1.0),
                Pair(0.025, CHHapticEventType.Transient, 0.4, 0.5)
            )
            Haptic.Expand -> listOf(
                Pair(0.0, CHHapticEventType.Transient, 0.3, 0.4),
                Pair(0.012, CHHapticEventType.Transient, 0.5, 0.6),
                Pair(0.024, CHHapticEventType.Transient, 0.7, 0.8)
            )
            else -> emptyList()
        }

        patternEvents.forEach { (timeOffset, type, intensity, sharpness) ->
            events.add(CHHapticEvent(type, time + timeOffset, intensity = intensity, sharpness = sharpness))
        }

        return CHHapticPattern(events) { error: NSError? ->
            // Pattern creation completed
        }
    }

    private fun playSimple(haptic: Haptic) {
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

private fun Haptic.needsPattern(): Boolean {
    return this != Haptic.Tick && this != Haptic.Tap
}

private val IosHaptics = Haptics()

@Composable
actual fun rememberHaptics(): Haptics = IosHaptics

