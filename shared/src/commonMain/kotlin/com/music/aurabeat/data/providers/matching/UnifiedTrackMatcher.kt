package com.music.aurabeat.data.providers.matching

import com.music.aurabeat.data.model.Song
import com.music.aurabeat.data.providers.core.ProviderTrack
import com.music.aurabeat.data.sources.TrackMatcher
import kotlin.math.abs

/**
 * Unified cross-provider track identity matcher.
 *
 * Builds directly on AuraBeat's battle-tested [TrackMatcher] and adds:
 * - Exact ISRC matching (strongest recording identity signal).
 * - Strict protection against swapping studio vs remix/live/instrumental/karaoke/sped-up/slowed.
 * - Explicit/clean edition protection when both sides declare it.
 * - Album-version and duration verification before source switching.
 */
object UnifiedTrackMatcher {

    data class IdentityMatch(
        val candidate: ProviderTrack,
        val score: Int,
        val matchedByIsrc: Boolean,
        val reason: String,
    )

    fun toTarget(track: ProviderTrack): TrackMatcher.Target = TrackMatcher.Target(
        title = track.title,
        artist = track.artistDisplay,
        durationSec = track.durationSec,
        album = track.album,
        isExplicit = track.explicit,
        isVideo = false,
        videoId = if (track.providerId == "youtube") track.providerTrackId else null,
    )

    fun toTarget(song: Song): TrackMatcher.Target = TrackMatcher.targetOf(song)

    /** Scores [candidate] against [target], returning null when identity cannot be verified safely. */
    fun match(
        candidate: ProviderTrack,
        target: TrackMatcher.Target,
        targetIsrc: String? = null,
        strictDurationSec: Int? = null,
    ): IdentityMatch? {
        val wantedIsrc = normalizeIsrc(targetIsrc)
        val gotIsrc = normalizeIsrc(candidate.isrc)

        // Exact ISRC match is definitive — still verify version/duration sanity so a mislabeled
        // catalogue entry (e.g. a 30s preview or completely different cut) cannot slip through.
        if (wantedIsrc != null && gotIsrc != null && wantedIsrc == gotIsrc) {
            if (target.durationSec != null && candidate.durationSec != null) {
                val maxDrift = strictDurationSec ?: MAX_ISRC_DURATION_DRIFT_SEC
                if (abs(target.durationSec - candidate.durationSec!!) > maxDrift) {
                    return null
                }
            }
            if (target.isExplicit != null && candidate.explicit != null && target.isExplicit != candidate.explicit) {
                return null
            }
            return IdentityMatch(
                candidate = candidate,
                score = ISRC_MATCH_SCORE,
                matchedByIsrc = true,
                reason = "Exact ISRC match ($wantedIsrc)",
            )
        }

        // Fall back to AuraBeat's strict title + version + artist + duration + album + explicit matcher.
        val candidateSong = candidate.toSong()
        val baseScore = TrackMatcher.score(candidateSong, target) ?: return null

        // Extra check: if both sides know explicit status and disagree, reject.
        if (target.isExplicit != null && candidate.explicit != null && target.isExplicit != candidate.explicit) {
            return null
        }

        // Optional tighter duration gate (used during live source switches / upgrades).
        if (strictDurationSec != null && target.durationSec != null && candidate.durationSec != null) {
            if (abs(target.durationSec - candidate.durationSec!!) > strictDurationSec) {
                return null
            }
        }

        // Ensure version markers explicitly stored outside title also agree.
        val wantedParts = TrackMatcher.parseTitle(target.title, target.artist)
        val candidateFullTitle = listOfNotNull(candidate.title, candidate.versionTag?.takeIf { it.isNotBlank() }?.let { "($it)" })
            .joinToString(" ")
        val gotParts = TrackMatcher.parseTitle(candidateFullTitle, candidate.artistDisplay)
        if (wantedParts.versions != gotParts.versions) {
            return null
        }

        return IdentityMatch(
            candidate = candidate,
            score = baseScore,
            matchedByIsrc = false,
            reason = "Metadata match (score=$baseScore)",
        )
    }

    /** Ranks all verified matches for [target], highest confidence first. */
    fun rank(
        candidates: List<ProviderTrack>,
        target: TrackMatcher.Target,
        targetIsrc: String? = null,
        strictDurationSec: Int? = null,
    ): List<IdentityMatch> =
        candidates
            .mapNotNull { match(it, target, targetIsrc, strictDurationSec) }
            .sortedByDescending { it.score }

    /** Explicit pre-switch guard: returns true iff [candidate] is verified to be the same recording as [expected]. */
    fun isSameRecording(
        expected: ProviderTrack,
        candidate: ProviderTrack,
        strictDurationSec: Int? = null,
    ): Boolean = match(
        candidate = candidate,
        target = toTarget(expected),
        targetIsrc = expected.isrc,
        strictDurationSec = strictDurationSec,
    ) != null

    /** Generates clean search queries using AuraBeat's existing query normalizer. */
    fun queries(target: TrackMatcher.Target): List<String> = TrackMatcher.queries(target)

    fun normalizeIsrc(raw: String?): String? {
        val cleaned = raw?.trim()?.uppercase()?.replace("-", "")?.replace(" ", "") ?: return null
        return cleaned.takeIf { it.length == 12 && it.all(Char::isLetterOrDigit) }
    }

    private const val ISRC_MATCH_SCORE = 500
    private const val MAX_ISRC_DURATION_DRIFT_SEC = 10
}
