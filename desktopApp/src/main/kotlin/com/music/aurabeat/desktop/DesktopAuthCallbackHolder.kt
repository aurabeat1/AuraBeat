package com.music.aurabeat.desktop

import java.net.URI

/**
 * Holds the auth callback URI from command-line arguments for processing
 * when the extension download manager is ready.
 */
object DesktopAuthCallbackHolder {
    @Volatile
    var uri: URI? = null
}