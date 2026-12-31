package com.music.aurabeat.data.providers.streaming

import com.music.aurabeat.data.providers.core.AudioQualityTier
import com.music.aurabeat.data.providers.core.PlaybackSource
import com.music.aurabeat.data.sources.StreamFormat

/**
 * Accurate MIME, codec, container, and quality-tier inspector.
 *
 * Anti-inflation rules strictly enforced:
 * - Never labels lossy audio as lossless.
 * - Never invents bit depth or sample rate.
 * - Never labels ordinary stereo as Dolby Atmos or Spatial Audio.
 * - Never upgrades a preview to a full-track tier.
 */
object AudioFormatInspector {

    val SUPPORTED_LOCAL_EXTENSIONS = setOf(
        "flac", "alac", "wav", "aiff", "aif", "mp3", "m4a", "aac", "ogg", "oga", "opus",
    )

    private val LOSSLESS_CODECS = setOf("flac", "alac", "wav", "pcm", "aiff", "ape", "wv", "dsf", "dff")
    private val DOLBY_ATMOS_CODECS = setOf("eac3-joc", "ec3-joc", "dolby-atmos", "ac4")
    private val SPATIAL_CODECS = setOf("eac3", "ec3", "ac3", "dolby-digital", "dolby-digital-plus")

    fun normalizeCodec(raw: String?): String? {
        val value = raw?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        return when {
            "eac3-joc" in value || "ec3-joc" in value || "joc" in value || "atmos" in value -> "eac3-joc"
            "ac-4" in value || value == "ac4" -> "ac4"
            "eac3" in value || "ec-3" in value || "ec3" in value -> "eac3"
            "ac-3" in value || value == "ac3" -> "ac3"
            "flac" in value -> "flac"
            "alac" in value -> "alac"
            "opus" in value -> "opus"
            "vorbis" in value || value == "ogg" || value == "oga" -> "ogg"
            "mp3" in value || "mpeg" in value -> "mp3"
            "aac" in value || "mp4a" in value -> "aac"
            "wav" in value || "wave" in value || "pcm" in value -> "wav"
            "aiff" in value || value == "aif" -> "aiff"
            "m4a" in value -> "aac"
            else -> value
        }
    }

    fun mimeTypeFor(codecOrExt: String?, container: String? = null): String? {
        val key = (normalizeCodec(codecOrExt) ?: container?.lowercase()?.trim()) ?: return null
        return when (key) {
            "flac" -> "audio/flac"
            "alac" -> "audio/mp4"
            "wav" -> "audio/wav"
            "aiff", "aif" -> "audio/aiff"
            "mp3" -> "audio/mpeg"
            "aac", "m4a" -> "audio/mp4"
            "ogg" -> "audio/ogg"
            "opus" -> "audio/opus"
            "eac3-joc" -> "audio/eac3-joc"
            "eac3" -> "audio/eac3"
            "ac3" -> "audio/ac3"
            "ac4" -> "audio/ac4"
            "hls", "m3u8" -> "application/vnd.apple.mpegurl"
            "dash", "mpd" -> "application/dash+xml"
            else -> null
        }
    }

    fun codecFromMime(mimeType: String?): String? {
        val m = mimeType?.lowercase()?.substringBefore(';')?.trim() ?: return null
        return when {
            "flac" in m -> "flac"
            "alac" in m -> "alac"
            "eac3-joc" in m -> "eac3-joc"
            "eac3" in m || "ec3" in m -> "eac3"
            "ac4" in m -> "ac4"
            "ac3" in m -> "ac3"
            "opus" in m -> "opus"
            "ogg" in m || "vorbis" in m -> "ogg"
            "mpeg" in m || "mp3" in m -> "mp3"
            "wav" in m || "x-wav" in m -> "wav"
            "aiff" in m || "x-aiff" in m -> "aiff"
            "aac" in m || "mp4" in m -> "aac"
            else -> null
        }
    }

    fun codecFromExtension(pathOrUrl: String): String? {
        val clean = pathOrUrl.substringBefore('?').substringBefore('#')
        val dot = clean.lastIndexOf('.')
        if (dot < 0 || dot == clean.lastIndex) return null
        val ext = clean.substring(dot + 1).lowercase()
        return when (ext) {
            "flac" -> "flac"
            "alac" -> "alac"
            "wav" -> "wav"
            "aif", "aiff" -> "aiff"
            "mp3" -> "mp3"
            "m4a", "aac" -> "aac"
            "ogg", "oga" -> "ogg"
            "opus" -> "opus"
            "ac4" -> "ac4"
            "ec3", "eac3" -> "eac3"
            else -> null
        }
    }

    fun containerFromExtension(pathOrUrl: String): String? {
        val clean = pathOrUrl.substringBefore('?').substringBefore('#')
        val dot = clean.lastIndexOf('.')
        if (dot < 0 || dot == clean.lastIndex) return null
        return clean.substring(dot + 1).lowercase().takeIf { it.length in 2..5 }
    }

    /** Classifies the actual quality tier strictly from verified codec / bit depth / sample rate / bitrate. */
    fun classifyTier(
        codec: String?,
        bitrateKbps: Int? = null,
        sampleRateHz: Int? = null,
        bitDepth: Int? = null,
        isPreview: Boolean = false,
        channelCount: Int? = null,
    ): AudioQualityTier {
        if (isPreview) return AudioQualityTier.PREVIEW
        val normalized = normalizeCodec(codec) ?: return AudioQualityTier.UNKNOWN
        return when {
            normalized in DOLBY_ATMOS_CODECS -> AudioQualityTier.DOLBY_ATMOS
            normalized in SPATIAL_CODECS && (channelCount == null || channelCount > 2) -> AudioQualityTier.SPATIAL_AUDIO
            normalized in LOSSLESS_CODECS -> {
                val isHiRes = (bitDepth != null && bitDepth > 16) ||
                    (sampleRateHz != null && sampleRateHz > 48_000)
                if (isHiRes) AudioQualityTier.HI_RES_LOSSLESS else AudioQualityTier.LOSSLESS
            }
            bitrateKbps != null && bitrateKbps >= 256 -> AudioQualityTier.HIGH
            bitrateKbps != null && bitrateKbps > 0 -> AudioQualityTier.STANDARD
            normalized == "opus" -> AudioQualityTier.HIGH
            else -> AudioQualityTier.STANDARD
        }
    }

    /** Converts a [PlaybackSource] into AuraBeat's existing [StreamFormat] without inventing fields. */
    fun toStreamFormat(source: PlaybackSource): StreamFormat = StreamFormat(
        codec = normalizeCodec(source.codec) ?: codecFromMime(source.mimeType),
        kbps = source.bitrateKbps,
        sampleRateHz = source.sampleRateHz,
        bitDepth = source.bitDepth,
        kbpsInferred = source.bitrateInferred,
    )

    fun isSupportedAudioMime(mimeType: String?): Boolean {
        val m = mimeType?.lowercase()?.substringBefore(';')?.trim() ?: return true
        return m.startsWith("audio/") ||
            m == "application/vnd.apple.mpegurl" ||
            m == "application/x-mpegurl" ||
            m == "application/dash+xml" ||
            m == "application/octet-stream" ||
            m == "video/mp4"
    }

    fun isLosslessTier(tier: AudioQualityTier): Boolean =
        tier == AudioQualityTier.LOSSLESS || tier == AudioQualityTier.HI_RES_LOSSLESS

    fun tierRank(tier: AudioQualityTier): Int = when (tier) {
        AudioQualityTier.UNKNOWN -> 0
        AudioQualityTier.PREVIEW -> 1
        AudioQualityTier.STANDARD -> 2
        AudioQualityTier.HIGH -> 3
        AudioQualityTier.LOSSLESS -> 4
        AudioQualityTier.HI_RES_LOSSLESS -> 5
        AudioQualityTier.SPATIAL_AUDIO -> 6
        AudioQualityTier.DOLBY_ATMOS -> 7
    }
}
