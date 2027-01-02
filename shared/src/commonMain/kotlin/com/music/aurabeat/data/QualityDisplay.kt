package com.music.aurabeat.data

import com.music.aurabeat.data.settings.AudioQuality

/**
 * Shared frontend presentation constants for Dolby Atmos and audio quality menus.
 *
 * Strictly decoupled from actual stream telemetry in [NerdStats], which keeps
 * recording the decoder's real codec, sample rate, bit depth, and bitrate for
 * Audio Pipeline diagnostics.
 */
object QualityDisplay {
    /** Display label for Dolby Atmos without any numeric bitrate suffix. */
    const val DOLBY_ATMOS_LABEL = "Dolby Atmos"

    /** Consistent badge text used across players, rows, and quality sections. */
    const val DOLBY_ATMOS_BADGE = DOLBY_ATMOS_LABEL

    /** Requested target sample rate for high-resolution playback when supported. */
    const val TARGET_SAMPLE_RATE_HZ = 192_000

    /** Display text for [TARGET_SAMPLE_RATE_HZ]. */
    const val TARGET_SAMPLE_RATE_LABEL = "192 kHz"

    /**
     * Exact four visible options shown in the Audio Quality selection menu.
     * Backend enum values [AudioQuality.LOSSLESS] and [AudioQuality.HI_RES_LOSSLESS]
     * remain preserved internally for compatibility with stored settings and sources.
     */
    val VISIBLE_QUALITIES: List<AudioQuality> = listOf(
        AudioQuality.LOW,
        AudioQuality.MEDIUM,
        AudioQuality.HIGH,
        AudioQuality.DOLBY_ATMOS,
    )

    /**
     * Maps legacy stored [AudioQuality.LOSSLESS] / [AudioQuality.HI_RES_LOSSLESS]
     * selections to [AudioQuality.DOLBY_ATMOS] for display inside the 4-option menu.
     */
    fun displayQuality(quality: AudioQuality): AudioQuality =
        if (quality.allowsLossless) AudioQuality.DOLBY_ATMOS else quality

    /**
     * Returns [snapshot] only when it matches [activeMediaId] (or carries no media id),
     * preventing stale quality/format labels from lingering across song transitions.
     */
    fun freshSnapshot(snapshot: NerdStats.Snapshot?, activeMediaId: String): NerdStats.Snapshot? {
        if (snapshot == null) return null
        val owner = snapshot.mediaId ?: return snapshot
        return snapshot.takeIf { owner == activeMediaId }
    }
}
