package com.music.aurabeat.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class QualityDisplayTest {

    @Test
    fun badgeUsesDolbyAtmosAnd770Kbs() {
        assertEquals("DOLBY ATMOS", QualityDisplay.DOLBY_ATMOS_LABEL)
        assertEquals("770 KB/s", QualityDisplay.DOLBY_ATMOS_BITRATE)
        assertEquals("DOLBY ATMOS · 770 KB/s", QualityDisplay.DOLBY_ATMOS_BADGE)
    }

    @Test
    fun freshSnapshotDropsStaleTrackQuality() {
        val snap = NerdStats.Snapshot(
            mimeType = "audio/flac",
            bitrateKbps = 4608,
            sampleRateHz = 96_000,
            channels = 2,
            bitDepth = 24,
            mediaId = "track-a",
        )
        assertNotNull(QualityDisplay.freshSnapshot(snap, "track-a"))
        assertNull(QualityDisplay.freshSnapshot(snap, "track-b"))
        // Snapshot without mediaId stays visible for legacy callers.
        val unkeyed = NerdStats.Snapshot(
            mimeType = "audio/flac",
            bitrateKbps = 1411,
            sampleRateHz = 44_100,
            channels = 2,
            bitDepth = 16,
            mediaId = null,
        )
        assertNotNull(QualityDisplay.freshSnapshot(unkeyed, "track-b"))
    }
}
