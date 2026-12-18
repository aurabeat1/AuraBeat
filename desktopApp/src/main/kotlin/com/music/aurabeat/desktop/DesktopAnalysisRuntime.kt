package com.music.aurabeat.desktop

import okio.Path.Companion.toOkioPath
import com.music.aurabeat.playback.smart.AnalysisLog
import com.music.aurabeat.playback.smart.NativeAnalysisLibrary
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean

/** Unpacks what the analyser needs out of the jar, once per install. */
internal object DesktopAnalysisRuntime {

    private val started = AtomicBoolean(false)

    /** Where unpacked resources live, alongside the desktop log. */
    private val home: Path by lazy {
        val base = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() }
            ?: "${System.getProperty("user.home")}/.local/share"
        Path.of(base, "aurabeat", "analysis")
    }

    /** Where unpacked resources and cached analyses live. */
    fun analysisHome(): java.io.File = home.toFile().also { Files.createDirectories(home) }

    /** True once the native analyser is loaded and usable. */
    val available: Boolean get() = ensureStarted().let { NativeAnalysisLibrary.available }

    fun ensureStarted() {
        if (!started.compareAndSet(false, true)) return
        AnalysisLog.install { message, error ->
            DesktopTrackLog.log(
                when {
                    error == null -> message
                    else -> "$message: ${error.message}" + hintFor(error)
                },
            )
        }
        // Where builds that downloaded karaoke's model into its own folder kept it goes.
        home.parent.resolve("models").toFile().deleteRecursively()
        // The models ship in the jar under /models/; unpack them into [home] — where
        // ModelDownloads reads them — BEFORE ModelDownloads.install so it immediately sees Ready
        // and never triggers a download.
        for (asset in listOf(
            com.music.aurabeat.playback.ModelDownloads.BEAT,
            com.music.aurabeat.playback.ModelDownloads.VOCALS,
            com.music.aurabeat.playback.ModelDownloads.KARAOKE,
        )) runCatching { modelPath(asset.fileName) }
            .onFailure { AnalysisLog.warn("Model unpack failed for ${asset.fileName}", it) }
        // Downloaded into the folder earlier builds unpacked the bundled copies to, so those are
        // kept. Desktop measures no vocals, so Automix needs only the beat model here.
        com.music.aurabeat.playback.ModelDownloads.install(
            home.toOkioPath(),
            listOf(com.music.aurabeat.playback.ModelDownloads.BEAT),
            DesktopPlayerSettings.smartFadeEnabled,
        )
        com.music.aurabeat.playback.karaoke.KaraokeStems.install(home.parent.resolve("karaoke-cache").toOkioPath())
        NativeAnalysisLibrary.install {
            // `mapLibraryName` gives `libaurabeat_analysis.so` on Linux and `aurabeat_analysis.dll`
            // on Windows.
            val fileName = System.mapLibraryName(NativeAnalysisLibrary.LIBRARY_NAME)
            System.load(unpack("/native/$fileName", fileName).toString())
        }
    }

    /** A sentence worth adding to a failure whose real cause is off-screen. */
    private fun hintFor(error: Throwable): String {
        if (!DesktopPlatform.isWindows) return ""
        val text = generateSequence(error, Throwable::cause).mapNotNull { it.message }.joinToString(" ")
        val missingRuntime = "dependent libraries" in text ||
            "OrtSession" in text ||
            "onnxruntime" in text && "UnsatisfiedLink" in error::class.java.simpleName
        return if (missingRuntime) {
            " — install the Microsoft Visual C++ Redistributable (x64); ONNX Runtime is built against it"
        } else {
            ""
        }
    }

    /**
     * Unpacks and loads a native library that travels in the jar.
     *
     * The analyser's own load goes through [NativeAnalysisLibrary]; this is the
     * same unpack for anything else that ships beside it, so there is one place
     * that knows where the jar keeps them.
     */
    /** Where a jar-shipped native library was unpacked, for loading through JNA. */
    fun nativePath(name: String): String {
        val fileName = System.mapLibraryName(name)
        return unpack("/native/$fileName", fileName).toString()
    }

    fun loadNative(name: String) {
        val fileName = System.mapLibraryName(name)
        System.load(unpack("/native/$fileName", fileName).toString())
    }

    /** The absolute path of a model shipped in the jar (Linux's voice-search models), unpacked on first use. */
    fun modelPath(asset: String): String = unpack("/models/$asset", asset).toString()

    /**
     * Copies a classpath resource to [name] under [home], skipping the copy when the file already
     * there is the same size and no older than the resource.
     *
     * Size alone is not enough: a rebuilt library can come out byte-for-byte the same length as the
     * one it replaces, and the stale copy was then loaded forever — a native fix that never ran.
     */
    private fun unpack(resource: String, name: String): Path {
        Files.createDirectories(home)
        val target = home.resolve(name)
        val stream = javaClass.getResourceAsStream(resource)
            ?: error("$resource is missing from this build")
        stream.use { input ->
            val connection = javaClass.getResource(resource)?.openConnection()
            val expected = connection?.contentLengthLong ?: -1L
            val builtAt = connection?.lastModified ?: 0L
            if (Files.exists(target) && expected > 0 && Files.size(target) == expected &&
                Files.getLastModifiedTime(target).toMillis() >= builtAt
            ) {
                return target
            }
            val partial = home.resolve("$name.partial")
            Files.copy(input, partial, StandardCopyOption.REPLACE_EXISTING)
            Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING)
        }
        return target
    }
}

