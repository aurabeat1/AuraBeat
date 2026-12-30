package com.music.aurabeat.playback

import kotlin.concurrent.Volatile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Realtime-safe, zero-allocation (after [configure]) Float32 DSP engine
 * implementing all 10 AuraBeat audio effects identically across Android,
 * iOS, and Desktop.
 *
 * Processing sequence (when individual effects are enabled):
 * 1. Deep Bass Enhancement (05) — sub-bass shelf + psychoacoustic harmonics
 * 2. Crystal Clear Exciter (06) — HPF harmonic saturation + air sheen
 * 3. Stereo Widening (04) — bass-mono-safe Mid/Side expansion + Haas tap
 * 4. Dolby-style Spatial (03) — center dialogue anchor + wide surround matrix
 * 5. 3D Binaural (02) — HRTF-inspired ITD + head-shadow ILD + pinna EQ
 * 6. 8D Spatial (01) — 360° LFO orbit with ITD, ILD, head-shadow & ambience
 * 7. Dynamic Surround (09) — envelope-adaptive ambience and width
 * 8. Doppler Movement (10) — moving distance delay (pitch shift) + air LPF + pan
 * 9. Shimmer Reverb (07) — compact tank + Hann-windowed octave-up pitch feedback
 * 10. Cinematic Hall (08) — pre-delay + 6-tap early reflections + wide late hall
 * 11. Safety [PeakLimiter] — catches stacked-effect overs without hard clipping
 *
 * Every effect glides its wet mix over [GLIDE_SECONDS] so switching any effect
 * on or off mid-song produces no clicks. When all effects are off and settled,
 * [process] returns immediately without touching the buffer (bit-exact idle).
 */
class AudioEffectsProcessor {

    private class Target(
        val settings: AudioEffectsSettings,
        val dolbyAtmosActive: Boolean,
    )

    @Volatile
    private var target = Target(AudioEffectsSettings.DEFAULT, false)
    private var applied: Target? = null

    /** Updates target effect settings from any thread (UI/settings). */
    fun setTarget(settings: AudioEffectsSettings) {
        val current = target
        target = Target(settings.clamped(), current.dolbyAtmosActive)
    }

    /**
     * Pauses spatial effects while a native Dolby Atmos (E-AC-3 JOC) stream is
     * playing so virtualizer stages don't fight Dolby's object renderer.
     * Tonal effects (Deep Bass, Exciter, Shimmer, Hall) remain active.
     */
    fun setDolbyAtmosActive(active: Boolean) {
        val current = target
        if (current.dolbyAtmosActive == active) return
        target = Target(current.settings, active)
    }

    /** True when the listener has at least one effect switched on. */
    val isEnabled: Boolean
        get() = target.settings.isAnyEnabled

    /** True while any effect is enabled or smoothly fading out. */
    @Volatile
    var isActive: Boolean = false
        private set

    private var sampleRate = 0
    private var channelCount = 0
    private var glideCoeff = 0f

    // Per-effect smoothed wet mix [0..1] and targets, indexed by AudioEffectId.ordinal
    private val mix = FloatArray(AudioEffectId.entries.size)
    private val mixTarget = FloatArray(AudioEffectId.entries.size)
    private val speedVal = FloatArray(AudioEffectId.entries.size)
    private val intensityVal = FloatArray(AudioEffectId.entries.size)

    private val limiter = PeakLimiter()

    // --- 01: 8D Spatial ---
    private var orbitPhase = 0.0
    private var orbitDelayL = FloatArray(0)
    private var orbitDelayR = FloatArray(0)
    private var orbitIdx = 0
    private var orbitLpL = 0f
    private var orbitLpR = 0f
    private var orbitRoomL = FloatArray(0)
    private var orbitRoomR = FloatArray(0)
    private var orbitRoomIdx = 0
    private var orbitRoomLpL = 0f
    private var orbitRoomLpR = 0f

    // --- 02: 3D Binaural ---
    private var binDelayL = FloatArray(0)
    private var binDelayR = FloatArray(0)
    private var binIdx = 0
    private var binHeadLpL = 0f
    private var binHeadLpR = 0f
    private val pinnaPeakL = Biquad()
    private val pinnaPeakR = Biquad()
    private val pinnaNotchL = Biquad()
    private val pinnaNotchR = Biquad()

    // --- 03: Dolby-style Spatial ---
    private var dolbyMidLp = 0f
    private var dolbySideLp = 0f
    private var dolbyEarlyL = FloatArray(0)
    private var dolbyEarlyR = FloatArray(0)
    private var dolbyEarlyIdx = 0
    private var dolbyEarlyLpL = 0f
    private var dolbyEarlyLpR = 0f
    private val dolbyVoiceMid = Biquad()
    private var dolbyEnv = 0.1f

    // --- 04: Stereo Widening ---
    private var widenBassLp = 0f
    private var widenHaasL = FloatArray(0)
    private var widenHaasR = FloatArray(0)
    private var widenHaasIdx = 0
    private var widenHaasLpL = 0f
    private var widenHaasLpR = 0f

    // --- 05: Deep Bass Enhancement ---
    private var bassSplitLpL = 0f
    private var bassSplitLpR = 0f
    private var bassDcLpL = 0f
    private var bassDcLpR = 0f
    private val bassShelfL = Biquad()
    private val bassShelfR = Biquad()
    private var bassLpCoeff = 0f
    private var bassDcCoeff = 0f

    // --- 06: Crystal Clear Exciter ---
    private var excLp1L = 0f
    private var excLp1R = 0f
    private var excLp2L = 0f
    private var excLp2R = 0f
    private var excDcLpL = 0f
    private var excDcLpR = 0f
    private var excSplitCoeff = 0f
    private var excDcCoeff = 0f
    private val airShelfL = Biquad()
    private val airShelfR = Biquad()

    // --- 07: Shimmer Reverb ---
    private var shimCombs: Array<FloatArray> = emptyArray()
    private val shimCombIdx = IntArray(FX_COMBS * 2)
    private val shimCombStore = FloatArray(FX_COMBS * 2)
    private val shimCombFb = FloatArray(FX_COMBS * 2)
    private var shimAllpass: Array<FloatArray> = emptyArray()
    private val shimApIdx = IntArray(FX_ALLPASS * 2)
    private var shimPitchBufL = FloatArray(0)
    private var shimPitchBufR = FloatArray(0)
    private var shimPitchWrite = 0
    private var shimGrainPhase = 0.0
    private var shimFeedbackLpL = 0f
    private var shimFeedbackLpR = 0f
    private var shimDamp = 0.35f
    private var shimNorm = 0.05f

    // --- 08: Cinematic Hall ---
    private var hallPreDelay = FloatArray(0)
    private var hallPreIdx = 0
    private var hallPreFrames = 0
    private var hallEarlyL = FloatArray(0)
    private var hallEarlyR = FloatArray(0)
    private var hallEarlyIdx = 0
    private var hallEarlyTapsL = IntArray(EARLY_TAPS)
    private var hallEarlyTapsR = IntArray(EARLY_TAPS)
    private var hallEarlyLpL = 0f
    private var hallEarlyLpR = 0f
    private var hallCombs: Array<FloatArray> = emptyArray()
    private val hallCombIdx = IntArray(FX_COMBS * 2)
    private val hallCombStore = FloatArray(FX_COMBS * 2)
    private val hallCombFb = FloatArray(FX_COMBS * 2)
    private var hallAllpass: Array<FloatArray> = emptyArray()
    private val hallApIdx = IntArray(FX_ALLPASS * 2)
    private var hallDamp = 0.45f
    private var hallNorm = 0.05f
    private var hallModPhase = 0.0

    // --- 09: Dynamic Surround ---
    private var dynFastEnv = 0f
    private var dynSlowEnv = 0f
    private var dynSideEnv = 0f
    private var dynDelayL = FloatArray(0)
    private var dynDelayR = FloatArray(0)
    private var dynIdx = 0
    private var dynLpL = 0f
    private var dynLpR = 0f
    private var dynBassLp = 0f

    // --- 10: Doppler Movement ---
    private var dopplerPhase = 0.0
    private var dopplerBufL = FloatArray(0)
    private var dopplerBufR = FloatArray(0)
    private var dopplerWrite = 0
    private var dopplerLpL = 0f
    private var dopplerLpR = 0f
    private var dopplerMinDelay = 1f
    private var dopplerMaxSpan = 1f

    // Shared filter coefficients derived from sampleRate
    private var lp125Coeff = 0f
    private var lp150Coeff = 0f
    private var lp600Coeff = 0f
    private var lp2kCoeff = 0f
    private var lp3500Coeff = 0f
    private var lp4500Coeff = 0f
    private var fastAttackCoeff = 0f
    private var slowReleaseCoeff = 0f

    /** Allocates all delay lines and computes sample-rate-dependent constants. */
    fun configure(sampleRate: Int, channelCount: Int) {
        this.channelCount = channelCount
        if (sampleRate <= 0 || channelCount < 1) {
            this.sampleRate = 0
            return
        }
        if (sampleRate != this.sampleRate) {
            this.sampleRate = sampleRate
            val sr = sampleRate.toDouble()
            val scale = sr / 44_100.0

            glideCoeff = onePoleCoeff(sr, 1.0 / (2.0 * PI * GLIDE_SECONDS))
            lp125Coeff = onePoleCoeff(sr, 125.0)
            lp150Coeff = onePoleCoeff(sr, 150.0)
            lp600Coeff = onePoleCoeff(sr, 600.0)
            lp2kCoeff = onePoleCoeff(sr, 2_000.0)
            lp3500Coeff = onePoleCoeff(sr, 3_500.0)
            lp4500Coeff = onePoleCoeff(sr, 4_500.0)
            fastAttackCoeff = (1.0 - exp(-1.0 / (0.012 * sr))).toFloat()
            slowReleaseCoeff = (1.0 - exp(-1.0 / (0.280 * sr))).toFloat()

            bassLpCoeff = onePoleCoeff(sr, 115.0)
            bassDcCoeff = onePoleCoeff(sr, 28.0)
            excSplitCoeff = onePoleCoeff(sr, 3_200.0)
            excDcCoeff = onePoleCoeff(sr, 45.0)

            // 01: 8D orbit (~2 ms ITD buffer + ~36 ms ambient room taps)
            val itdSize = msToFrames(sr, 2.5).coerceAtLeast(8)
            orbitDelayL = FloatArray(itdSize)
            orbitDelayR = FloatArray(itdSize)
            val orbitRoomSize = msToFrames(sr, 36.0).coerceAtLeast(16)
            orbitRoomL = FloatArray(orbitRoomSize)
            orbitRoomR = FloatArray(orbitRoomSize)

            // 02: 3D Binaural ITD buffer + pinna shaping filters
            binDelayL = FloatArray(itdSize)
            binDelayR = FloatArray(itdSize)
            pinnaPeakL.setPeak(sr, 4_200.0, 1.6, 3.2)
            pinnaPeakR.setPeak(sr, 4_400.0, 1.6, 3.0)
            pinnaNotchL.setPeak(sr, 8_400.0, 3.0, -3.5)
            pinnaNotchR.setPeak(sr, 8_700.0, 3.0, -3.2)

            // 03: Dolby-style early reflection + dialogue presence
            val dolbySize = msToFrames(sr, 24.0).coerceAtLeast(16)
            dolbyEarlyL = FloatArray(dolbySize)
            dolbyEarlyR = FloatArray(dolbySize)
            dolbyVoiceMid.setPeak(sr, 2_200.0, 1.1, 2.2)

            // 04: Stereo widening Haas decorrelation (~10 ms)
            val haasSize = msToFrames(sr, 12.0).coerceAtLeast(8)
            widenHaasL = FloatArray(haasSize)
            widenHaasR = FloatArray(haasSize)

            // 05: Deep bass shelf (~64 Hz)
            bassShelfL.setLowShelf(sr, 64.0, 0.85, 6.5)
            bassShelfR.setLowShelf(sr, 64.0, 0.85, 6.5)

            // 06: Crystal air shelf (~9.5 kHz)
            airShelfL.setHighShelf(sr, 9_500.0, 0.75, 4.0)
            airShelfR.setHighShelf(sr, 9_500.0, 0.75, 4.0)

            // 07: Shimmer reverb tank + octave pitch shifter (~160 ms pitch buffer)
            shimCombs = Array(FX_COMBS * 2) { i ->
                val spread = if (i >= FX_COMBS) 23 else 0
                FloatArray(((SHIM_COMBS[i % FX_COMBS] + spread) * scale).roundToInt().coerceAtLeast(16))
            }
            shimAllpass = Array(FX_ALLPASS * 2) { i ->
                val spread = if (i >= FX_ALLPASS) 19 else 0
                FloatArray(((SHIM_ALLPASS[i % FX_ALLPASS] + spread) * scale).roundToInt().coerceAtLeast(8))
            }
            shimDamp = exp(-2.0 * PI * 5_800.0.coerceAtMost(sr * 0.45) / sr).toFloat()
            val shimDecaySamples = 3.2 * sr
            for (i in shimCombs.indices) {
                shimCombFb[i] = 10.0.pow(-3.0 * shimCombs[i].size / shimDecaySamples).toFloat()
            }
            shimNorm = tankNormalise(shimCombFb, shimDamp)
            val pitchLen = msToFrames(sr, 140.0).coerceAtLeast(512)
            shimPitchBufL = FloatArray(pitchLen)
            shimPitchBufR = FloatArray(pitchLen)

            // 08: Cinematic hall pre-delay + early reflections + wide late tank
            hallPreDelay = FloatArray(msToFrames(sr, 45.0).coerceAtLeast(16))
            hallPreFrames = msToFrames(sr, 35.0).coerceIn(1, hallPreDelay.size - 1)
            hallEarlyL = FloatArray(msToFrames(sr, 80.0).coerceAtLeast(32))
            hallEarlyR = FloatArray(msToFrames(sr, 80.0).coerceAtLeast(32))
            val tapsLMs = doubleArrayOf(13.0, 21.0, 31.0, 42.0, 53.0, 67.0)
            val tapsRMs = doubleArrayOf(17.0, 26.0, 35.0, 46.0, 59.0, 72.0)
            for (t in 0 until EARLY_TAPS) {
                hallEarlyTapsL[t] = msToFrames(sr, tapsLMs[t]).coerceIn(1, hallEarlyL.size - 1)
                hallEarlyTapsR[t] = msToFrames(sr, tapsRMs[t]).coerceIn(1, hallEarlyR.size - 1)
            }
            hallCombs = Array(FX_COMBS * 2) { i ->
                val spread = if (i >= FX_COMBS) 29 else 0
                FloatArray(((HALL_COMBS[i % FX_COMBS] + spread) * scale).roundToInt().coerceAtLeast(16))
            }
            hallAllpass = Array(FX_ALLPASS * 2) { i ->
                val spread = if (i >= FX_ALLPASS) 23 else 0
                FloatArray(((HALL_ALLPASS[i % FX_ALLPASS] + spread) * scale).roundToInt().coerceAtLeast(8))
            }
            hallDamp = exp(-2.0 * PI * 3_600.0.coerceAtMost(sr * 0.45) / sr).toFloat()
            val hallDecaySamples = 3.8 * sr
            for (i in hallCombs.indices) {
                hallCombFb[i] = 10.0.pow(-3.0 * hallCombs[i].size / hallDecaySamples).toFloat()
            }
            hallNorm = tankNormalise(hallCombFb, hallDamp)

            // 09: Dynamic surround rear ambience (~30 ms)
            val dynSize = msToFrames(sr, 32.0).coerceAtLeast(16)
            dynDelayL = FloatArray(dynSize)
            dynDelayR = FloatArray(dynSize)

            // 10: Doppler moving-source delay (~95 ms max span)
            dopplerMinDelay = (sr * 0.004).toFloat()
            dopplerMaxSpan = (sr * 0.042).toFloat()
            val dopplerBufSize = (dopplerMinDelay + dopplerMaxSpan + 32f).roundToInt().coerceAtLeast(128)
            dopplerBufL = FloatArray(dopplerBufSize)
            dopplerBufR = FloatArray(dopplerBufSize)

            limiter.configure(sampleRate)
        }
        applied = null
        reset()
    }

    /** Clears all delay lines and filter histories (for seek or stream change). */
    fun reset() {
        orbitDelayL.fill(0f); orbitDelayR.fill(0f); orbitIdx = 0; orbitLpL = 0f; orbitLpR = 0f
        orbitRoomL.fill(0f); orbitRoomR.fill(0f); orbitRoomIdx = 0; orbitRoomLpL = 0f; orbitRoomLpR = 0f

        binDelayL.fill(0f); binDelayR.fill(0f); binIdx = 0; binHeadLpL = 0f; binHeadLpR = 0f
        pinnaPeakL.reset(); pinnaPeakR.reset(); pinnaNotchL.reset(); pinnaNotchR.reset()

        dolbyMidLp = 0f; dolbySideLp = 0f
        dolbyEarlyL.fill(0f); dolbyEarlyR.fill(0f); dolbyEarlyIdx = 0; dolbyEarlyLpL = 0f; dolbyEarlyLpR = 0f
        dolbyVoiceMid.reset(); dolbyEnv = 0.1f

        widenBassLp = 0f; widenHaasL.fill(0f); widenHaasR.fill(0f); widenHaasIdx = 0
        widenHaasLpL = 0f; widenHaasLpR = 0f

        bassSplitLpL = 0f; bassSplitLpR = 0f; bassDcLpL = 0f; bassDcLpR = 0f
        bassShelfL.reset(); bassShelfR.reset()

        excLp1L = 0f; excLp1R = 0f; excLp2L = 0f; excLp2R = 0f; excDcLpL = 0f; excDcLpR = 0f
        airShelfL.reset(); airShelfR.reset()

        shimCombs.forEach { it.fill(0f) }; shimCombIdx.fill(0); shimCombStore.fill(0f)
        shimAllpass.forEach { it.fill(0f) }; shimApIdx.fill(0)
        shimPitchBufL.fill(0f); shimPitchBufR.fill(0f); shimPitchWrite = 0
        shimFeedbackLpL = 0f; shimFeedbackLpR = 0f

        hallPreDelay.fill(0f); hallPreIdx = 0
        hallEarlyL.fill(0f); hallEarlyR.fill(0f); hallEarlyIdx = 0; hallEarlyLpL = 0f; hallEarlyLpR = 0f
        hallCombs.forEach { it.fill(0f) }; hallCombIdx.fill(0); hallCombStore.fill(0f)
        hallAllpass.forEach { it.fill(0f) }; hallApIdx.fill(0)

        dynFastEnv = 0f; dynSlowEnv = 0f; dynSideEnv = 0f
        dynDelayL.fill(0f); dynDelayR.fill(0f); dynIdx = 0; dynLpL = 0f; dynLpR = 0f; dynBassLp = 0f

        dopplerBufL.fill(0f); dopplerBufR.fill(0f); dopplerWrite = 0; dopplerLpL = 0f; dopplerLpR = 0f
        limiter.reset()
    }

    /** Processes [sampleCount] interleaved Float32 samples of [samples] in place. */
    fun process(samples: FloatArray, sampleCount: Int) {
        val channels = channelCount
        if (sampleRate <= 0 || channels < 1 || sampleCount < channels) return

        val aimed = target
        if (aimed !== applied) aim(aimed)

        if (!isActive) {
            if (!hasAnyTarget()) return
            isActive = true
        }

        val sr = sampleRate.toDouble()
        val isStereo = channels >= 2
        val end = sampleCount - channels + 1
        var idx = 0

        val g = glideCoeff

        while (idx < end) {
            // Smoothly glide every effect's wet mix to eliminate zipper/clicks
            for (e in 0 until EFFECT_COUNT) {
                mix[e] += g * (mixTarget[e] - mix[e])
            }

            var l = samples[idx]
            var r = if (isStereo) samples[idx + 1] else l

            // --- 05: Deep Bass Enhancement ---
            val mBass = mix[ORD_BASS]
            if (mBass > ACTIVE_EPS) {
                bassSplitLpL += bassLpCoeff * (l - bassSplitLpL)
                bassSplitLpR += bassLpCoeff * (r - bassSplitLpR)
                val subL = bassSplitLpL
                val subR = bassSplitLpR
                val drive = 1.6f + 2.4f * intensityVal[ORD_BASS]
                // Asymmetric soft saturation generates warm 2nd & 3rd bass harmonics
                val satL = tanh((subL * drive).toDouble()).toFloat() - subL * 0.35f + 0.14f * subL * subL * drive
                val satR = tanh((subR * drive).toDouble()).toFloat() - subR * 0.35f + 0.14f * subR * subR * drive
                bassDcLpL += bassDcCoeff * (satL - bassDcLpL)
                bassDcLpR += bassDcCoeff * (satR - bassDcLpR)
                val harmL = satL - bassDcLpL
                val harmR = satR - bassDcLpR

                val shelfL = bassShelfL.process(l)
                val shelfR = bassShelfR.process(r)
                val wetL = shelfL + harmL * 0.24f * intensityVal[ORD_BASS]
                val wetR = shelfR + harmR * 0.24f * intensityVal[ORD_BASS]
                l += (wetL - l) * mBass
                r += (wetR - r) * mBass
            }

            // --- 06: Crystal Clear Exciter ---
            val mExc = mix[ORD_EXCITER]
            if (mExc > ACTIVE_EPS) {
                // 2-pole gentle high-pass around ~3.2 kHz
                excLp1L += excSplitCoeff * (l - excLp1L)
                excLp2L += excSplitCoeff * (excLp1L - excLp2L)
                excLp1R += excSplitCoeff * (r - excLp1R)
                excLp2R += excSplitCoeff * (excLp1R - excLp2R)
                val hiL = l - excLp2L
                val hiR = r - excLp2R

                val drive = 2.2f + 3.8f * intensityVal[ORD_EXCITER]
                val hL = softExcite(hiL, drive)
                val hR = softExcite(hiR, drive)
                excDcLpL += excDcCoeff * (hL - excDcLpL)
                excDcLpR += excDcCoeff * (hR - excDcLpR)
                val airL = airShelfL.process(l)
                val airR = airShelfR.process(r)
                val excAmount = 0.28f * intensityVal[ORD_EXCITER]
                val wetL = airL + (hL - excDcLpL) * excAmount
                val wetR = airR + (hR - excDcLpR) * excAmount
                l += (wetL - l) * mExc
                r += (wetR - r) * mExc
            }

            // --- 04: Stereo Widening (bass-mono-safe Mid/Side + Haas tap) ---
            val mWiden = mix[ORD_WIDEN]
            if (isStereo && mWiden > ACTIVE_EPS) {
                val mid = (l + r) * 0.5f
                val side = (l - r) * 0.5f
                widenBassLp += lp125Coeff * (side - widenBassLp)
                val sideLow = widenBassLp
                val sideHigh = side - sideLow

                val widthGain = 1.0f + 1.45f * intensityVal[ORD_WIDEN]
                val wideSide = sideLow * 0.55f + sideHigh * widthGain

                // Short Haas decorrelation tap (~9 ms)
                val hSize = widenHaasL.size
                val hRead = (widenHaasIdx + 1) % hSize
                widenHaasLpL += lp2kCoeff * (widenHaasR[hRead] - widenHaasLpL)
                widenHaasLpR += lp2kCoeff * (widenHaasL[hRead] - widenHaasLpR)
                widenHaasL[widenHaasIdx] = sideHigh
                widenHaasR[widenHaasIdx] = -sideHigh
                widenHaasIdx = hRead

                val trim = 1f / (1f + 0.14f * intensityVal[ORD_WIDEN])
                val wetL = (mid + wideSide + widenHaasLpL * 0.18f * intensityVal[ORD_WIDEN]) * trim
                val wetR = (mid - wideSide + widenHaasLpR * 0.18f * intensityVal[ORD_WIDEN]) * trim
                l += (wetL - l) * mWiden
                r += (wetR - r) * mWiden
            }

            // --- 03: Dolby-style Spatial Enhancement ---
            val mDolby = mix[ORD_DOLBY]
            if (isStereo && mDolby > ACTIVE_EPS) {
                val rawMid = (l + r) * 0.5f
                val side = (l - r) * 0.5f
                val focusMid = dolbyVoiceMid.process(rawMid)

                dolbyMidLp += lp150Coeff * (rawMid - dolbyMidLp)
                dolbySideLp += lp600Coeff * (side - dolbySideLp)
                val sideHi = side - dolbySideLp

                // Gentle loudness envelope anchors quiet center content
                val energy = abs(rawMid) + abs(side) * 0.5f
                val envCoeff = if (energy > dolbyEnv) fastAttackCoeff else slowReleaseCoeff
                dolbyEnv += envCoeff * (energy - dolbyEnv)
                val lift = (1.06f / (1f + 0.18f * dolbyEnv)).coerceIn(0.88f, 1.12f)

                val dSize = dolbyEarlyL.size
                val dRead = (dolbyEarlyIdx + 1) % dSize
                dolbyEarlyLpL += lp3500Coeff * (dolbyEarlyR[dRead] - dolbyEarlyLpL)
                dolbyEarlyLpR += lp3500Coeff * (dolbyEarlyL[dRead] - dolbyEarlyLpR)
                dolbyEarlyL[dolbyEarlyIdx] = sideHi * 0.7f + rawMid * 0.3f
                dolbyEarlyR[dolbyEarlyIdx] = -sideHi * 0.7f + rawMid * 0.3f
                dolbyEarlyIdx = dRead

                val amt = intensityVal[ORD_DOLBY]
                val wideSide = dolbySideLp * (1f + 0.4f * amt) + sideHi * (1f + 1.25f * amt)
                val center = (rawMid * (1f - 0.35f * amt) + focusMid * (0.35f * amt)) * lift
                val refl = 0.24f * amt
                val trim = 1f / (1f + 0.18f * amt)
                val wetL = (center + wideSide + dolbyEarlyLpL * refl) * trim
                val wetR = (center - wideSide + dolbyEarlyLpR * refl) * trim
                l += (wetL - l) * mDolby
                r += (wetR - r) * mDolby
            }

            // --- 02: 3D Binaural (ITD + Head-shadow ILD + Pinna EQ) ---
            val mBin = mix[ORD_BINAURAL]
            if (isStereo && mBin > ACTIVE_EPS) {
                val amt = intensityVal[ORD_BINAURAL]
                // speed steers virtual azimuth bias: 0 = left, 0.5 = centered wide arc, 1 = right
                val azim = (speedVal[ORD_BINAURAL] * 2f - 1f) * 0.85f
                val maxItd = (sr * 0.00058).toFloat() // 0.58 ms max interaural time difference
                val baseItd = (sr * 0.00018).toFloat()

                val bSize = binDelayL.size
                binDelayL[binIdx] = l
                binDelayR[binIdx] = r
                val itdL = (baseItd + maxItd * (0.5f + 0.5f * azim)).coerceIn(0f, bSize - 2f)
                val itdR = (baseItd + maxItd * (0.5f - 0.5f * azim)).coerceIn(0f, bSize - 2f)
                val dL = readFractional(binDelayL, binIdx, itdL)
                val dR = readFractional(binDelayR, binIdx, itdR)
                binIdx = if (binIdx + 1 == bSize) 0 else binIdx + 1

                // Far-ear head-shadow low-pass crossfeed
                binHeadLpL += lp2kCoeff * (dR - binHeadLpL)
                binHeadLpR += lp2kCoeff * (dL - binHeadLpR)

                val pL = pinnaNotchL.process(pinnaPeakL.process(dL))
                val pR = pinnaNotchR.process(pinnaPeakR.process(dR))
                val gainL = 1f - 0.16f * azim * amt
                val gainR = 1f + 0.16f * azim * amt
                val cross = 0.22f * amt
                val wetL = (pL * gainL + binHeadLpL * cross) * 0.90f
                val wetR = (pR * gainR + binHeadLpR * cross) * 0.90f
                l += (wetL - l) * mBin
                r += (wetR - r) * mBin
            }

            // --- 01: 8D Spatial (360° rotating orbit + ITD + head-shadow + room) ---
            val m8d = mix[ORD_8D]
            if (isStereo && m8d > ACTIVE_EPS) {
                val freqHz = 0.05 + 0.30 * speedVal[ORD_8D]
                orbitPhase += (2.0 * PI * freqHz) / sr
                if (orbitPhase >= 2.0 * PI) orbitPhase -= 2.0 * PI

                val x = sin(orbitPhase).toFloat() // -1 (left) .. +1 (right)
                val z = cos(orbitPhase).toFloat() // +1 (front) .. -1 (behind)
                val amt = intensityVal[ORD_8D]

                // Equal-power pan curve around the listener
                val panAngle = (0.25 + 0.25 * x * amt) * PI
                val panL = cos(panAngle).toFloat() * 1.15f
                val panR = sin(panAngle).toFloat() * 1.15f

                val mono = (l + r) * 0.5f
                val stereoBlendL = l * (1f - 0.55f * amt) + mono * (0.55f * amt)
                val stereoBlendR = r * (1f - 0.55f * amt) + mono * (0.55f * amt)

                val oSize = orbitDelayL.size
                orbitDelayL[orbitIdx] = stereoBlendL
                orbitDelayR[orbitIdx] = stereoBlendR
                val itdSpan = (sr * 0.00062).toFloat() * amt
                val delayL = (itdSpan * (0.5f + 0.5f * x)).coerceIn(0f, oSize - 2f)
                val delayR = (itdSpan * (0.5f - 0.5f * x)).coerceIn(0f, oSize - 2f)
                val delayedL = readFractional(orbitDelayL, orbitIdx, delayL)
                val delayedR = readFractional(orbitDelayR, orbitIdx, delayR)
                orbitIdx = if (orbitIdx + 1 == oSize) 0 else orbitIdx + 1

                // Darken slightly when passing behind the listener's head (z < 0)
                val rearDark = (1f - z) * 0.5f // 0 front .. 1 back
                val shadowCoeff = lp4500Coeff + (lp2kCoeff - lp4500Coeff) * rearDark
                orbitLpL += shadowCoeff * (delayedL - orbitLpL)
                orbitLpR += shadowCoeff * (delayedR - orbitLpR)
                val headL = delayedL * (1f - 0.45f * rearDark) + orbitLpL * (0.45f * rearDark)
                val headR = delayedR * (1f - 0.45f * rearDark) + orbitLpR * (0.45f * rearDark)

                // Externalizing ambient room tap so the orbit feels outside the head
                val rSize = orbitRoomL.size
                val rRead = (orbitRoomIdx + 1) % rSize
                orbitRoomLpL += lp3500Coeff * (orbitRoomR[rRead] - orbitRoomLpL)
                orbitRoomLpR += lp3500Coeff * (orbitRoomL[rRead] - orbitRoomLpR)
                orbitRoomL[orbitRoomIdx] = headL * panL
                orbitRoomR[orbitRoomIdx] = headR * panR
                orbitRoomIdx = rRead

                val wetL = (headL * panL + orbitRoomLpL * 0.16f * amt) * 0.92f
                val wetR = (headR * panR + orbitRoomLpR * 0.16f * amt) * 0.92f
                l += (wetL - l) * m8d
                r += (wetR - r) * m8d
            }

            // --- 09: Dynamic Surround (envelope-driven adaptive ambience) ---
            val mDyn = mix[ORD_DYN_SURROUND]
            if (isStereo && mDyn > ACTIVE_EPS) {
                val mid = (l + r) * 0.5f
                val side = (l - r) * 0.5f
                val absMid = abs(mid)
                val absSide = abs(side)

                val spd = speedVal[ORD_DYN_SURROUND]
                val atk = fastAttackCoeff * (0.6f + 1.2f * spd)
                val rel = slowReleaseCoeff * (0.5f + 1.4f * spd)
                dynFastEnv += (if (absMid > dynFastEnv) atk else rel) * (absMid - dynFastEnv)
                dynSlowEnv += (slowReleaseCoeff * 0.25f) * (absMid - dynSlowEnv)
                dynSideEnv += (if (absSide > dynSideEnv) atk else rel) * (absSide - dynSideEnv)

                val swell = ((dynFastEnv - dynSlowEnv * 0.85f) * 4.5f + dynFastEnv * 1.4f).coerceIn(0f, 1.4f)
                val amt = intensityVal[ORD_DYN_SURROUND]
                val dynWidth = 1f + amt * (0.35f + 1.15f * swell)

                dynBassLp += lp150Coeff * (side - dynBassLp)
                val sideHi = side - dynBassLp
                val expandedSide = dynBassLp * 0.7f + sideHi * dynWidth

                val dSize = dynDelayL.size
                val dRead = (dynIdx + 1) % dSize
                dynLpL += lp3500Coeff * (dynDelayR[dRead] - dynLpL)
                dynLpR += lp3500Coeff * (dynDelayL[dRead] - dynLpR)
                dynDelayL[dynIdx] = expandedSide * 0.8f
                dynDelayR[dynIdx] = -expandedSide * 0.8f
                dynIdx = dRead

                val send = 0.28f * amt * (0.35f + 0.65f * swell)
                val trim = 1f / (1f + 0.16f * amt)
                val wetL = (mid + expandedSide + dynLpL * send) * trim
                val wetR = (mid - expandedSide + dynLpR * send) * trim
                l += (wetL - l) * mDyn
                r += (wetR - r) * mDyn
            }

            // --- 10: Doppler Movement (moving distance delay + air LPF + pan) ---
            val mDop = mix[ORD_DOPPLER]
            if (isStereo && mDop > ACTIVE_EPS) {
                val freqHz = 0.08 + 0.48 * speedVal[ORD_DOPPLER]
                dopplerPhase += (2.0 * PI * freqHz) / sr
                if (dopplerPhase >= 2.0 * PI) dopplerPhase -= 2.0 * PI

                val amt = intensityVal[ORD_DOPPLER]
                // Lateral sweep & normalized radial distance (0 = closest, 1 = farthest)
                val lateral = cos(dopplerPhase).toFloat()
                val dist = (0.5 + 0.5 * sin(dopplerPhase)).toFloat()

                dopplerBufL[dopplerWrite] = l
                dopplerBufR[dopplerWrite] = r
                val delayFrames = (dopplerMinDelay + dist * dopplerMaxSpan * amt)
                    .coerceIn(1f, dopplerBufL.size - 2f)
                val rawL = readFractional(dopplerBufL, dopplerWrite, delayFrames)
                val rawR = readFractional(dopplerBufR, dopplerWrite, delayFrames)
                dopplerWrite = if (dopplerWrite + 1 == dopplerBufL.size) 0 else dopplerWrite + 1

                // Inverse-distance level attenuation + air absorption low-pass
                val distGain = 1f / (1f + 0.85f * amt * dist)
                val airCoeff = lp4500Coeff + (lp600Coeff - lp4500Coeff) * (dist * amt)
                dopplerLpL += airCoeff * (rawL - dopplerLpL)
                dopplerLpR += airCoeff * (rawR - dopplerLpR)
                val filteredL = rawL * (1f - 0.6f * dist * amt) + dopplerLpL * (0.6f * dist * amt)
                val filteredR = rawR * (1f - 0.6f * dist * amt) + dopplerLpR * (0.6f * dist * amt)

                val panAngle = (0.25 + 0.23 * lateral * amt) * PI
                val gL = cos(panAngle).toFloat() * 1.25f * distGain
                val gR = sin(panAngle).toFloat() * 1.25f * distGain
                val wetL = filteredL * gL
                val wetR = filteredR * gR
                l += (wetL - l) * mDop
                r += (wetR - r) * mDop
            }

            // --- 07: Shimmer Reverb (tank + Hann-windowed +12st octave shimmer) ---
            val mShim = mix[ORD_SHIMMER]
            if (mShim > ACTIVE_EPS) {
                val monoFeed = (l + r) * 0.36f
                // Dual-head octave-up pitch shifter fed from previous reverb feedback
                val pLen = shimPitchBufL.size
                shimPitchBufL[shimPitchWrite] = flushDenormal(shimFeedbackLpL)
                shimPitchBufR[shimPitchWrite] = flushDenormal(shimFeedbackLpR)

                // Read head moves 2x faster (delta = -1 sample/frame relative to write) => +12 semitones
                shimGrainPhase += 1.0 / (pLen * 0.5)
                if (shimGrainPhase >= 1.0) shimGrainPhase -= 1.0
                val pA = shimGrainPhase
                val pB = if (pA + 0.5 >= 1.0) pA - 0.5 else pA + 0.5
                val wA = (0.5 * (1.0 - cos(2.0 * PI * pA))).toFloat()
                val wB = (0.5 * (1.0 - cos(2.0 * PI * pB))).toFloat()
                val dA = ((1.0 - pA) * (pLen - 4.0) + 1.0).toFloat()
                val dB = ((1.0 - pB) * (pLen - 4.0) + 1.0).toFloat()

                val octL = readFractional(shimPitchBufL, shimPitchWrite, dA) * wA +
                    readFractional(shimPitchBufL, shimPitchWrite, dB) * wB
                val octR = readFractional(shimPitchBufR, shimPitchWrite, dA) * wA +
                    readFractional(shimPitchBufR, shimPitchWrite, dB) * wB
                shimPitchWrite = if (shimPitchWrite + 1 == pLen) 0 else shimPitchWrite + 1

                val shimFb = 0.25f + 0.42f * speedVal[ORD_SHIMMER]
                val feedL = monoFeed + octL * shimFb
                val feedR = monoFeed + octR * shimFb

                var tankL = 0f
                var tankR = 0f
                for (c in 0 until FX_COMBS) {
                    tankL += stepComb(shimCombs, shimCombIdx, shimCombStore, shimCombFb, shimDamp, c, feedL)
                    tankR += stepComb(shimCombs, shimCombIdx, shimCombStore, shimCombFb, shimDamp, c + FX_COMBS, feedR)
                }
                for (a in 0 until FX_ALLPASS) {
                    tankL = stepAllpass(shimAllpass, shimApIdx, a, tankL)
                    tankR = stepAllpass(shimAllpass, shimApIdx, a + FX_ALLPASS, tankR)
                }
                // Warm the feedback slightly before pitching up so highs stay silky;
                // unit-energy scaling keeps shimmer strictly stable at any speed.
                val normShimL = tankL * shimNorm
                val normShimR = tankR * shimNorm
                shimFeedbackLpL += lp3500Coeff * (normShimL * 0.55f - shimFeedbackLpL)
                shimFeedbackLpR += lp3500Coeff * (normShimR * 0.55f - shimFeedbackLpR)

                val amt = intensityVal[ORD_SHIMMER] * mShim
                val dryKeep = 1f - 0.25f * amt
                l = l * dryKeep + normShimL * (0.95f * amt)
                r = r * dryKeep + normShimR * (0.95f * amt)
            }

            // --- 08: Cinematic Hall (pre-delay + 6-tap early reflections + wide late hall) ---
            val mHall = mix[ORD_HALL]
            if (mHall > ACTIVE_EPS) {
                val rawFeed = (l + r) * 0.5f

                // Pre-delay
                val preSize = hallPreDelay.size
                var preRead = hallPreIdx - hallPreFrames
                if (preRead < 0) preRead += preSize
                hallPreDelay[hallPreIdx] = rawFeed
                val preOut = hallPreDelay[preRead]
                hallPreIdx = if (hallPreIdx + 1 == preSize) 0 else hallPreIdx + 1

                // Early reflections cluster (6 prime-spaced taps per side)
                val eSize = hallEarlyL.size
                hallEarlyL[hallEarlyIdx] = preOut
                hallEarlyR[hallEarlyIdx] = rawFeed * 0.85f
                var earlyL = 0f
                var earlyR = 0f
                for (t in 0 until EARLY_TAPS) {
                    val sign = if (t and 1 == 0) 1f else -1f
                    val tapGain = EARLY_GAINS[t] * sign
                    var idxL = hallEarlyIdx - hallEarlyTapsL[t]
                    if (idxL < 0) idxL += eSize
                    var idxR = hallEarlyIdx - hallEarlyTapsR[t]
                    if (idxR < 0) idxR += eSize
                    earlyL += hallEarlyL[idxL] * tapGain
                    earlyR += hallEarlyR[idxR] * tapGain
                }
                hallEarlyIdx = if (hallEarlyIdx + 1 == eSize) 0 else hallEarlyIdx + 1
                hallEarlyLpL += lp3500Coeff * (earlyL - hallEarlyLpL)
                hallEarlyLpR += lp3500Coeff * (earlyR - hallEarlyLpR)

                // Slow organic stereo motion on hall tail
                hallModPhase += (2.0 * PI * 0.18) / sr
                if (hallModPhase >= 2.0 * PI) hallModPhase -= 2.0 * PI
                val mod = 0.08f * sin(hallModPhase).toFloat()

                val lateFeed = preOut * 0.42f + (hallEarlyLpL + hallEarlyLpR) * 0.14f
                var tankL = 0f
                var tankR = 0f
                for (c in 0 until FX_COMBS) {
                    tankL += stepComb(hallCombs, hallCombIdx, hallCombStore, hallCombFb, hallDamp, c, lateFeed)
                    tankR += stepComb(hallCombs, hallCombIdx, hallCombStore, hallCombFb, hallDamp, c + FX_COMBS, lateFeed)
                }
                for (a in 0 until FX_ALLPASS) {
                    tankL = stepAllpass(hallAllpass, hallApIdx, a, tankL)
                    tankR = stepAllpass(hallAllpass, hallApIdx, a + FX_ALLPASS, tankR)
                }

                val normHallL = tankL * hallNorm
                val normHallR = tankR * hallNorm
                val hallL = hallEarlyLpL * 0.38f + normHallL * 0.88f * (1f + mod) + normHallR * 0.18f
                val hallR = hallEarlyLpR * 0.38f + normHallR * 0.88f * (1f - mod) + normHallL * 0.18f
                val amt = intensityVal[ORD_HALL] * mHall
                val dryKeep = 1f - 0.22f * amt
                l = l * dryKeep + hallL * (0.78f * amt)
                r = r * dryKeep + hallR * (0.78f * amt)
            }

            // Safety linked peak limiter prevents stacked effects from hard-clipping
            val peak = maxOf(abs(l), abs(r))
            val limGain = limiter.gainFor(peak)
            l *= limGain
            r *= limGain

            if (channels == 1) {
                samples[idx] = (l + r) * 0.5f
            } else {
                samples[idx] = l
                samples[idx + 1] = r
                for (ch in 2 until channels) {
                    samples[idx + ch] *= limGain
                }
            }
            idx += channels
        }

        // Check whether every disabled effect has completely settled out
        if (!hasAnyTarget()) {
            var settled = true
            for (e in 0 until EFFECT_COUNT) {
                if (mix[e] > SETTLED_EPS) {
                    settled = false
                    break
                }
            }
            if (settled) {
                mix.fill(0f)
                isActive = false
                reset()
            }
        }
    }

    private fun aim(aimed: Target) {
        applied = aimed
        val entries = AudioEffectId.entries
        for (i in entries.indices) {
            val id = entries[i]
            val p = aimed.settings[id]
            val bypassedByAtmos = aimed.dolbyAtmosActive && id.isSpatial
            mixTarget[i] = if (p.enabled && !bypassedByAtmos) 1f else 0f
            intensityVal[i] = p.intensity
            speedVal[i] = p.speed
        }
    }

    private fun hasAnyTarget(): Boolean {
        for (i in 0 until EFFECT_COUNT) {
            if (mixTarget[i] > 0f) return true
        }
        return false
    }

    private fun stepComb(
        buffers: Array<FloatArray>,
        indices: IntArray,
        stores: FloatArray,
        feedback: FloatArray,
        damp: Float,
        slot: Int,
        input: Float,
    ): Float {
        val buf = buffers[slot]
        val at = indices[slot]
        val out = buf[at]
        val store = flushDenormal(out * (1f - damp) + stores[slot] * damp)
        stores[slot] = store
        buf[at] = input + store * feedback[slot]
        indices[slot] = if (at + 1 == buf.size) 0 else at + 1
        return out
    }

    private fun stepAllpass(
        buffers: Array<FloatArray>,
        indices: IntArray,
        slot: Int,
        input: Float,
    ): Float {
        val buf = buffers[slot]
        val at = indices[slot]
        val delayed = buf[at]
        buf[at] = flushDenormal(input + delayed * 0.5f)
        indices[slot] = if (at + 1 == buf.size) 0 else at + 1
        return delayed - input
    }

    /** Linearly interpolated fractional delay read relative to [writeIndex]. */
    private fun readFractional(buffer: FloatArray, writeIndex: Int, delaySamples: Float): Float {
        val size = buffer.size
        var readPos = writeIndex - delaySamples
        while (readPos < 0f) readPos += size
        while (readPos >= size) readPos -= size
        val i0 = readPos.toInt()
        val i1 = if (i0 + 1 == size) 0 else i0 + 1
        val frac = readPos - i0
        return buffer[i0] + (buffer[i1] - buffer[i0]) * frac
    }

    /** Asymmetric soft saturation for crisp harmonic excitation. */
    private fun softExcite(x: Float, drive: Float): Float {
        val d = x * drive
        val odd = d / (1f + abs(d))
        val even = 0.22f * d * d / (1f + abs(d))
        return odd + even
    }

    /**
     * Inverse RMS energy scaling for a 4-comb + 2-allpass Schroeder/Moorer tank,
     * keeping both Shimmer Reverb and Cinematic Hall strictly unit-energy and stable.
     */
    private fun tankNormalise(feedback: FloatArray, dampPole: Float): Float {
        val pole = dampPole.toDouble()
        val apEnergy = (1.0 + 1.0 / (1.0 - 0.5 * 0.5)).pow(FX_ALLPASS)
        var energy = 0.0
        val steps = 32
        for (slot in 0 until FX_COMBS) {
            val g = feedback[slot].toDouble()
            var mean = 0.0
            for (step in 0 until steps) {
                val omega = PI * (step + 0.5) / steps
                val lp = (1.0 - pole) * (1.0 - pole) / (1.0 - 2.0 * pole * cos(omega) + pole * pole)
                mean += 1.0 / (1.0 - g * g * lp)
            }
            energy += mean / steps
        }
        return (1.0 / sqrt(energy * apEnergy)).toFloat()
    }

    private fun flushDenormal(v: Float): Float = if (abs(v) < 1e-15f) 0f else v

    private fun onePoleCoeff(sampleRate: Double, cutoffHz: Double): Float {
        val fc = cutoffHz.coerceIn(10.0, sampleRate * 0.45)
        return (1.0 - exp(-2.0 * PI * fc / sampleRate)).toFloat()
    }

    private fun msToFrames(sampleRate: Double, ms: Double): Int =
        (sampleRate * ms / 1_000.0).roundToInt()

    /** Compact RBJ biquad filter (Direct Form II Transposed) for shelves & pinna EQ. */
    private class Biquad {
        private var b0 = 1f
        private var b1 = 0f
        private var b2 = 0f
        private var a1 = 0f
        private var a2 = 0f
        private var z1 = 0f
        private var z2 = 0f

        fun reset() {
            z1 = 0f
            z2 = 0f
        }

        fun process(x: Float): Float {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }

        fun setPeak(sampleRate: Double, freqHz: Double, q: Double, gainDb: Double) {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * freqHz.coerceAtMost(sampleRate * 0.45) / sampleRate
            val cosW = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha / a
            b0 = ((1.0 + alpha * a) / a0).toFloat()
            b1 = ((-2.0 * cosW) / a0).toFloat()
            b2 = ((1.0 - alpha * a) / a0).toFloat()
            a1 = ((-2.0 * cosW) / a0).toFloat()
            a2 = ((1.0 - alpha / a) / a0).toFloat()
        }

        fun setLowShelf(sampleRate: Double, freqHz: Double, q: Double, gainDb: Double) {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * freqHz.coerceAtMost(sampleRate * 0.45) / sampleRate
            val cosW = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
            val a0 = (a + 1.0) + (a - 1.0) * cosW + twoSqrtAAlpha
            b0 = (a * ((a + 1.0) - (a - 1.0) * cosW + twoSqrtAAlpha) / a0).toFloat()
            b1 = (2.0 * a * ((a - 1.0) - (a + 1.0) * cosW) / a0).toFloat()
            b2 = (a * ((a + 1.0) - (a - 1.0) * cosW - twoSqrtAAlpha) / a0).toFloat()
            a1 = (-2.0 * ((a - 1.0) + (a + 1.0) * cosW) / a0).toFloat()
            a2 = (((a + 1.0) + (a - 1.0) * cosW - twoSqrtAAlpha) / a0).toFloat()
        }

        fun setHighShelf(sampleRate: Double, freqHz: Double, q: Double, gainDb: Double) {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * freqHz.coerceAtMost(sampleRate * 0.45) / sampleRate
            val cosW = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
            val a0 = (a + 1.0) - (a - 1.0) * cosW + twoSqrtAAlpha
            b0 = (a * ((a + 1.0) + (a - 1.0) * cosW + twoSqrtAAlpha) / a0).toFloat()
            b1 = (-2.0 * a * ((a - 1.0) + (a + 1.0) * cosW) / a0).toFloat()
            b2 = (a * ((a + 1.0) + (a - 1.0) * cosW - twoSqrtAAlpha) / a0).toFloat()
            a1 = (2.0 * ((a - 1.0) - (a + 1.0) * cosW) / a0).toFloat()
            a2 = (((a + 1.0) - (a - 1.0) * cosW - twoSqrtAAlpha) / a0).toFloat()
        }
    }

    private companion object {
        val EFFECT_COUNT = AudioEffectId.entries.size

        val ORD_8D = AudioEffectId.SPATIAL_8D.ordinal
        val ORD_BINAURAL = AudioEffectId.BINAURAL_3D.ordinal
        val ORD_DOLBY = AudioEffectId.DOLBY_STYLE.ordinal
        val ORD_WIDEN = AudioEffectId.STEREO_WIDEN.ordinal
        val ORD_BASS = AudioEffectId.DEEP_BASS.ordinal
        val ORD_EXCITER = AudioEffectId.CRYSTAL_EXCITER.ordinal
        val ORD_SHIMMER = AudioEffectId.SHIMMER_REVERB.ordinal
        val ORD_HALL = AudioEffectId.CINEMATIC_HALL.ordinal
        val ORD_DYN_SURROUND = AudioEffectId.DYNAMIC_SURROUND.ordinal
        val ORD_DOPPLER = AudioEffectId.DOPPLER_MOVEMENT.ordinal

        const val FX_COMBS = 4
        const val FX_ALLPASS = 2
        const val EARLY_TAPS = 6

        val SHIM_COMBS = intArrayOf(1117, 1301, 1487, 1663)
        val SHIM_ALLPASS = intArrayOf(443, 277)

        val HALL_COMBS = intArrayOf(1291, 1523, 1759, 1987)
        val HALL_ALLPASS = intArrayOf(563, 349)

        val EARLY_GAINS = floatArrayOf(0.55f, 0.44f, 0.35f, 0.28f, 0.21f, 0.16f)

        const val GLIDE_SECONDS = 0.02
        const val ACTIVE_EPS = 1e-4f
        const val SETTLED_EPS = 1e-4f
    }
}
