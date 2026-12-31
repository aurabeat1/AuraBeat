package com.music.aurabeat.data.providers.offline

import com.music.aurabeat.data.providers.streaming.AudioFormatInspector
import java.io.File
import java.security.MessageDigest

/** JVM & Android filesystem backend for [LocalLibraryProviderAdapter]. */
class JvmLocalFileBackend : LocalFileBackend {
    override fun scanFolders(folders: List<String>): List<LocalAudioEntry> {
        val entries = mutableListOf<LocalAudioEntry>()
        for (raw in folders) {
            val root = File(raw)
            if (!root.exists() || !root.isDirectory || !root.canRead()) continue
            root.walkTopDown()
                .onEnter { it.canRead() }
                .filter { it.isFile && it.canRead() }
                .forEach { file ->
                    val ext = file.extension.lowercase()
                    if (ext !in AudioFormatInspector.SUPPORTED_LOCAL_EXTENSIONS) return@forEach
                    val parsed = parseFilename(file.nameWithoutExtension)
                    entries += LocalAudioEntry(
                        id = stableId(file.absolutePath),
                        path = file.absolutePath,
                        title = parsed.second,
                        artist = parsed.first,
                        album = file.parentFile?.name?.takeIf { it.isNotBlank() },
                        sizeBytes = file.length(),
                        extension = ext,
                    )
                }
        }
        return entries
    }

    override fun existsAndReadable(path: String): Boolean {
        val normalized = path.removePrefix("file://")
        val f = File(normalized)
        return f.exists() && f.isFile && f.canRead()
    }

    override fun fileSizeBytes(path: String): Long? {
        val normalized = path.removePrefix("file://")
        val f = File(normalized)
        return if (f.exists() && f.isFile) f.length() else null
    }

    private fun parseFilename(name: String): Pair<String, String> {
        val cleaned = name.trim()
        val sepIdx = cleaned.indexOf(" - ")
        return if (sepIdx > 0 && sepIdx + 3 < cleaned.length) {
            cleaned.substring(0, sepIdx).trim() to cleaned.substring(sepIdx + 3).trim()
        } else {
            "Unknown Artist" to cleaned
        }
    }

    private fun stableId(path: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(path.toByteArray(Charsets.UTF_8))
        return digest.take(10).joinToString("") { "%02x".format(it) }
    }
}

actual fun defaultLocalFileBackend(): LocalFileBackend = JvmLocalFileBackend()
