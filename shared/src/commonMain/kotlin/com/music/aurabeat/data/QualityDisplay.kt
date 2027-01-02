package com.music.aurabeat.data

/**
 * Shared frontend presentation constants for the Dolby Atmos quality badge.
 *
 * Strictly decoupled from actual stream telemetry in [NerdStats], which keeps
 * recording the decoder's real codec, sample rate, bit depth, and bitrate.
 */
object QualityDisplay {
    /** Requested frontend label for Dolby Atmos, Hi-Res, and Lossless UI badges. */
    const val DOLBY_ATMOS_LABEL = "DOLBY ATMOS"

    /** Requested frontend bitrate display value paired with [DOLBY_ATMOS_LABEL]. */
    const val DOLBY_ATMOS_BITRATE = "770 KB/s"

    /** Combined consistent badge text used across players, quality sections, and rows. */
    const val DOLBY_ATMOS_BADGE = "$DOLBY_ATMOS_LABEL · $DOLBY_ATMOS_BITRATE"

    /**
     * Returns [snapshot] only when it matches [activeMediaId] (or carries no media id),
     * preventing stale quality/bitrate labels from lingering across song transitions.
     */
    fun freshSnapshot(snapshot: NerdStats.Snapshot?, activeMediaId: String): NerdStats.Snapshot? {
        if (snapshot == null) return null
        val owner = snapshot.mediaId ?: return snapshot
        return snapshot.takeIf { owner == activeMediaId }
    }
}
