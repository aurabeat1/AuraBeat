package com.music.aurabeat.playback

/**
 * The 10 cross-platform audio effects available on Android, iOS, and Desktop.
 *
 * Each effect runs inside [AudioEffectsProcessor] in `shared/commonMain`, so
 * all three platforms execute the exact same realtime-safe Float32 DSP math.
 */
enum class AudioEffectId(
    val code: String,
    val title: String,
    val subtitle: String,
    val defaultIntensity: Float = 0.65f,
    val defaultSpeed: Float = 0.45f,
    val hasSpeedControl: Boolean = false,
    val isSpatial: Boolean = false,
) {
    SPATIAL_8D(
        code = "01",
        title = "8D Spatial",
        subtitle = "360° rotating sound field around your head",
        defaultIntensity = 0.75f,
        defaultSpeed = 0.35f,
        hasSpeedControl = true,
        isSpatial = true,
    ),
    BINAURAL_3D(
        code = "02",
        title = "3D Binaural",
        subtitle = "Headphone HRTF cues with ITD and pinna shaping",
        defaultIntensity = 0.70f,
        defaultSpeed = 0.50f,
        hasSpeedControl = true,
        isSpatial = true,
    ),
    DOLBY_STYLE(
        code = "03",
        title = "Dolby-style Spatial",
        subtitle = "Anchored center vocals with wide surround stage",
        defaultIntensity = 0.70f,
        defaultSpeed = 0.50f,
        hasSpeedControl = false,
        isSpatial = true,
    ),
    STEREO_WIDEN(
        code = "04",
        title = "Stereo Widening",
        subtitle = "Mid/Side width expansion with mono-safe bass",
        defaultIntensity = 0.65f,
        defaultSpeed = 0.50f,
        hasSpeedControl = false,
        isSpatial = true,
    ),
    DEEP_BASS(
        code = "05",
        title = "Deep Bass",
        subtitle = "Sub-bass boost with psychoacoustic harmonics",
        defaultIntensity = 0.60f,
        defaultSpeed = 0.50f,
        hasSpeedControl = false,
        isSpatial = false,
    ),
    CRYSTAL_EXCITER(
        code = "06",
        title = "Crystal Clear Exciter",
        subtitle = "Harmonic treble sparkle and air clarity",
        defaultIntensity = 0.55f,
        defaultSpeed = 0.50f,
        hasSpeedControl = false,
        isSpatial = false,
    ),
    SHIMMER_REVERB(
        code = "07",
        title = "Shimmer Reverb",
        subtitle = "Octave-up pitch-shifted glowing reverb tail",
        defaultIntensity = 0.50f,
        defaultSpeed = 0.55f,
        hasSpeedControl = true,
        isSpatial = false,
    ),
    CINEMATIC_HALL(
        code = "08",
        title = "Cinematic Hall",
        subtitle = "Expansive concert hall with early reflections",
        defaultIntensity = 0.55f,
        defaultSpeed = 0.50f,
        hasSpeedControl = false,
        isSpatial = false,
    ),
    DYNAMIC_SURROUND(
        code = "09",
        title = "Dynamic Surround",
        subtitle = "Envelope-driven adaptive ambience and depth",
        defaultIntensity = 0.65f,
        defaultSpeed = 0.50f,
        hasSpeedControl = true,
        isSpatial = true,
    ),
    DOPPLER_MOVEMENT(
        code = "10",
        title = "Doppler Movement",
        subtitle = "Moving sound source with live pitch shift",
        defaultIntensity = 0.65f,
        defaultSpeed = 0.35f,
        hasSpeedControl = true,
        isSpatial = true,
    ),
    ;

    val defaultParams: AudioEffectParams
        get() = AudioEffectParams(
            enabled = false,
            intensity = defaultIntensity,
            speed = defaultSpeed,
        )
}

/**
 * Per-effect parameters stored inside [AudioEffectsSettings].
 *
 * @param enabled Whether this effect is switched on.
 * @param intensity Effect depth/amount in `[0, 1]`.
 * @param speed Modulation/rate parameter in `[0, 1]` for effects that move or evolve over time.
 */
data class AudioEffectParams(
    val enabled: Boolean = false,
    val intensity: Float = 0.65f,
    val speed: Float = 0.5f,
) {
    fun clamped(): AudioEffectParams = copy(
        intensity = if (intensity.isNaN()) 0.65f else intensity.coerceIn(0f, 1f),
        speed = if (speed.isNaN()) 0.5f else speed.coerceIn(0f, 1f),
    )
}

/**
 * Complete state of all 10 audio effects, backed by a fixed-order list matching
 * [AudioEffectId.entries]. Stored as one compact preference string so all three
 * platforms persist and sync it identically.
 */
data class AudioEffectsSettings(
    val params: List<AudioEffectParams> = defaultList(),
) {
    init {
        require(params.size == AudioEffectId.entries.size) {
            "Expected ${AudioEffectId.entries.size} effect entries, got ${params.size}"
        }
    }

    operator fun get(id: AudioEffectId): AudioEffectParams = params[id.ordinal]

    fun isEnabled(id: AudioEffectId): Boolean = params[id.ordinal].enabled

    val activeCount: Int
        get() = params.count { it.enabled }

    val isAnyEnabled: Boolean
        get() = params.any { it.enabled }

    val isAnySpatialEnabled: Boolean
        get() = AudioEffectId.entries.any { it.isSpatial && params[it.ordinal].enabled }

    fun clamped(): AudioEffectsSettings = AudioEffectsSettings(params.map { it.clamped() })

    fun withEffect(id: AudioEffectId, value: AudioEffectParams): AudioEffectsSettings {
        val next = params.toMutableList()
        next[id.ordinal] = value.clamped()
        return AudioEffectsSettings(next)
    }

    fun withEnabled(id: AudioEffectId, enabled: Boolean): AudioEffectsSettings =
        withEffect(id, params[id.ordinal].copy(enabled = enabled))

    fun withIntensity(id: AudioEffectId, intensity: Float): AudioEffectsSettings =
        withEffect(id, params[id.ordinal].copy(intensity = intensity))

    fun withSpeed(id: AudioEffectId, speed: Float): AudioEffectsSettings =
        withEffect(id, params[id.ordinal].copy(speed = speed))

    /** Serializes into a compact single-line string for SharedPreferences/NSUserDefaults/JVM prefs. */
    fun encode(): String = AudioEffectId.entries.joinToString(";") { id ->
        val p = params[id.ordinal].clamped()
        "${id.ordinal}:${if (p.enabled) 1 else 0}:${round2(p.intensity)}:${round2(p.speed)}"
    }

    companion object {
        val DEFAULT = AudioEffectsSettings()

        private fun defaultList(): List<AudioEffectParams> =
            AudioEffectId.entries.map { it.defaultParams }

        private fun round2(v: Float): String {
            val scaled = kotlin.math.round(v * 100f).toInt()
            val whole = scaled / 100
            val frac = kotlin.math.abs(scaled % 100)
            return "$whole.${if (frac < 10) "0$frac" else "$frac"}"
        }

        /**
         * Reads what [encode] wrote. Missing or corrupted entries fall back to
         * each effect's default without discarding valid entries.
         */
        fun decode(stored: String?): AudioEffectsSettings {
            val next = defaultList().toMutableList()
            if (stored.isNullOrBlank()) return AudioEffectsSettings(next)
            for (token in stored.split(";")) {
                val parts = token.split(":").map { it.trim() }
                val ord = parts.getOrNull(0)?.toIntOrNull() ?: continue
                if (ord !in next.indices) continue
                val fallback = next[ord]
                val enabled = when (parts.getOrNull(1)) {
                    "1", "true" -> true
                    "0", "false" -> false
                    else -> fallback.enabled
                }
                val intensity = parts.getOrNull(2)?.toFloatOrNull()?.takeIf { !it.isNaN() }
                    ?: fallback.intensity
                val speed = parts.getOrNull(3)?.toFloatOrNull()?.takeIf { !it.isNaN() }
                    ?: fallback.speed
                next[ord] = AudioEffectParams(enabled, intensity, speed).clamped()
            }
            return AudioEffectsSettings(next)
        }

        /** Built-in curated quick presets combining the 10 effects. */
        val PRESET_HEADPHONE_3D: AudioEffectsSettings = DEFAULT
            .withEffect(AudioEffectId.BINAURAL_3D, AudioEffectParams(true, 0.72f, 0.50f))
            .withEffect(AudioEffectId.STEREO_WIDEN, AudioEffectParams(true, 0.45f, 0.50f))
            .withEffect(AudioEffectId.CRYSTAL_EXCITER, AudioEffectParams(true, 0.35f, 0.50f))

        val PRESET_CINEMA: AudioEffectsSettings = DEFAULT
            .withEffect(AudioEffectId.DOLBY_STYLE, AudioEffectParams(true, 0.75f, 0.50f))
            .withEffect(AudioEffectId.DEEP_BASS, AudioEffectParams(true, 0.50f, 0.50f))
            .withEffect(AudioEffectId.CINEMATIC_HALL, AudioEffectParams(true, 0.42f, 0.50f))

        val PRESET_BASS_CLARITY: AudioEffectsSettings = DEFAULT
            .withEffect(AudioEffectId.DEEP_BASS, AudioEffectParams(true, 0.72f, 0.50f))
            .withEffect(AudioEffectId.CRYSTAL_EXCITER, AudioEffectParams(true, 0.55f, 0.50f))
            .withEffect(AudioEffectId.STEREO_WIDEN, AudioEffectParams(true, 0.35f, 0.50f))

        val PRESET_DREAMY: AudioEffectsSettings = DEFAULT
            .withEffect(AudioEffectId.SHIMMER_REVERB, AudioEffectParams(true, 0.58f, 0.60f))
            .withEffect(AudioEffectId.CINEMATIC_HALL, AudioEffectParams(true, 0.40f, 0.50f))
            .withEffect(AudioEffectId.SPATIAL_8D, AudioEffectParams(true, 0.55f, 0.25f))
    }
}
