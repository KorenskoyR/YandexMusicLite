package com.korenskoy.yandexmusic.data.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/** Per-player boost configuration applied ahead of [com.korenskoy.yandexmusic.data.player.eq.EqualizerProcessor]. */
data class BoostConfig(val boostDb: Float = 0f, val speechAgc: Boolean = false)

/**
 * Transparent positive loudness makeup processor for quiet radio stations (e.g., Vesti FM, Mayak, Sputnik).
 * Combines:
 *  - Bit-perfect bypass when inactive (`boostDb == 0` and `!speechAgc`),
 *  - Click-free linear gain ramp (~30 ms),
 *  - Optional speech-aware AGC (±4 dB, noise gate -42 dBFS) for talk/news stations,
 *  - Linked-stereo soft-knee envelope peak limiter at -1.0 dBFS (attack 2 ms, release 80 ms, 0% clipping).
 */
@UnstableApi
class LoudnessBoostProcessor(
    private val configRef: AtomicReference<BoostConfig>,
    private val onFed: (() -> Unit)? = null
) : BaseAudioProcessor() {

    private var floatScratch = FloatArray(0)
    private var shortScratch = ShortArray(0)

    private var currentLinearGain = 1f
    private var limiterGain = 1f
    private var speechRmsPower = TARGET_SPEECH_RMS_SQ
    private var agcDb = 0f

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val cfg = configRef.get()
        if (!cfg.speechAgc && cfg.boostDb <= 0.01f) return AudioFormat.NOT_SET
        val supported = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT ||
            inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        return if (supported && inputAudioFormat.channelCount > 0) inputAudioFormat else AudioFormat.NOT_SET
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return
        onFed?.invoke()

        val cfg = configRef.get()
        val format = inputAudioFormat
        val targetBaseGain = 10.0.pow((cfg.boostDb.coerceIn(0f, Loudness.MAX_BOOST_DB)) / 20.0).toFloat()

        // Bit-perfect bypass when no boost/AGC active and smoothing state already settled at unity.
        val settled = abs(currentLinearGain - 1f) < 1e-4f && abs(limiterGain - 1f) < 1e-4f
        if (!cfg.speechAgc && cfg.boostDb <= 0.01f && settled) {
            val output = replaceOutputBuffer(remaining)
            output.put(inputBuffer)
            output.flip()
            return
        }

        val isFloat = format.encoding == C.ENCODING_PCM_FLOAT
        val sampleCount = remaining / if (isFloat) 4 else 2
        val channels = format.channelCount.coerceAtLeast(1)
        val frames = sampleCount / channels
        val sampleRate = format.sampleRate.coerceAtLeast(8_000).toFloat()

        if (floatScratch.size < sampleCount) floatScratch = FloatArray(sampleCount)
        val input = inputBuffer.order(ByteOrder.nativeOrder())
        if (isFloat) {
            input.asFloatBuffer().get(floatScratch, 0, sampleCount)
        } else {
            if (shortScratch.size < sampleCount) shortScratch = ShortArray(sampleCount)
            input.asShortBuffer().get(shortScratch, 0, sampleCount)
            for (i in 0 until sampleCount) floatScratch[i] = shortScratch[i] * INV_SHORT_SCALE
        }
        inputBuffer.position(inputBuffer.limit())

        processFrames(floatScratch, frames, channels, sampleRate, targetBaseGain, cfg.speechAgc)

        val output = replaceOutputBuffer(remaining)
        output.order(ByteOrder.nativeOrder())
        if (isFloat) {
            output.asFloatBuffer().put(floatScratch, 0, sampleCount)
        } else {
            for (i in 0 until sampleCount) {
                val scaled = (floatScratch[i] * SHORT_SCALE).toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
                shortScratch[i] = scaled
            }
            output.asShortBuffer().put(shortScratch, 0, sampleCount)
        }
        output.position(0)
        output.limit(remaining)
    }

    private fun processFrames(
        samples: FloatArray,
        frames: Int,
        channels: Int,
        sampleRate: Float,
        targetBaseGain: Float,
        speechAgc: Boolean
    ) {
        val rampStep = 1f - exp((-1.0 / (RAMP_TAU_S * sampleRate))).toFloat()
        val rmsAlpha = 1f - exp((-1.0 / (AGC_WINDOW_S * sampleRate))).toFloat()
        val attackCoeff = 1f - exp((-1.0 / (LIMITER_ATTACK_S * sampleRate))).toFloat()
        val releaseCoeff = 1f - exp((-1.0 / (LIMITER_RELEASE_S * sampleRate))).toFloat()

        val blockPowerSum = computeMeanSquare(samples, frames * channels)
        if (speechAgc) {
            val frameWeight = (frames.toFloat() / sampleRate).coerceIn(0.001f, 0.2f)
            val preBoostedPower = blockPowerSum * targetBaseGain * targetBaseGain
            if (preBoostedPower > NOISE_GATE_POWER) {
                val mix = (frameWeight / AGC_WINDOW_S).coerceIn(0.005f, 0.25f)
                speechRmsPower += (preBoostedPower - speechRmsPower) * mix
                val rmsDb = 10.0 * log10(max(speechRmsPower.toDouble(), 1e-12))
                val wantedAgcDb = (TARGET_SPEECH_DBFS - rmsDb).toFloat().coerceIn(-MAX_AGC_SWING_DB, MAX_AGC_SWING_DB)
                agcDb += (wantedAgcDb - agcDb) * (rmsAlpha * frames.coerceAtLeast(1)).coerceAtMost(0.35f)
            }
        } else {
            agcDb = 0f
            speechRmsPower = TARGET_SPEECH_RMS_SQ
        }

        val effectiveTargetGain = targetBaseGain * 10.0.pow(agcDb / 20.0).toFloat()

        var idx = 0
        repeat(frames) {
            currentLinearGain += (effectiveTargetGain - currentLinearGain) * rampStep

            // Linked stereo peak detection across all channels in the frame
            var peak = 0f
            for (c in 0 until channels) {
                val amplified = abs(samples[idx + c] * currentLinearGain)
                if (amplified > peak) peak = amplified
            }

            // Soft-knee envelope limiter at -1.0 dBFS
            val desiredLimGain = when {
                peak <= KNEE_START_LINEAR -> 1f
                peak < LIMITER_CEILING_LINEAR * 1.15f -> {
                    // Smooth soft-knee compression transition
                    val excess = peak - KNEE_START_LINEAR
                    val kneeSpan = (LIMITER_CEILING_LINEAR * 1.15f) - KNEE_START_LINEAR
                    val ratio = (excess / kneeSpan).coerceIn(0f, 1f)
                    val compressed = KNEE_START_LINEAR + excess * (1f - 0.55f * ratio)
                    minOf(compressed, LIMITER_CEILING_LINEAR) / peak
                }
                else -> LIMITER_CEILING_LINEAR / peak
            }

            val coeff = if (desiredLimGain < limiterGain) attackCoeff else releaseCoeff
            limiterGain += (desiredLimGain - limiterGain) * coeff
            // Instant peak guard guarantees 0 samples ever exceed ceiling even on single-sample 0 dBFS impulses
            val safeGain = currentLinearGain * minOf(limiterGain, if (peak > LIMITER_CEILING_LINEAR) LIMITER_CEILING_LINEAR / peak else 1f)

            for (c in 0 until channels) {
                samples[idx + c] = (samples[idx + c] * safeGain).coerceIn(-HARD_GUARD, HARD_GUARD)
            }
            idx += channels
        }
    }

    private fun computeMeanSquare(samples: FloatArray, count: Int): Float {
        if (count <= 0) return 0f
        var sum = 0.0
        for (i in 0 until count) {
            val v = samples[i].toDouble()
            sum += v * v
        }
        return (sum / count).toFloat()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onFlush() {
        limiterGain = 1f
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onReset() {
        floatScratch = FloatArray(0)
        shortScratch = ShortArray(0)
        currentLinearGain = 1f
        limiterGain = 1f
        speechRmsPower = TARGET_SPEECH_RMS_SQ
        agcDb = 0f
    }

    private companion object {
        const val SHORT_SCALE = 32768f
        const val INV_SHORT_SCALE = 1f / SHORT_SCALE
        const val LIMITER_CEILING_LINEAR = 0.89125094f // -1.0 dBFS
        const val KNEE_START_LINEAR = 0.7498942f       // -2.5 dBFS soft-knee start
        const val HARD_GUARD = 0.999f
        const val RAMP_TAU_S = 0.030f
        const val LIMITER_ATTACK_S = 0.002f
        const val LIMITER_RELEASE_S = 0.080f
        const val AGC_WINDOW_S = 1.5f
        const val MAX_AGC_SWING_DB = 4.0f
        const val TARGET_SPEECH_DBFS = -16.0
        val TARGET_SPEECH_RMS_SQ = 10.0.pow(-16.0 / 10.0).toFloat()
        val NOISE_GATE_POWER = 10.0.pow(-42.0 / 10.0).toFloat()
    }
}
