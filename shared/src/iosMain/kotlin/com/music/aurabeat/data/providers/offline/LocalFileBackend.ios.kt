package com.music.aurabeat.data.providers.offline

import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize

/** iOS local file backend for [LocalLibraryProviderAdapter]. */
class IosLocalFileBackend : LocalFileBackend {
    private val fm = NSFileManager.defaultManager

    override fun scanFolders(folders: List<String>): List<LocalAudioEntry> = emptyList()

    override fun existsAndReadable(path: String): Boolean {
        val clean = path.removePrefix("file://")
        return fm.isReadableFileAtPath(clean)
    }

    override fun fileSizeBytes(path: String): Long? {
        val clean = path.removePrefix("file://")
        val attrs = fm.attributesOfItemAtPath(clean, null) ?: return null
        return (attrs[NSFileSize] as? Number)?.toLong()
    }
}

actual fun defaultLocalFileBackend(): LocalFileBackend = IosLocalFileBackend()
