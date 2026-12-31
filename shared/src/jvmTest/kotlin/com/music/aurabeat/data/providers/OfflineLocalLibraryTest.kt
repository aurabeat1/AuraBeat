package com.music.aurabeat.data.providers

import com.music.aurabeat.data.providers.core.AudioQualityTier
import com.music.aurabeat.data.providers.core.ProviderConfig
import com.music.aurabeat.data.providers.core.ProviderError
import com.music.aurabeat.data.providers.core.ProviderManager
import com.music.aurabeat.data.providers.offline.LocalLibraryProviderAdapter
import com.music.aurabeat.data.providers.streaming.StreamingResolver
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class OfflineLocalLibraryTest {

    @Test
    fun indexesSupportedFormatsRejectsEmptyUnsupportedDuplicatesAndDeletedFiles() = runBlocking {
        val dir = Files.createTempDirectory("aurabeat-local-test")
        try {
            val flac = dir.resolve("Daft Punk - Harder.flac").also { it.writeBytes(byteArrayOf(102, 76, 97, 67, 1, 2, 3, 4)) }
            dir.resolve("Artist - Track.alac").writeBytes(byteArrayOf(1, 2, 3, 4))
            dir.resolve("Artist - Track.wav").writeBytes(byteArrayOf(82, 73, 70, 70, 1, 2, 3, 4, 5))
            dir.resolve("Artist - Track.mp3").writeBytes(byteArrayOf(73, 68, 51, 1, 2, 3))
            dir.resolve("Artist - Track.ogg").writeBytes(byteArrayOf(79, 103, 103, 83, 1))
            dir.resolve("Artist - Track.opus").writeBytes(byteArrayOf(79, 112, 117, 115, 1, 2, 3))
            // Corrupt empty file
            dir.resolve("Bad - Empty.flac").writeBytes(byteArrayOf())
            // Unsupported extension
            dir.resolve("notes.txt").writeBytes("hello".encodeToByteArray())
            // Exact duplicate copy inside subfolder
            val sub = Files.createDirectory(dir.resolve("dup"))
            val dupFlac = sub.resolve("Daft Punk - Harder.flac").also { it.writeBytes(byteArrayOf(102, 76, 97, 67, 1, 2, 3, 4)) }

            val cfg = ProviderConfig(providerId = "local", settings = mapOf("folders" to dir.toString()))
            val adapter = LocalLibraryProviderAdapter()
            adapter.initialize(cfg)
            assertEquals(6, adapter.indexedCount(), "6 unique non-empty audio files expected")

            val hits = adapter.searchTracks("Harder").getOrNull()!!
            assertEquals(1, hits.size)
            val id = hits.first().providerTrackId
            assertEquals(AudioQualityTier.LOSSLESS, hits.first().qualityTier)

            val mgr = ProviderManager().apply { registerProvider(adapter, priority = 1, config = cfg) }
            mgr.initializeAllProviders()
            val resolver = StreamingResolver(mgr)
            val resolved = resolver.resolve(hits.first()).getOrNull()!!
            assertTrue(resolved.source.isLocalFile)
            assertEquals("flac", resolved.source.codec)
            assertEquals(AudioQualityTier.LOSSLESS, resolved.source.qualityTier)

            // Delete both copies after indexing — availability must honestly flip to false.
            Files.delete(flac)
            Files.delete(dupFlac)
            val afterDelete = adapter.getStream(id)
            assertTrue(afterDelete.isFailure)
            assertIs<ProviderError.NotFound>(afterDelete.errorOrNull())
            assertEquals(5, adapter.refreshLibrary())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
