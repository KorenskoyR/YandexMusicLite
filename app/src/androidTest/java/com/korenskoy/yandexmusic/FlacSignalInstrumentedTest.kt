package com.korenskoy.yandexmusic

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.repository.resolveDetectedAudioFormat
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class FlacSignalInstrumentedTest {
    @Test fun ownFlacToneDecodesIntoNonSilentPcmAndShowsFlac() {
        val ctx = InstrumentationRegistry.getInstrumentation()
        val f = File.createTempFile("decoded-quality", ".flac", ctx.targetContext.cacheDir)
        val ex = MediaExtractor()
        try {
            ctx.context.assets.open("quality-selftest.flac").use { src -> f.outputStream().use { src.copyTo(it) } }
            ex.setDataSource(f.path)
            val format = ex.getTrackFormat(0)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            assertEquals("FLAC", resolveDetectedAudioFormat("tone", mime, -1, -1)?.codec)
            ex.selectTrack(0)
            val codec = MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                var eof = false
                var finished = false
                var bytes = 0
                var nonzero = false
                val info = MediaCodec.BufferInfo()
                val end = android.os.SystemClock.elapsedRealtime() + 5000
                while (!finished && android.os.SystemClock.elapsedRealtime() < end) {
                    if (!eof) {
                        val i = codec.dequeueInputBuffer(10000)
                        if (i >= 0) {
                            val b = codec.getInputBuffer(i)!!
                            b.clear()
                            val n = ex.readSampleData(b, 0)
                            if (n < 0) {
                                codec.queueInputBuffer(i, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                eof = true
                            } else {
                                codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0)
                                ex.advance()
                            }
                        }
                    }
                    val i = codec.dequeueOutputBuffer(info, 10000)
                    if (i >= 0) {
                        if (info.size > 0) {
                            val out = codec.getOutputBuffer(i)!!
                            bytes += info.size
                            while (out.hasRemaining()) if (out.get().toInt() != 0) nonzero = true
                        }
                        finished = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        codec.releaseOutputBuffer(i, false)
                    }
                }
                assertTrue("Decoder must finish", finished)
                assertTrue("Must decode the generated stereo tone (44,100 frames)", bytes >= 44100 * 4 && nonzero)
            } finally { codec.release() }
        } finally { ex.release(); f.delete() }
    }
}
