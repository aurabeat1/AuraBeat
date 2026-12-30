package com.music.aurabeat.playback

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AudioEffectsTest {

    private val sampleRate = 48_000

    private fun testStereo(frames: Int): FloatArray {
        val out = FloatArray(frames * 2)
        for (i in 0 until frames) {
            val t = i.toDouble() / sampleRate
            // Rich multi-harmonic stereo test tone (sub bass + midrange + air)
            val bass = 0.25 * sin(2.0 * PI * 70.0 * t)
            val midL = 0.22 * sin(2.0 * PI * 440.0 * t)
            val midR = 0.22 * sin(2.0 * PI * 554.37 * t)
            val hi = 0.14 * sin(2.0 * PI * 5_200.0 * t)
            out[i * 2] = (bass + midL + hi).toFloat()
            out[i * 2 + 1] = (bass + midR - hi * 0.5).toFloat()
        }
        return out
    }

    private fun runInBlocks(
        processor: AudioEffectsProcessor,
        samples: FloatArray,
        channels: Int = 2,
        blockFrames: Int = 512,
    ) {
        val block = FloatArray(blockFrames * channels)
        var at = 0
        while (at < samples.size) {
            val count = minOf(block.size, samples.size - at)
            samples.copyInto(block, 0, at, at + count)
            processor.process(block, count)
            block.copyInto(samples, at, 0, count)
            at += count
        }
    }

    private fun diffRms(a: FloatArray, b: FloatArray): Double {
        var sum = 0.0
        for (i in a.indices) {
            val d = (a[i] - b[i]).toDouble()
            sum += d * d
        }
        return sqrt(sum / a.size)
    }

    private fun maxAbs(a: FloatArray): Float {
        var peak = 0f
        for (v in a) {
            val av = abs(v)
            if (av > peak) peak = av
        }
        return peak
    }

    @Test
    fun `settings encode and decode round trip accurately`() {
        var s = AudioEffectsSettings.DEFAULT
        s = s.withEffect(AudioEffectId.SPATIAL_8D, AudioEffectParams(true, 0.82f, 0.27f))
        s = s.withEffect(AudioEffectId.SHIMMER_REVERB, AudioEffectParams(true, 0.61f, 0.73f))
        s = s.withEffect(AudioEffectId.DOPPLER_MOVEMENT, AudioEffectParams(true, 0.44f, 0.91f))

        val decoded = AudioEffectsSettings.decode(s.encode())
        assertEquals(s, decoded)
        assertEquals(3, decoded.activeCount)
        assertTrue(decoded.isAnyEnabled)
        assertTrue(decoded.isAnySpatialEnabled)
    }

    @Test
    fun `corrupt or empty stored strings safely decode to defaults`() {
        assertEquals(AudioEffectsSettings.DEFAULT, AudioEffectsSettings.decode(null))
        assertEquals(AudioEffectsSettings.DEFAULT, AudioEffectsSettings.decode(""))
        assertEquals(AudioEffectsSettings.DEFAULT, AudioEffectsSettings.decode("bad:data;99:1:0.5:0.5"))

        val clamped = AudioEffectsSettings.decode("0:1:9.5:-2.0")
        assertTrue(clamped.isEnabled(AudioEffectId.SPATIAL_8D))
        assertEquals(1f, clamped[AudioEffectId.SPATIAL_8D].intensity)
        assertEquals(0f, clamped[AudioEffectId.SPATIAL_8D].speed)
    }

    @Test
    fun `idle processor leaves stereo buffer bit-identical`() {
        val input = testStereo(4_096)
        val output = input.copyOf()
        val p = AudioEffectsProcessor().apply {
            configure(sampleRate, 2)
            setTarget(AudioEffectsSettings.DEFAULT)
        }
        runInBlocks(p, output)
        assertContentEquals(input, output)
        assertFalse(p.isActive)
    }

    @Test
    fun `each of the 10 effects produces finite audible change on stereo audio`() {
        val input = testStereo(sampleRate / 2) // 0.5 seconds
        for (id in AudioEffectId.entries) {
            val output = input.copyOf()
            val p = AudioEffectsProcessor().apply {
                configure(sampleRate, 2)
                setTarget(
                    AudioEffectsSettings.DEFAULT.withEffect(
                        id,
                        AudioEffectParams(enabled = true, intensity = 0.85f, speed = 0.65f),
                    ),
                )
            }
            runInBlocks(p, output)

            assertTrue(output.all { it.isFinite() }, "Non-finite sample in $id")
            val peak = maxAbs(output)
            assertTrue(peak <= 1.0f, "Peak exceeded ceiling ($peak) in $id")
            val delta = diffRms(input, output)
            assertTrue(delta > 0.005, "Effect $id made almost no audible change (delta=$delta)")
        }
    }

    @Test
    fun `all 10 effects enabled simultaneously stay finite and limited`() {
        val input = testStereo(sampleRate / 2)
        val output = input.copyOf()
        var allOn = AudioEffectsSettings.DEFAULT
        for (id in AudioEffectId.entries) {
            allOn = allOn.withEffect(id, AudioEffectParams(true, 0.85f, 0.6f))
        }
        val p = AudioEffectsProcessor().apply {
            configure(sampleRate, 2)
            setTarget(allOn)
        }
        runInBlocks(p, output)
        assertTrue(output.all { it.isFinite() }, "Non-finite sample with all 10 effects active")
        assertTrue(maxAbs(output) <= 1.0f, "Peak exceeded limiter ceiling with all 10 effects active")
    }

    @Test
    fun `dolby atmos mode bypasses spatial effects while keeping tonal effects active`() {
        val input = testStereo(sampleRate / 3)

        // Spatial-only effect should stay untouched when Dolby Atmos is active
        val spatialOnly = input.copyOf()
        val pSpatial = AudioEffectsProcessor().apply {
            configure(sampleRate, 2)
            setDolbyAtmosActive(true)
            setTarget(AudioEffectsSettings.DEFAULT.withEnabled(AudioEffectId.SPATIAL_8D, true))
        }
        runInBlocks(pSpatial, spatialOnly)
        assertContentEquals(input, spatialOnly)

        // Tonal effect (Deep Bass) should still process when Dolby Atmos is active
        val bassOut = input.copyOf()
        val pBass = AudioEffectsProcessor().apply {
            configure(sampleRate, 2)
            setDolbyAtmosActive(true)
            setTarget(AudioEffectsSettings.DEFAULT.withEnabled(AudioEffectId.DEEP_BASS, true))
        }
        runInBlocks(pBass, bassOut)
        assertTrue(diffRms(input, bassOut) > 0.01, "Deep Bass should remain active during Dolby Atmos")
    }

    @Test
    fun `switching an effect off smoothly fades out and becomes inactive`() {
        val p = AudioEffectsProcessor().apply {
            configure(sampleRate, 2)
            setTarget(AudioEffectsSettings.DEFAULT.withEnabled(AudioEffectId.CINEMATIC_HALL, true))
        }
        runInBlocks(p, testStereo(4_096))
        assertTrue(p.isActive)

        p.setTarget(AudioEffectsSettings.DEFAULT)
        // Run ~0.5 s of silence so 20 ms glide settles below -80 dB
        runInBlocks(p, FloatArray(sampleRate / 2 * 2))
        assertFalse(p.isActive)
    }

    @Test
    fun `mono and 5_1 multichannel audio process safely without NaN`() {
        for (ch in listOf(1, 6)) {
            val frames = 4_096
            val data = FloatArray(frames * ch) { i ->
                (0.25 * sin(2.0 * PI * 220.0 * (i / ch) / sampleRate)).toFloat()
            }
            val p = AudioEffectsProcessor().apply {
                configure(sampleRate, ch)
                setTarget(AudioEffectsSettings.PRESET_CINEMA)
            }
            runInBlocks(p, data, channels = ch)
            assertTrue(data.all { it.isFinite() }, "Non-finite output for $ch channels")
            assertTrue(maxAbs(data) <= 1.0f, "Peak exceeded ceiling for $ch channels")
        }
    }
}
