package com.music.aurabeat.data.sources

import com.music.aurabeat.data.TrackLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipFile

/**
 * Loads a Mornye `.sflx` package (ZIP archive) and extracts its `manifest.json` and `index.js`.
 */
object SflxPackageLoader {
    private const val TAG = "aurabeat"

    data class PackageContents(
        val manifest: JSONObject,
        val jsCode: String,
    )

    /** Loads a single `.sflx` archive from the filesystem. */
    suspend fun loadFromFile(sflxFile: File): PackageContents = withContext(Dispatchers.IO) {
        require(sflxFile.exists()) { "File not found: $sflxFile" }

        var manifestJson: String? = null
        var jsCode: String? = null

        ZipFile(sflxFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val name = entry.name.substringAfterLast('/')
                when (name) {
                    "manifest.json" -> manifestJson = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                    "index.js" -> jsCode = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                }
            }
        }

        val manifestText = manifestJson?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("No manifest.json in ${sflxFile.name}")
        val scriptText = jsCode?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("No index.js in ${sflxFile.name}")

        PackageContents(manifest = JSONObject(manifestText), jsCode = scriptText)
    }

    /** Loads all `.sflx` archives from a directory. */
    suspend fun loadAllFromDir(dir: File): List<Pair<String, PackageContents>> = withContext(Dispatchers.IO) {
        if (!dir.exists() || !dir.isDirectory) return@withContext emptyList()
        val results = mutableListOf<Pair<String, PackageContents>>()
        dir.listFiles { file -> file.isFile && file.extension.equals("sflx", ignoreCase = true) }
            ?.forEach { file ->
                try {
                    val contents = loadFromFile(file)
                    val extId = manifestExtensionId(contents.manifest)
                    results.add(extId to contents)
                    TrackLog.d(TAG, "Loaded Mornye extension: $extId from ${file.name}")
                } catch (e: Exception) {
                    TrackLog.e(TAG, "Failed to load ${file.name}: ${e.message}", e)
                }
            }
        results
    }

    /** Extracts the extension ID from `manifest.json`. */
    fun manifestExtensionId(manifest: JSONObject): String =
        manifest.optString("name", "").ifBlank { "unknown" }
}
