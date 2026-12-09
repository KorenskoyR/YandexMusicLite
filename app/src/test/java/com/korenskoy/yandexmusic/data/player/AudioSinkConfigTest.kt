package com.korenskoy.yandexmusic.data.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import com.korenskoy.yandexmusic.data.player.eq.EqDesign
import com.korenskoy.yandexmusic.data.player.eq.EqSettings
import com.korenskoy.yandexmusic.data.player.eq.EqualizerProcessor
import com.korenskoy.yandexmusic.data.repository.PlayerRepositoryImpl
import com.korenskoy.yandexmusic.di.PlayerModule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class AudioSinkConfigTest {

    @Test
    fun audioTrackBufferUsesBalanced300To750MsForBluetoothAndAndroid16() {
        assertEquals(300_000, PlayerModule.AUDIO_TRACK_MIN_PCM_BUFFER_US)
        assertEquals(750_000, PlayerModule.AUDIO_TRACK_MAX_PCM_BUFFER_US)
        assertEquals(2, PlayerModule.AUDIO_TRACK_PCM_MULTIPLICATION_FACTOR)

        val provider = PlayerModule.audioTrackBufferSizeProvider()
        val sampleRate = 48_000
        val frameSize = 4 // 16-bit stereo
        val minOneChannelBytes = sampleRate * frameSize / 2
        val bytes = provider.getBufferSizeInBytes(
            minOneChannelBytes,
            C.ENCODING_PCM_16BIT,
            androidx.media3.exoplayer.audio.DefaultAudioSink.OUTPUT_MODE_PCM,
            frameSize,
            sampleRate,
            sampleRate * frameSize * 8,
            1.0
        )
        val durationMs = (bytes * 1000L) / (sampleRate * frameSize)
        assertTrue("Expected AudioTrack buffer in 300..750 ms, got $durationMs ms", durationMs in 300L..750L)
    }

    @Test
    fun transientStartupUnderrunsAreIgnoredDuringGraceWindow() {
        assertFalse(PlayerRepositoryImpl.shouldReportUnderrun(nowMs = 10_000L, startedAtMs = 0L))
        assertFalse(PlayerRepositoryImpl.shouldReportUnderrun(nowMs = 11_499L, startedAtMs = 10_000L))
        assertTrue(PlayerRepositoryImpl.shouldReportUnderrun(nowMs = 11_500L, startedAtMs = 10_000L))
        assertTrue(PlayerRepositoryImpl.shouldReportUnderrun(nowMs = 25_000L, startedAtMs = 10_000L))
    }

    @Test
    fun journalRecordsAndMergesUnderrunDiagnostics() {
        var now = 1_000L
        val journal = PlaybackJournal(now = { now })
        journal.recordUnderrun("Вести FM", bufferSizeMs = 620L, elapsedSinceLastFeedMs = 85L)
        now += 5_000L
        journal.recordUnderrun("Вести FM", bufferSizeMs = 620L, elapsedSinceLastFeedMs = 110L)

        val underruns = journal.state.value.events.filter { it.kind == PlaybackJournal.Kind.UNDERRUN }
        assertEquals(1, underruns.size)
        assertEquals(2, underruns.first().count)
        assertTrue(underruns.first().detail.orEmpty().contains("620"))
        assertTrue(underruns.first().detail.orEmpty().contains("110"))
    }

    @Test
    fun blockEqualizerProcessorHandlesPcm16AndFloatCorrectly() {
        val gains = EqDesign.BANDS.map { if (it == 1000) 6f else 0f }
        val activeEq = EqSettings(enabled = true, gains = gains, noClipping = false)

        val proc16 = EqualizerProcessor(settings = { activeEq })
        proc16.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        proc16.flush()

        val frames = 960
        val in16 = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder())
        val inShorts = ShortArray(frames * 2)
        for (f in 0 until frames) {
            val s = (sin(2.0 * PI * 1000.0 * f / 48_000.0) * 8000.0).toInt().toShort()
            inShorts[f * 2] = s
            inShorts[f * 2 + 1] = s
        }
        in16.asShortBuffer().put(inShorts)
        in16.position(0).limit(frames * 4)

        proc16.queueInput(in16)
        val out16 = proc16.getOutput()
        assertEquals(0, in16.remaining())
        assertEquals(frames * 4, out16.remaining())
        val outShorts = ShortArray(frames * 2)
        out16.order(ByteOrder.nativeOrder()).asShortBuffer().get(outShorts)
        val inRms = sqrt(inShorts.drop(480).map { it.toDouble() * it }.average())
        val outRms = sqrt(outShorts.drop(480).map { it.toDouble() * it }.average())
        assertTrue("Expected boosted 1kHz RMS > input RMS ($outRms vs $inRms)", outRms > inRms * 1.4)

        // Flat / bypass preserves PCM Float bit-for-bit
        val flatProc = EqualizerProcessor(settings = { EqSettings(enabled = false) })
        flatProc.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        flatProc.flush()
        val inFloat = ByteBuffer.allocateDirect(128 * 8).order(ByteOrder.nativeOrder())
        val expected = FloatArray(256) { (it % 19 - 9) * 0.05f }
        inFloat.asFloatBuffer().put(expected)
        inFloat.position(0).limit(128 * 8)
        flatProc.queueInput(inFloat)
        val outFloat = flatProc.getOutput()
        assertEquals(128 * 8, outFloat.remaining())
        val actual = FloatArray(256)
        outFloat.order(ByteOrder.nativeOrder()).asFloatBuffer().get(actual)
        expected.forEachIndexed { idx, v -> assertTrue(abs(v - actual[idx]) < 1e-6f) }
    }
}
