package com.korenskoy.yandexmusic.data.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

class LoudnessDspTest {

    @Test
    fun splitForComputesAttenuationAndBoostSafely() {
        // Vesti FM (-23.7 LUFS) -> +9.7 dB boost, unity volume attenuation
        val vesti = Loudness.splitFor(-23.7, allowBoost = true)
        assertEquals(1f, vesti.attenuation, 1e-4f)
        assertEquals(9.7f, vesti.boostDb, 0.05f)

        // Mayak (-24.9 LUFS) -> +10.9 dB boost
        val mayak = Loudness.splitFor(-24.9, allowBoost = true)
        assertEquals(10.9f, mayak.boostDb, 0.05f)

        // Sputnik (-18.0 LUFS) -> +4.0 dB boost
        val sputnik = Loudness.splitFor(-18.0, allowBoost = true)
        assertEquals(4.0f, sputnik.boostDb, 0.05f)

        // Very quiet source caps at MAX_BOOST_DB (12 dB)
        val quiet = Loudness.splitFor(-32.0, allowBoost = true)
        assertEquals(Loudness.MAX_BOOST_DB, quiet.boostDb, 1e-4f)

        // Normal loud track (-8.0 LUFS) -> attenuates, boost = 0
        val loud = Loudness.splitFor(-8.0, allowBoost = true)
        assertEquals(0f, loud.boostDb, 1e-4f)
        assertEquals(Loudness.gainFor(-8.0), loud.attenuation, 1e-4f)

        // Disallowed boost keeps boost = 0
        val noBoost = Loudness.splitFor(-24.0, allowBoost = false)
        assertEquals(0f, noBoost.boostDb, 1e-4f)
        assertEquals(1f, noBoost.attenuation, 1e-4f)
    }

    @Test
    fun processorIsBitPerfectBypassWhenInactive() {
        val ref = AtomicReference(BoostConfig(0f, speechAgc = false))
        val proc = LoudnessBoostProcessor(ref)
        proc.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        proc.flush()

        val frames = 240
        val input = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder())
        val expected = ShortArray(frames * 2) { ((it * 131) % 7000 - 3500).toShort() }
        input.asShortBuffer().put(expected)
        input.position(0).limit(frames * 4)

        proc.queueInput(input)
        val output = proc.getOutput()
        assertEquals(frames * 4, output.remaining())
        val actual = ShortArray(frames * 2)
        output.order(ByteOrder.nativeOrder()).asShortBuffer().get(actual)
        expected.forEachIndexed { idx, s -> assertEquals(s, actual[idx]) }
    }

    @Test
    fun processorBoostsMinus24DbfsToTargetWithoutClippingOnImpulse() {
        val ref = AtomicReference(BoostConfig(boostDb = 10f, speechAgc = false))
        val proc = LoudnessBoostProcessor(ref)
        val sampleRate = 48_000
        proc.configure(AudioFormat(sampleRate, 2, C.ENCODING_PCM_FLOAT))
        proc.flush()

        // -24 dBFS sine wave (~480 ms = 23_040 frames)
        val ampMinus24 = 10.0.pow(-24.0 / 20.0).toFloat() * sqrt(2.0).toFloat()
        val frames = 24_000
        val inputFloats = FloatArray(frames * 2)
        for (f in 0 until frames) {
            val v = sin(2.0 * PI * 440.0 * f / sampleRate).toFloat() * ampMinus24
            inputFloats[f * 2] = v
            inputFloats[f * 2 + 1] = v
        }
        // Inject a sharp 0 dBFS transient at frame 20_000
        inputFloats[20_000 * 2] = 0.995f
        inputFloats[20_000 * 2 + 1] = -0.995f

        val inBuf = ByteBuffer.allocateDirect(inputFloats.size * 4).order(ByteOrder.nativeOrder())
        inBuf.asFloatBuffer().put(inputFloats)
        inBuf.position(0).limit(inputFloats.size * 4)

        proc.queueInput(inBuf)
        val outBuf = proc.getOutput()
        assertEquals(inputFloats.size * 4, outBuf.remaining())
        val outFloats = FloatArray(inputFloats.size)
        outBuf.order(ByteOrder.nativeOrder()).asFloatBuffer().get(outFloats)

        // Steady segment after ramp (frames 6000..18000): should sit near -14 dBFS (±1.5 dB)
        var sumSq = 0.0
        var count = 0
        for (f in 6_000 until 18_000) {
            val s = outFloats[f * 2].toDouble()
            sumSq += s * s
            count++
        }
        val rmsDbfs = 10.0 * log10(sumSq / count)
        assertTrue("Expected boosted RMS near -14.0 dBFS, got $rmsDbfs", rmsDbfs in -15.5..-12.5)

        // 0% clipping across the entire buffer including the 0 dBFS transient
        val maxAbs = outFloats.maxOf { abs(it) }
        assertTrue("Expected 0% clipping (< 1.0f), got maxAbs=$maxAbs", maxAbs < 1.0f)
        assertTrue("Expected limiter ceiling <= -0.8 dBFS (~0.912), got $maxAbs", maxAbs <= 0.915f)
    }

    @Test
    fun speechAgcLiftsQuietSpeechWhileGatingNoiseFloor() {
        val ref = AtomicReference(BoostConfig(boostDb = 0f, speechAgc = true))
        val proc = LoudnessBoostProcessor(ref)
        val sampleRate = 48_000
        proc.configure(AudioFormat(sampleRate, 2, C.ENCODING_PCM_FLOAT))
        proc.flush()

        // 1) Noise floor below -42 dBFS (-56 dBFS): AGC must NOT boost noise significantly
        val noiseAmp = 10.0.pow(-56.0 / 20.0).toFloat()
        val frames = 4_800
        val noiseBuf = FloatArray(frames * 2) { idx -> sin(2.0 * PI * 200.0 * (idx / 2) / sampleRate).toFloat() * noiseAmp }
        val inNoise = ByteBuffer.allocateDirect(noiseBuf.size * 4).order(ByteOrder.nativeOrder()).apply {
            asFloatBuffer().put(noiseBuf)
            position(0).limit(noiseBuf.size * 4)
        }
        proc.queueInput(inNoise)
        val outNoise = FloatArray(noiseBuf.size)
        proc.getOutput().order(ByteOrder.nativeOrder()).asFloatBuffer().get(outNoise)
        assertTrue(outNoise.maxOf { abs(it) } <= noiseAmp * 1.15f)

        // 2) Quiet speech (-26 dBFS) fed over several blocks should be lifted toward -16 dBFS (up to +4 dB)
        val speechAmp = 10.0.pow(-26.0 / 20.0).toFloat() * sqrt(2.0).toFloat()
        var lastRmsRatio = 1.0
        repeat(20) {
            val block = FloatArray(frames * 2) { idx -> sin(2.0 * PI * 320.0 * (idx / 2) / sampleRate).toFloat() * speechAmp }
            val buf = ByteBuffer.allocateDirect(block.size * 4).order(ByteOrder.nativeOrder()).apply {
                asFloatBuffer().put(block)
                position(0).limit(block.size * 4)
            }
            proc.queueInput(buf)
            val out = FloatArray(block.size)
            proc.getOutput().order(ByteOrder.nativeOrder()).asFloatBuffer().get(out)
            val inRms = sqrt(block.map { it.toDouble() * it }.average())
            val outRms = sqrt(out.map { it.toDouble() * it }.average())
            lastRmsRatio = outRms / inRms
        }
        assertTrue("Expected Speech AGC to lift quiet speech (ratio=$lastRmsRatio)", lastRmsRatio > 1.25)
    }
}
