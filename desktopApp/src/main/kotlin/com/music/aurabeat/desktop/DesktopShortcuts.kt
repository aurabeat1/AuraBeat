package com.music.aurabeat.desktop

import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyCombination
import com.music.aurabeat.desktop.DesktopWindowMode
import com.music.aurabeat.desktop.DesktopTrackLog

/**
 * Handles global keyboard shortcuts for the desktop window.
 * Invoked on every key event before the page, whether or not anything on it has focus.
 */
object DesktopShortcuts {

    @Volatile
    var handler: ((KeyEvent) -> Boolean)? = null

    fun install() {
        handler = { event ->
            when {
                // Ctrl+W: close window (hide to tray)
                event.key == Key.W && event.isCtrlPressed -> {
                    DesktopTrackLog.d("shortcut", "Ctrl+W pressed")
                    DesktopWindowVisibility.hide()
                    true
                }
                // Ctrl+M: minimize window
                event.key == Key.M && event.isCtrlPressed -> {
                    DesktopTrackLog.d("shortcut", "Ctrl+M pressed")
                    DesktopWindowVisibility.hide()
                    true
                }
                // F11: toggle fullscreen
                event.key == Key.F11 -> {
                    DesktopTrackLog.d("shortcut", "F11 pressed")
                    DesktopWindowMode.toggleMaximized()
                    true
                }
                // Escape: exit fullscreen
                event.key == Key.Escape && DesktopWindowMode.maximized.value -> {
                    DesktopTrackLog.d("shortcut", "Escape pressed (exit fullscreen)")
                    DesktopWindowMode.toggleMaximized()
                    true
                }
                else -> false
            }
        }
    }
}