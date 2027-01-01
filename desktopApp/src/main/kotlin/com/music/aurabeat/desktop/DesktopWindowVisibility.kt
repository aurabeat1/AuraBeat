package com.music.aurabeat.desktop

import java.awt.Desktop
import java.awt.EventQueue
import java.awt.Frame
import java.awt.Window
import java.awt.desktop.AppReopenedListener
import java.io.File
import java.lang.ref.WeakReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Whether the window is on screen, and what closing it means. */
internal object DesktopWindowVisibility {

    private val _visible = MutableStateFlow(true)

    /** What the window's own `visible` is driven from. */
    val visible: StateFlow<Boolean> = _visible

    /** Whether a close should hide rather than quit. */
    @Volatile
    var keepRunningWhenClosed: Boolean = false

    private var windowRef: WeakReference<Window>? = null
    private var isListenerInstalled = false

    /** Attaches the active Compose window so show() can bring it to the foreground. */
    fun attachWindow(window: Window) {
        windowRef = WeakReference(window)
    }

    /** The app's window, while it is open. */
    internal val window: Window? get() = windowRef?.get()

    /**
     * Installs system-level reopen hooks (e.g. macOS Dock click when window is closed).
     */
    fun install() {
        if (isListenerInstalled) return
        isListenerInstalled = true

        if (DesktopPlatform.isMac && Desktop.isDesktopSupported()) {
            runCatching {
                val desktop = Desktop.getDesktop()
                if (desktop.isSupported(Desktop.Action.APP_EVENT_REOPENED)) {
                    desktop.addAppEventListener(AppReopenedListener {
                        EventQueue.invokeLater {
                            DesktopTrackLog.log("AppReopenedEvent received from macOS Dock")
                            show()
                        }
                    })
                    DesktopTrackLog.log("DesktopWindowVisibility: AppReopenedListener registered")
                }
            }.onFailure {
                DesktopTrackLog.log("DesktopWindowVisibility: failed to register AppReopenedListener: ${it.message}")
            }
        }

        // Register URI scheme on Windows (only needs to be done once per user)
        if (DesktopPlatform.isWindows) {
            registerUriScheme()
        }
    }

    /**
     * Registers the aurabeat:// URI scheme in Windows Registry (HKCU).
     * This allows the app to receive OAuth/session callbacks from the browser.
     */
    private fun registerUriScheme() {
        if (!DesktopPlatform.isWindows) return
        
        try {
            // Check if already registered
            val checkCmd = listOf("reg", "query", "HKCU\\Software\\Classes\\aurabeat")
            val checkProcess = ProcessBuilder(checkCmd).start()
            if (checkProcess.waitFor() == 0) {
                return // Already registered
            }

            val exePath = getExecutablePath()
            if (exePath.isNullOrBlank()) {
                DesktopTrackLog.w("aurabeat", "Could not determine executable path for URI registration")
                return
            }

            val commands = listOf(
                listOf("reg", "add", "HKCU\\Software\\Classes\\aurabeat", "/ve", "/d", "URL:AuraBeat Auth", "/f"),
                listOf("reg", "add", "HKCU\\Software\\Classes\\aurabeat", "/v", "URL Protocol", "/d", "", "/f"),
                listOf("reg", "add", "HKCU\\Software\\Classes\\aurabeat\\DefaultIcon", "/ve", "/d", "$exePath,0", "/f"),
                listOf("reg", "add", "HKCU\\Software\\Classes\\aurabeat\\shell\\open\\command", "/ve", "/d", "\"$exePath\" \"%1\"", "/f"),
            )

            for (cmd in commands) {
                val pb = ProcessBuilder(cmd)
                pb.redirectErrorStream = true
                val process = pb.start()
                val output = process.inputStream.reader().readText()
                if (process.waitFor() != 0) {
                    DesktopTrackLog.w("aurabeat", "Registry command failed: ${cmd.joinToString(" ")}\n$output")
                }
            }

            DesktopTrackLog.i("aurabeat", "Registered aurabeat:// URI scheme")
        } catch (e: Exception) {
            DesktopTrackLog.w("aurabeat", "Failed to register URI scheme: ${e.message}")
        }
    }

    /**
     * Gets the path to the running executable.
     */
    private fun getExecutablePath(): String? {
        return try {
            // Try to get from system property first (set by launcher)
            System.getProperty("aurabeat.exe.path")?.takeIf { it.isNotBlank() }
                // Fall back to java.home for jpackage'd apps
                ?: System.getProperty("java.home")?.let { "$it/bin/java.exe" }?.takeIf { File(it).exists() }
                // Last resort: check common install locations
                ?: System.getenv("APPDIR")?.let { "$it/AuraBeat.exe" }?.takeIf { File(it).exists() }
        } catch (e: Exception) {
            null
        }
    }

    /** Puts the window away while something else stands in for it — the mini player. */
    fun hide() {
        DesktopWindowMode.exit()
        _visible.value = false
    }

    /** Brings the window back — from the Dock, tray menu, or the icon itself. */
    fun show() {
        // The mini player only ever stands in for this window: whatever brings it back — the Dock,
        // the tray, the mini player's own close — puts the mini player away.
        if (DesktopMiniWindow.open.value) {
            DesktopMiniWindow.open.value = false
            DesktopTrayMenu.refresh()
        }
        _visible.value = true
        EventQueue.invokeLater {
            val win = windowRef?.get()
            if (win != null) {
                if (win is Frame && (win.extendedState and Frame.ICONIFIED) != 0) {
                    win.extendedState = win.extendedState and Frame.ICONIFIED.inv()
                }
                win.isVisible = true
                win.toFront()
                win.requestFocus()
            }
            if (DesktopPlatform.isMac) {
                runCatching {
                    if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.APP_REQUEST_FOREGROUND)) {
                        Desktop.getDesktop().requestForeground(true)
                    }
                }
                DesktopMacFrame.activateApp()
            }
        }
    }

    /**
     * Handles the window's close request.
     * @return true when the caller should end the application; false when the
     */
    fun onCloseRequest(): Boolean {
        if (!keepRunningWhenClosed) return true
        // A window put away full-screen comes back full-screen with nothing on it, which reads as
        // the app having broken rather than as it having been hidden.
        DesktopWindowMode.exit()
        _visible.value = false
        DesktopTrackLog.log("window closed to the tray; playback continues")
        return false
    }
}

