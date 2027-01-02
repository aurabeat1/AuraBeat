package com.music.aurabeat.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** The few lines a resolve has to say about itself. */
internal object DesktopTrackLog {

    private val clock = DateTimeFormatter.ofPattern("HH:mm:ss")

    /** `$XDG_STATE_HOME/aurabeat/desktop.log`, or the usual default under $HOME. */
    private val file: Path? by lazy {
        runCatching {
            val state = System.getenv("XDG_STATE_HOME")?.takeIf { it.isNotBlank() }
                ?: "${System.getProperty("user.home")}/.local/state"
            val directory = Path.of(state, "aurabeat")
            Files.createDirectories(directory)
            directory.resolve("desktop.log")
        }.getOrNull()
    }

    private fun logInternal(level: String, tag: String, message: String) {
        val stamped = "${LocalTime.now().format(clock)}  [$level/$tag] $message"
        println("aurabeat: $stamped")
        val target = file ?: return
        runCatching {
            Files.writeString(
                target,
                stamped + System.lineSeparator(),
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND,
            )
        }
    }

    fun log(line: String) = logInternal("INFO", "aurabeat", line)
    fun d(tag: String, message: String) = logInternal("DEBUG", tag, message)
    fun i(tag: String, message: String) = logInternal("INFO", tag, message)
    fun w(tag: String, message: String) = logInternal("WARN", tag, message)
    fun e(tag: String, message: String, error: Throwable? = null) {
        val msg = message + (error?.let { " (${it.message})" } ?: "")
        logInternal("ERROR", tag, msg)
    }
}