package com.korenskoy.yandexmusic

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.player.FiniteMp3Extractors
import com.korenskoy.yandexmusic.data.player.PlaybackBuffering
import com.korenskoy.yandexmusic.data.player.RewindMediaSource
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Only timing and categories. Do not log request URIs, response headers, exception text or metadata. */
@OptIn(UnstableApi::class)
internal class RadioLoadTrace(private val slot: String) : AnalyticsListener {
    var errors = 0
        private set
    var resets = 0
        private set

    private fun record(event: AnalyticsListener.EventTime, details: String) {
        Log.i("YmlLab", "radioSlot=$slot clockMs=${event.realtimeMs} posMs=${event.currentPlaybackPositionMs} " +
            "bufferMs=${event.totalBufferedDurationMs} $details")
    }

    override fun onLoadStarted(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData
    ) = record(eventTime, "loadStarted=${mediaLoadData.dataType}")

    override fun onPlayerError(eventTime: AnalyticsListener.EventTime, error: PlaybackException) =
        record(eventTime, "playerError=${error.errorCode}")

    override fun onLoadError(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData,
        error: IOException,
        wasCanceled: Boolean
    ) {
        errors++
        val status = (error as? HttpDataSource.InvalidResponseCodeException)?.responseCode
        record(eventTime, "loadError=${error.javaClass.simpleName} cause=${error.cause?.javaClass?.simpleName} " +
            "http=$status bytes=${loadEventInfo.bytesLoaded} loadMs=${loadEventInfo.loadDurationMs} cancelled=$wasCanceled")
    }

    override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) =
        record(eventTime, "state=$state")

    override fun onPlayWhenReadyChanged(eventTime: AnalyticsListener.EventTime, playWhenReady: Boolean, reason: Int) =
        record(eventTime, "playWhenReady=$playWhenReady reason=$reason")

    override fun onMediaItemTransition(eventTime: AnalyticsListener.EventTime, mediaItem: MediaItem?, reason: Int) =
        record(eventTime, "itemChanged=$reason")

    override fun onIsPlayingChanged(eventTime: AnalyticsListener.EventTime, isPlaying: Boolean) =
        record(eventTime, "playing=$isPlaying")

    override fun onAudioUnderrun(
        eventTime: AnalyticsListener.EventTime,
        bufferSize: Int,
        bufferSizeMs: Long,
        elapsedSinceLastFeedMs: Long
    ) = record(eventTime, "msSinceLastFeedAtUnderrun=$elapsedSinceLastFeedMs")

    override fun onPositionDiscontinuity(
        eventTime: AnalyticsListener.EventTime,
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int
    ) {
        if (newPosition.positionMs < oldPosition.positionMs) resets++
        record(eventTime, "discontinuity=$reason oldMs=${oldPosition.positionMs} newMs=${newPosition.positionMs}")
    }
}

/** Two controls for a live radio gap. No network, catalogue, microphone or user session. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class RadioRecoveryInstrumentedTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private fun <T> main(action: () -> T): T = FutureTask<T> { action() }.also(inst::runOnMainSync).get()

    @Test fun delayedBytesKeepTheSameTimeline() = exercise(disconnect = false)
    @Test fun failedReadReopensLiveStreamWithoutAPlayerRestart() = exercise(disconnect = true)

    private fun exercise(disconnect: Boolean) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("ymlLab") == "disposable")
        val vm = inst.uiAutomation.executeShellCommand("getprop ro.boot.qemu")
        check(android.os.ParcelFileDescriptor.AutoCloseInputStream(vm).bufferedReader().use { it.readText().trim() } == "1")
        val tone = inst.context.assets.open("tonal-192.mp3").use { it.readBytes() }
        val release = CountDownLatch(1)
        val opens = AtomicInteger()
        val factory = DataSource.Factory { LiveTone(tone, release, opens, disconnect) }
        val trace = RadioLoadTrace(if (disconnect) "broken" else "slow")
        val player = main {
            val progressive = DefaultMediaSourceFactory(factory, FiniteMp3Extractors())
                .setLoadErrorHandlingPolicy(PlaybackBuffering.PatientLoadErrors())
            ExoPlayer.Builder(inst.targetContext)
                .setMediaSourceFactory(RewindMediaSource.Factory(progressive))
                .setLoadControl(PlaybackBuffering.loadControl())
                .build().apply {
                    addAnalyticsListener(trace)
                    setMediaItem(MediaItem.Builder().setUri("https://example.invalid/lab.mp3")
                        .setCustomCacheKey("radio_lab").build())
                    prepare()
                    play()
                }
        }
        try {
            await(player, "first output") { player.isPlaying && player.currentPosition >= 500 }
            await(player, "buffer runs dry") { player.playbackState == Player.STATE_BUFFERING }
            val stopped = main { player.currentPosition }
            check(stopped > 3_000 && opens.get() == 1)
            SystemClock.sleep(3_000)
            main {
                check(player.playWhenReady && !player.isPlaying)
                check(player.playbackState == Player.STATE_BUFFERING)
            }
            release.countDown()
            await(player, "output after gap") { player.isPlaying }
            val resumed = main { player.currentPosition }
            await(player, "position advancing") { player.currentPosition >= resumed + 500 }
            main {
                Log.i("YmlLab", "liveControl disconnect=$disconnect beforeMs=$stopped afterMs=$resumed " +
                    "opens=${opens.get()} errors=${trace.errors} resets=${trace.resets}")
                check(player.playWhenReady && player.isPlaying)
                if (disconnect) {
                    check(opens.get() == 2 && trace.errors == 1 && trace.resets == 1 && resumed < stopped)
                } else {
                    check(opens.get() == 1 && trace.errors == 0 && trace.resets == 0 && resumed >= stopped)
                }
            }
        } finally {
            release.countDown()
            main { player.release() }
        }
    }

    private fun await(player: Player, label: String, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val done = main {
                check(player.playerError == null)
                ready()
            }
            if (done) return
            SystemClock.sleep(40)
        }
        error("Timed out waiting for $label")
    }

    /** MP3 frames, no known length or duration. Pause delivery after 4.8 s of media.
     * The test decides when to unblock the read or fail it once. A reopened source is healthy. */
    private class LiveTone(
        private val data: ByteArray,
        private val release: CountDownLatch,
        private val opens: AtomicInteger,
        private val disconnect: Boolean
    ) : BaseDataSource(true) {
        private var uri: Uri? = null
        private var position = 0
        private var attempt = 0

        override fun open(dataSpec: DataSpec): Long {
            transferInitializing(dataSpec)
            check(dataSpec.position == 0L)
            attempt = opens.incrementAndGet()
            uri = dataSpec.uri
            position = 0
            transferStarted(dataSpec)
            return C.LENGTH_UNSET.toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (attempt == 1 && position == data.size * 50) {
                check(release.await(25, TimeUnit.SECONDS))
                if (disconnect) throw IOException("synthetic read failure")
            }
            val index = position % data.size
            val count = minOf(length, data.size - index)
            data.copyInto(buffer, offset, index, index + count)
            position += count
            bytesTransferred(count)
            return count
        }

        override fun getUri(): Uri? = uri
        override fun close() {
            if (uri != null) {
                uri = null
                transferEnded()
            }
        }
    }
}
