package com.korenskoy.yandexmusic

import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.player.EpisodeDataSource
import com.korenskoy.yandexmusic.data.player.podcastSources
import com.korenskoy.yandexmusic.data.player.podcastBuffer
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.buffer
import okio.source
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicLong

/** Explicit opt-in; verified publisher's CC episode. No screen, audible output or audio focus. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class PodcastStreamDeviceTest {
    @Test fun ongoingHourLongWavPlaysBeforeEofOnPhysicalDecoder() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val pcmSize = 16_000 * 2 * 3600
        val buf = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray()).putInt(36 + pcmSize).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(pcmSize)
        val header = buf.array()
        val produced = AtomicLong()
        val fixture = okhttp3.OkHttpClient.Builder().addInterceptor { c ->
            val input = object : java.io.InputStream() {
                override fun read(): Int = throw UnsupportedOperationException()
                override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                    val pos = produced.get()
                    val n = minOf(8192L,len.toLong(),44L+pcmSize-pos).toInt()
                    if(n <= 0)return -1
                    Thread.sleep(25)
                    java.util.Arrays.fill(bytes,off,off+n,0.toByte())
                    if(pos < 44) header.copyInto(bytes,off,pos.toInt(),minOf(44,pos.toInt()+n))
                    produced.addAndGet(n.toLong());return n
                }
            }
            okhttp3.Response.Builder().request(c.request()).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                .body(input.source().buffer().asResponseBody(contentLength=-1)).build()
        }.build()
        lateinit var p: ExoPlayer
        val start = SystemClock.elapsedRealtime()
        var first = -1L
        var position = 0L
        var mime = ""
        try {
            inst.runOnMainSync {
                p = ExoPlayer.Builder(inst.targetContext).setLoadControl(podcastBuffer()).build()
                p.volume=0f
                val item=MediaItem.fromUri("https://publisher.example/slow.wav")
                p.setMediaSource(podcastSources { EpisodeDataSource(fixture,fixture) }.createMediaSource(item))
                p.prepare();p.play()
            }
            while(SystemClock.elapsedRealtime()-start < 15_000 && position < 4_000) {
                Thread.sleep(200)
                inst.runOnMainSync { position=p.currentPosition; mime=p.audioFormat?.sampleMimeType.orEmpty() }
                if(position > 0 && first < 0) first=SystemClock.elapsedRealtime()-start
            }
            val result="fixture startMs=$first positionMs=$position bytes=" + produced.get() + " decoder=$mime total=" + (pcmSize+44)
            Log.i("PodcastStreamQA",result)
            assertTrue(result,first in 0..10_000 && position>=4_000 && produced.get() in 1 until 8_000_000L)
            assertEquals(result,"audio/raw",mime)
        } finally { inst.runOnMainSync { p.release() } }
    }

    @Test fun openRadioTStreamAdvancesWithoutDownloading161MB() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("liveRSS") == "true")
        val inst = InstrumentationRegistry.getInstrumentation()
        val reader = AtomicLong()
        val listener = object : TransferListener {
            override fun onTransferInitializing(s: DataSource, d: DataSpec, net: Boolean) {}
            override fun onTransferStart(s: DataSource, d: DataSpec, net: Boolean) {}
            override fun onBytesTransferred(s: DataSource, d: DataSpec, net: Boolean, n: Int) { reader.addAndGet(n.toLong()) }
            override fun onTransferEnd(s: DataSource, d: DataSpec, net: Boolean) {}
        }
        lateinit var p: ExoPlayer
        val mave = InstrumentationRegistry.getArguments().getString("publisher") == "mave"
        val audioUrl = if (mave) "https://api.mave.digital/storage/podcasts/8d9d9340-f03a-4ad9-99cf-8b29b20bd0ce/episodes/5fdae8c4-45b5-44df-bb51-9f28547c2a83.mp3"
            else "https://cdn.radio-t.com/rt_podcast1042.mp3"
        val host = java.net.URI(audioUrl).host
        val dnsInfo = runCatching { okhttp3.Dns.SYSTEM.lookup(host).joinToString(",") { a -> a.hostAddress.orEmpty() } }
            .getOrElse { it.javaClass.simpleName + ":" + it.message.orEmpty().take(100) }
        Log.i("PodcastStreamQA","Publisher DNS: " + dnsInfo)
        // Optional QA control: one verified public origin address from the test operator.
        // Never enabled in the application, never changes the URL, SNI or certificate validation.
        val supplied = InstrumentationRegistry.getArguments().getString("publisherNumericAddress")
        val calls = if (supplied == null) com.korenskoy.yandexmusic.data.podcast.PodcastNetwork.audioClient else {
            require(Regex("[0-9.]+").matches(supplied))
            val candidates = com.korenskoy.yandexmusic.data.podcast.PodcastNetwork.publicCandidates(listOf(java.net.InetAddress.getByName(supplied)))
            com.korenskoy.yandexmusic.data.podcast.PodcastNetwork.audioClient.newBuilder().dns(object : okhttp3.Dns {
                override fun lookup(hostname: String): List<java.net.InetAddress> =
                    if(hostname == host)candidates else throw java.net.UnknownHostException("Not the public fixture")
            }).build()
        }
        val observedCalls = calls.newBuilder().eventListenerFactory { object : okhttp3.EventListener() {
            override fun responseHeadersEnd(call: okhttp3.Call, response: okhttp3.Response) {
                Log.i("PodcastRangeQA", "range=" + call.request().header("Range") + " code=" + response.code +
                    " contentRange=" + response.header("Content-Range") + " protocol=" + response.protocol)
            }
            override fun callFailed(call: okhttp3.Call, ioe: java.io.IOException) {
                Log.i("PodcastRangeQA", "failed range=" + call.request().header("Range") + " " + ioe.javaClass.simpleName)
            }
        } }.build()
        val repair = com.korenskoy.yandexmusic.data.podcast.PodcastNetwork.recoveryClient(observedCalls)
        val start = SystemClock.elapsedRealtime()
        var first = -1L
        var position = 0L
        var lastPosition = 0L
        var mime = ""
        var rate = 0
        var error: String? = null
        var playing = false
        var rebuffers = 0
        var previousPlaying = false
        try {
            inst.runOnMainSync {
                p = ExoPlayer.Builder(inst.targetContext).setLoadControl(podcastBuffer()).build()
                p.volume = 0f
                val item = MediaItem.Builder().setUri(audioUrl).setMimeType("audio/mp3").build()
                val factory = podcastSources { EpisodeDataSource(observedCalls, repair).also { it.addTransferListener(listener) } }
                p.setMediaSource(factory.createMediaSource(item)); p.prepare(); p.play()
            }
            while (SystemClock.elapsedRealtime() - start < 58_000) {
                Thread.sleep(250)
                inst.runOnMainSync {
                    position = p.currentPosition; playing = p.isPlaying
                    mime = p.audioFormat?.sampleMimeType.orEmpty(); rate = p.audioFormat?.sampleRate ?: 0
                    error = p.playerError?.let { it.errorCodeName + " " + generateSequence<Throwable>(it){ e -> e.cause }.map { e -> e.javaClass.simpleName + if (e is java.net.UnknownHostException) ":" + e.message.orEmpty().take(100) else "" }.joinToString("/") }
                }
                if (error != null) break
                if (playing && position > 0 && first < 0) first = SystemClock.elapsedRealtime()-start
                if (previousPlaying && !playing && first >= 0) rebuffers++
                previousPlaying = playing
                if (position >= 15_000 && position > lastPosition && playing) break
                lastPosition = position
            }
            val result = "startMs=$first positionMs=$position bytes=" + reader.get() + " decoder=$mime rate=$rate restalls=$rebuffers error=$error"
            Log.i("PodcastStreamQA", result)
            assertNull(result,error); assertTrue(result, first in 0..30_000L); assertTrue(result,position >= 15_000)
            assertEquals(result,"audio/mpeg",mime); assertTrue(result, rate > 0 && reader.get() in 1 until 10_000_000L)
        } finally { inst.runOnMainSync { p.release() } }
    }
}
