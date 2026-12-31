package com.music.aurabeat.data.settings

/**
 * Stream bitrate ceiling on the YouTube fallback path — MEDIUM, HIGH and
 * LOSSLESS all mean "whatever the best available Opus format is" there; what
 * actually tells them apart is which other sources are allowed to answer
 * *before* YouTube gets asked. That part is [permits], and the rungs read:
 *
 * - [LOSSLESS] — the user's own addons and JioSaavn both asked.
 * - [HIGH] — the addons skipped, JioSaavn asked.
 * - [MEDIUM] and [LOW] — both skipped; YouTube's own Opus ladder is all there
 *   is, capped at [maxKbps].
 *
 * [hourly] is what the ceiling costs in data over an hour of listening, which
 * is the only part of this a user actually cares about on a metered plan.
 */
enum class AudioQuality(
    val maxKbps: Int,
    val label: String,
    val detail: String,
    val hourly: String,
) {
    LOW(64, "Low", "~64 kbps · smallest download", "29 MB/hr"),
    MEDIUM(Int.MAX_VALUE, "Medium", "Best available · ~171 kbps Opus", "77 MB/hr"),
    HIGH(Int.MAX_VALUE, "High", "JioSaavn up to 320kbps, YouTube fallback", "144 MB/hr"),
    LOSSLESS(Int.MAX_VALUE, "Lossless", "Your addons + JioSaavn, bit-exact where available", "300+ MB/hr"),
    HI_RES_LOSSLESS(Int.MAX_VALUE, "Hi-Res Lossless", "Up to 24-bit / 192 kHz FLAC from Tidal, Qobuz & addons", "1.5+ GB/hr"),
    DOLBY_ATMOS(Int.MAX_VALUE, "Dolby Atmos", "Prefer Dolby Atmos (E-AC-3) from Tidal & addons; Qobuz has no Atmos (24-bit/192 kHz fallback)", "350+ MB/hr"),
    ;

    /** Whether this ceiling lets lossless, hi-res, or Dolby Atmos sources answer. */
    val allowsLossless: Boolean
        get() = this == LOSSLESS || this == HI_RES_LOSSLESS || this == DOLBY_ATMOS
}

/** The surface that was last open inside the expanded player. */
enum class LastPlayerScreen {
    MAIN,
    LYRICS,
    QUEUE,
}

