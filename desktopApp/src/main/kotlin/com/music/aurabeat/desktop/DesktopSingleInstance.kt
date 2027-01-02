package com.music.aurabeat.desktop

import com.music.aurabeat.data.TrackLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI

/**
 * Single-instance manager for Desktop AuraBeat.
 *
 * Handles:
 * - Preventing multiple instances on Windows/Linux
 * - Passing URI scheme callbacks (aurabeat://auth/*) to the running instance
 * - Registering the custom URI scheme in Windows Registry
 */
object DesktopSingleInstance {

    private const val PORT = 54321 // Unique port for AuraBeat single-instance communication
    private const val SCHEME = "aurabeat"
    private val TAG = "aurabeat-single"

    /** The callback URI received from the OS or another instance. */
    @Volatile
    var receivedUri: URI? = null

    /** Whether this is the primary instance. */
    @Volatile
    var isPrimaryInstance = false

    /** Called from main() before Compose application starts. */
    fun preStartup(args: Array<String>): Boolean {
        // Check for URI in command line arguments
        val uriArg = args.firstOrNull { it.startsWith("$SCHEME://") }
        if (uriArg != null) {
            try {
                receivedUri = URI(uriArg)
                TrackLog.d(TAG, "Launch URI: $receivedUri")
            } catch (e: Exception) {
                TrackLog.e(TAG, "Invalid launch URI: $uriArg", e)
            }
        }

        // Try to send URI to existing instance
        if (receivedUri != null && trySendToRunningInstance(receivedUri!!)) {
            TrackLog.i(TAG, "URI sent to existing instance, exiting secondary process")
            return false // Not primary, should exit
        }

        // Start server socket for this instance
        startSingleInstanceServer()
        isPrimaryInstance = true
        return true // Primary instance, continue startup
    }

    /** Attempts to send URI to an already running instance. */
    private fun trySendToRunningInstance(uri: URI): Boolean {
        return try {
            Socket(InetAddress.getByName("127.0.0.1"), PORT).use { socket ->
                socket.soTimeout = 2000
                PrintWriter(socket.getOutputStream(), true).println(uri.toString())
                // Read acknowledgment
                BufferedReader(InputStreamReader(socket.getInputStream())).readLine()
            }
            true
        } catch (e: Exception) {
            false // No instance listening
        }
    }

    /** Starts the server socket to listen for URIs from secondary instances. */
    private fun startSingleInstanceServer() {
        Thread({ // daemon thread
            try {
                ServerSocket(PORT, 50, InetAddress.getByName("127.0.0.1")).use { server ->
                    while (true) {
                        val client = server.accept()
                        Thread {
                            try {
                                client.soTimeout = 2000
                                BufferedReader(InputStreamReader(client.getInputStream())).use { reader ->
                                    val uriString = reader.readLine()
                                    if (!uriString.isNullOrBlank()) {
                                        try {
                                            val uri = URI(uriString)
                                            receivedUri = uri
                                            TrackLog.d(TAG, "Received URI from secondary instance: $uri")
                                            // Notify the download manager
                                            DesktopAuthCallbackHolder.uri = uri
                                            // Process immediately if manager is ready
                                            CoroutineScope(Dispatchers.IO).launch {
                                                DesktopExtensionDownloadManager.INSTANCE?.handleAuthCallback(uri)
                                            }
                                        } catch (e: Exception) {
                                            TrackLog.e(TAG, "Failed to parse received URI: $uriString", e)
                                        }
                                    }
                                }
                                PrintWriter(client.getOutputStream(), true).println("OK")
                            } catch (e: Exception) {
                                TrackLog.w(TAG, "Error handling client connection: ${e.message}")
                            } finally {
                                client.close()
                            }
                        }.start()
                    }
                }
            } catch (e: Exception) {
                TrackLog.e(TAG, "Single-instance server failed: ${e.message}", e)
            }
        }).apply { isDaemon = true }.start()
    }

    /**
     * Registers the aurabeat:// URI scheme in Windows Registry.
     * Call this during first run or from installer.
     */
    fun registerUriScheme(): Boolean {
        if (!DesktopPlatform.isWindows) return false

        try {
            val exePath = getExecutablePath()
            if (exePath.isNullOrBlank()) {
                TrackLog.w(TAG, "Could not determine executable path for URI registration")
                return false
            }

            val commands = listOf(
                listOf("reg", "add", "HKCU\\Software\\Classes\\$SCHEME", "/ve", "/d", "URL:AuraBeat Auth", "/f"),
                listOf("reg", "add", "HKCU\\Software\\Classes\\$SCHEME", "/v", "URL Protocol", "/d", "", "/f"),
                listOf("reg", "add", "HKCU\\Software\\Classes\\$SCHEME\\shell\\open\\command", "/ve", "/d", "\"$exePath\" \"%1\"", "/f"),
            )

            for (cmd in commands) {
                val pb = ProcessBuilder(cmd)
                pb.redirectErrorStream = true
                val process = pb.start()
                val output = process.inputStream.reader().readText()
                if (process.waitFor() != 0) {
                    TrackLog.w(TAG, "Registry command failed: ${cmd.joinToString(" ")}\n$output")
                }
            }

            TrackLog.i(TAG, "Registered $SCHEME:// URI scheme")
            return true
        } catch (e: Exception) {
            TrackLog.e(TAG, "Failed to register URI scheme: ${e.message}", e)
            return false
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

    /** Checks if there's a pending URI to process. */
    fun pollPendingUri(): URI? {
        return receivedUri?.also { receivedUri = null }
    }
}