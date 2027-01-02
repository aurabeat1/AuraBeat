package com.music.aurabeat.data

import com.music.aurabeat.data.settings.AudioQuality
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class QualityDisplayTest {

    @Test
    fun dolbyAtmosLabelHasNo770OrBitrate() {
        assertEquals("Dolby Atmos", QualityDisplay.DOLBY_ATMOS_LABEL)
        assertEquals("Dolby Atmos", QualityDisplay.DOLBY_ATMOS_BADGE)
        assertFalse(QualityDisplay.DOLBY_ATMOS_LABEL.contains("770"))
        assertFalse(QualityDisplay.DOLBY_ATMOS_BADGE.contains("KB/s", ignoreCase = true))
        assertFalse(QualityDisplay.DOLBY_ATMOS_BADGE.contains("kbps", ignoreCase = true))
    }

    @Test
    fun visibleQualitiesContainOnlyFourRequiredOptions() {
        assertEquals(
            listOf(
                AudioQuality.LOW,
                AudioQuality.MEDIUM,
                AudioQuality.HIGH,
                AudioQuality.DOLBY_ATMOS,
            ),
            QualityDisplay.VISIBLE_QUALITIES,
        )
        assertFalse(AudioQuality.LOSSLESS in QualityDisplay.VISIBLE_QUALITIES)
        assertFalse(AudioQuality.HI_RES_LOSSLESS in QualityDisplay.VISIBLE_QUALITIES)
        assertEquals(AudioQuality.DOLBY_ATMOS, QualityDisplay.displayQuality(AudioQuality.LOSSLESS))
        assertEquals(AudioQuality.DOLBY_ATMOS, QualityDisplay.displayQuality(AudioQuality.HI_RES_LOSSLESS))
        assertEquals(AudioQuality.HIGH, QualityDisplay.displayQuality(AudioQuality.HIGH))
    }

    @Test
    fun targetSampleRateIs192kHz() {
        assertEquals(192_000, QualityDisplay.TARGET_SAMPLE_RATE_HZ)
        assertEquals("192 kHz", QualityDisplay.TARGET_SAMPLE_RATE_LABEL)
    }

    @Test
    fun codecLabelsIdentifyDolbyAtmosVariantsAccurately() {
        assertEquals("E-AC-3 JOC", NerdStats.codecLabel("audio/eac3-joc"))
        assertEquals("E-AC-3", NerdStats.codecLabel("audio/eac3"))
        assertEquals("AC-4", NerdStats.codecLabel("audio/ac4"))
    }

    @Test
    fun freshSnapshotDropsStaleTrackQuality() {
        val snap = NerdStats.Snapshot(
            mimeType = "audio/eac3-joc",
            bitrateKbps = 448,
            sampleRateHz = 48_000,
            channels = 6,
            mediaId = "track-a",
        )
        assertNotNull(QualityDisplay.freshSnapshot(snap, "track-a"))
        assertNull(QualityDisplay.freshSnapshot(snap, "track-b"))
    }
}
