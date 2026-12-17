package com.korenskoy.yandexmusic.data.player.eq

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference

/**
 * The app's own equalizer inside the player's audio path: every track, station and file of both players (the
 * crossfade too) goes through it, on any device and Android version — no system effect is needed (a Teyes CC3 has
 * none). [settings] is read at each buffer: live slider changes solve the least-squares filter chain off the
 * playback thread and publish it atomically; the initial chain is cached across flushes.
 *
 * Takes 16-bit and float PCM (what the sink hands to added processors); anything else passes untouched.
 */
@UnstableApi
class EqualizerProcessor(
    private val settings: () -> EqSettings,
    /** Called with every buffer on its way to the output: the journal sees an output that stopped taking sound. */
    private val onFed: (() -> Unit)? = null
) : BaseAudioProcessor() {
    private data class PreparedChain(val settings: EqSettings, val sampleRate: Int, val chain: EqChain?)

    private val computeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val cachedChain = AtomicReference<PreparedChain?>(null)
    @Volatile
    private var pendingSettings: EqSettings? = null
    @Volatile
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
        if (now !== shown) {
            val cached = cachedChain.get()
            when {
                cached != null && cached.sampleRate == sr && cached.settings == now -> {
                    shown = now
                    pendingSettings = null
                    run.use(cached.chain, now.enabled && !now.isFlat)
                    if (fresh) run.reset()
                }
                now.isFlat -> {
                    shown = now
                    pendingSettings = null
                    cachedChain.set(PreparedChain(now, sr, null))
                    run.use(null, false)
                    if (fresh) run.reset()
                }
                shown == null -> {
                    // First buffer after configure/flush: solve once synchronously so the very first frame has EQ applied.
                    val chain = EqChain.of(now, sr)
                    shown = now
                    pendingSettings = null
                    cachedChain.set(PreparedChain(now, sr, chain))
                    run.use(chain, now.enabled)
                    if (fresh) run.reset()
                }
                pendingSettings !== now -> {
                    // Live slider update while playing: keep playback thread lock-free and solve off-thread.
                    pendingSettings = now
                    computeJob?.cancel()
                    computeJob = computeScope.launch {
                        val chain = EqChain.of(now, sr)
                        cachedChain.set(PreparedChain(now, sr, chain))
                    }
                }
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

    // A seek or a new format: reset filter delay lines, keeping cached EqChain across flushes.
    override fun onFlush() {
        runner = null
        shown = null
    }

    override fun onReset() {
        computeJob?.cancel()
        computeJob = null
        pendingSettings = null
        cachedChain.set(null)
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
