package com.korenskoy.yandexmusic.data.player.eq

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The app's own equalizer inside the player's audio path: every track, station and file of both players (the
 * crossfade too) goes through it, on any device and Android version — no system effect is needed (a Teyes CC3 has
 * none). [settings] is read at each buffer: live slider changes solve the least-squares filter chain off the
 * playback thread and publish it atomically; the initial chain is cached across flushes.
 *
 * Takes 16-bit and float PCM (what the sink hands to added processors); anything else passes untouched.
 */
@UnstableApi
class EqualizerProcessor internal constructor(
    private val settings: () -> EqSettings,
    /** Called with every buffer on its way to the output: the journal sees an output that stopped taking sound. */
    private val onFed: (() -> Unit)?,
    dispatcher: CoroutineDispatcher
) : BaseAudioProcessor() {
    constructor(settings: () -> EqSettings, onFed: (() -> Unit)? = null) :
        this(settings, onFed, Dispatchers.Default)

    private data class PreparedChain(val settings: EqSettings, val sampleRate: Int, val chain: EqChain?)

    // A cancelled CPU-bound solve may finish late. It can only publish to its own request.
    private class Pending(val settings: EqSettings, val sampleRate: Int) {
        @Volatile
        var result: PreparedChain? = null
    }

    private val computeScope = CoroutineScope(SupervisorJob() + dispatcher)
    private var cachedChain: PreparedChain? = null
    private var pending: Pending? = null
    private var computeJob: Job? = null

    private var runner: EqRunner? = null
    private var shown: EqSettings? = null
    private var samples = FloatArray(0)
    private var shortScratch = ShortArray(0)

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val supported = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT || inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        return if (supported && inputAudioFormat.channelCount > 0) inputAudioFormat else AudioFormat.NOT_SET
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return
        onFed?.invoke()
        val format = inputAudioFormat
        val fresh = runner == null
        val run = runner ?: EqRunner(format.channelCount).also { runner = it }
        val now = settings()
        val sr = format.sampleRate
        val request = pending
        if (now == shown) {
            if (request != null) cancelPending()
        } else {
            val cached = cachedChain
            val prepared = when {
                cached != null && cached.sampleRate == sr && cached.settings == now -> cached
                now.isFlat -> PreparedChain(now, sr, null)
                // Apply the very first frame after configure/flush with the correct coefficients.
                fresh -> PreparedChain(now, sr, EqChain.of(now, sr))
                request != null && request.sampleRate == sr && request.settings == now -> request.result
                else -> {
                    cancelPending()
                    val next = Pending(now, sr)
                    pending = next
                    computeJob = computeScope.launch {
                        next.result = PreparedChain(now, sr, EqChain.of(now, sr))
                    }
                    null
                }
            }
            if (prepared != null) {
                cancelPending()
                cachedChain = prepared
                shown = now
                run.use(prepared.chain, now.enabled && prepared.chain != null)
                if (fresh) run.reset()
            }
        }
        val output = replaceOutputBuffer(remaining)
        if (run.idle) {
            output.put(inputBuffer)
            output.flip()
            return
        }
        val float = format.encoding == C.ENCODING_PCM_FLOAT
        val count = remaining / if (float) 4 else 2
        if (samples.size < count) samples = FloatArray(count)
        val input = inputBuffer.order(ByteOrder.nativeOrder())
        if (float) {
            input.asFloatBuffer().get(samples, 0, count)
        } else {
            if (shortScratch.size < count) shortScratch = ShortArray(count)
            input.asShortBuffer().get(shortScratch, 0, count)
            for (i in 0 until count) samples[i] = shortScratch[i] * INV_SHORT_SCALE
        }
        inputBuffer.position(inputBuffer.limit())
        run.process(samples, count / format.channelCount, sr)
        output.order(ByteOrder.nativeOrder())
        if (float) {
            output.asFloatBuffer().put(samples, 0, count)
        } else {
            for (i in 0 until count) {
                shortScratch[i] = (samples[i] * SHORT_SCALE).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            output.asShortBuffer().put(shortScratch, 0, count)
        }
        output.position(0)
        output.limit(remaining)
    }

    private fun cancelPending() {
        pending = null
        computeJob?.cancel()
        computeJob = null
    }

    // A seek or a new format: reset filter delay lines, keeping cached EqChain across flushes.
    override fun onFlush() {
        cancelPending()
        runner = null
        shown = null
    }

    override fun onReset() {
        cancelPending()
        cachedChain = null
        runner = null
        shown = null
        samples = FloatArray(0)
        shortScratch = ShortArray(0)
    }

    private companion object {
        const val SHORT_SCALE = 32768f
        const val INV_SHORT_SCALE = 1f / SHORT_SCALE
    }
}
