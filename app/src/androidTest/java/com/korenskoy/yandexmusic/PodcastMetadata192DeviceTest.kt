package com.korenskoy.yandexmusic

import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.player.*
import com.korenskoy.yandexmusic.data.podcast.PodcastAudioSize
import com.korenskoy.yandexmusic.data.podcast.RadioTVpnRoute
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicLong

@RunWith(AndroidJUnit4::class)
@OptIn(UnstableApi::class)
class PodcastMetadata192DeviceTest {
    @Test fun publishedRadioTSizeAndActualDecoderMustAgree(): Unit {
        assumeTrue(InstrumentationRegistry.getArguments().getString("radioT192Metadata") == "true")
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val audio = "https://cdn.radio-t.com/rt_podcast1041.mp3"
        val preview = checkNotNull(PodcastAudioSize.lookup(audio)) // no downloads or account.
        val length = AtomicLong(-1L)
        lateinit var player: ExoPlayer
        var positionMs = 0L
        var format: String? = null
        var error: Throwable? = null
        val start = SystemClock.elapsedRealtime()
        try {
            inst.runOnMainSync {
                player = ExoPlayer.Builder(context).setLoadControl(podcastBuffer()).build()
                player.volume = 0f
                val source = podcastSources {
                    EpisodeDataSource(radioVpn = { RadioTVpnRoute.onActiveVpn(context) }, onLength = length::set)
                }
                player.setMediaSource(source.createMediaSource(MediaItem.fromUri(audio)))
                player.prepare()
                player.play()
            }
            while (SystemClock.elapsedRealtime() - start < 18_000L) {
                Thread.sleep(100)
                inst.runOnMainSync {
                    positionMs = player.currentPosition
                    format = player.audioFormat?.let { podcastAudioQuality(it, estimatePodcastBitrate(length.get(), player.duration)) }
                    error = player.playerError
                }
                if (positionMs >= 2_000L && format?.contains("кбит/с") == true || error != null) break
            }
            val info = "previewBytes=$preview counterBytes=" + length.get() + " decoder=$format positionMs=$positionMs timeMs=" +
                (SystemClock.elapsedRealtime() - start)
            Log.i("PodcastMetadata192QA", info)
            assertNull(info, error)
            assertEquals(info, preview, length.get())
            assertTrue(info, positionMs >= 2_000L)
            assertTrue(info, format?.contains("MP3") == true && format?.contains("44,1 кГц") == true)
            assertTrue(info, format?.contains("128 кбит/с") == true)
        } finally { inst.runOnMainSync { player.release() } }
    }
}
