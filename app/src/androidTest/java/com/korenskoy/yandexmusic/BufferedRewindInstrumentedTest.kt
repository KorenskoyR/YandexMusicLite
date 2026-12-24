package com.korenskoy.yandexmusic

import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.player.FiniteMp3Extractors
import com.korenskoy.yandexmusic.data.player.PlaybackBuffering
import com.korenskoy.yandexmusic.data.player.RewindMediaSource
import com.korenskoy.yandexmusic.data.player.StreamResponseHeaders
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class BufferedRewindInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun rewindBeforeRefill() = rewind(knownLength = true)
    @Test fun rewindBeforeRefillWithoutLengthOrDurationTags() = rewind(knownLength = false)

    private fun rewind(knownLength: Boolean) {
        // 240 s of 320 kbps MP3 silence, longer than the forward buffer. No real network.
        val bytes = ByteArray(960 * 10_000)
        val frame = byteArrayOf(0xff.toByte(), 0xfb.toByte(), 0xe4.toByte(), 0)
        for (start in bytes.indices step 960) frame.copyInto(bytes, start)
        val opens = AtomicInteger()
        val factory = DataSource.Factory {
            val source = ByteArrayDataSource(bytes)
            object : DataSource by source {
                override fun open(dataSpec: DataSpec): Long {
                    opens.incrementAndGet()
                    val remaining = source.open(dataSpec)
                    return if (knownLength) remaining else C.LENGTH_UNSET.toLong()
                }

                override fun getResponseHeaders(): Map<String, List<String>> =
                    StreamResponseHeaders(200, emptyMap(), catalogueDurationUs = if (knownLength) null else 240_000_000L)
            }
        }
        lateinit var player: ExoPlayer
        instrumentation.runOnMainSync {
            val media = DefaultMediaSourceFactory(factory, FiniteMp3Extractors())
            player = ExoPlayer.Builder(instrumentation.targetContext)
                .setMediaSourceFactory(RewindMediaSource.Factory(media))
                .setLoadControl(PlaybackBuffering.loadControl())
                .build()
        }
        try {
            instrumentation.runOnMainSync {
                player.setMediaItem(MediaItem.Builder().setCustomCacheKey("test").setUri("https://test.invalid/music.mp3").build())
                player.prepare()
                player.play()
            }
            await { player.isPlaying && player.currentPosition >= 4_000 && player.bufferedPosition >= 60_000 }
            repeat(2) {
                instrumentation.runOnMainSync { player.seekTo(0) }
                await { player.isPlaying && player.currentPosition in 900L..3_000L }
                assertEquals(1, opens.get())
            }
        } finally {
            instrumentation.runOnMainSync { player.release() }
        }
    }

    private fun await(condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 20_000
        do {
            var ready = false
            instrumentation.runOnMainSync { ready = condition() }
            if (ready) return
            Thread.sleep(80)
        } while (SystemClock.elapsedRealtime() < end)
        error("Timed out waiting for playback")
    }
}
