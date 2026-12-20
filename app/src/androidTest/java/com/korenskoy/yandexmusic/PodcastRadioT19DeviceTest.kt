package com.korenskoy.yandexmusic

import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.player.EpisodeDataSource
import com.korenskoy.yandexmusic.data.player.podcastBuffer
import com.korenskoy.yandexmusic.data.player.podcastSources
import com.korenskoy.yandexmusic.data.podcast.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Uses only the current route to real public audio, with no network or data changes or audible playback. */
@RunWith(AndroidJUnit4::class)
@OptIn(UnstableApi::class)
class PodcastRadioT19DeviceTest {
    private val cdn = "cdn.radio-t.com"
    private val audio = "https://$cdn/rt_podcast1041.mp3"

    @Test fun livePlaybackTwoMinutesAndSeek() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("radioT19Live") == "true")
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val active = cm?.activeNetwork
        val androidVpn = active?.let { cm.getNetworkCapabilities(it) }
            ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        fun result(block: () -> List<java.net.InetAddress>): String = runCatching {
            block().joinToString(",") { it.hostAddress ?: "unavailable" }.ifEmpty { "empty" }
        }.getOrElse { it.javaClass.simpleName }
        val sys = result { okhttp3.Dns.SYSTEM.lookup(cdn) }
        val bound = active?.let { network -> result { network.getAllByName(cdn).toList() } } ?: "no-active-network"
        Log.i("PodcastRadioT19QA", "Android active VPN=$androidVpn defaultDNS=$sys activeNetworkDNS=$bound")
        lateinit var player: ExoPlayer
        val start = SystemClock.elapsedRealtime()
        var first = -1L
        var position = 0L
        var furthest = 0L
        var lastPositionAdvance = 0L
        var rebuffers = 0
        var wasPlaying = false
        var playing = false
        var decoder: String? = null
        var error: String? = null
        var seekStart = 0L
        var seekReopenedDecoder = false
        var seekLatency = -1L
        val playbackGoalMs = 120_000L
        val seekToMs = 180_000L
        try {
            inst.runOnMainSync {
                player = ExoPlayer.Builder(context).setLoadControl(podcastBuffer()).build()
                player.volume = 0f
                val item = MediaItem.Builder().setUri(audio).setMimeType("audio/mpeg").build()
                val factory = podcastSources {
                    EpisodeDataSource(radioVpn = { RadioTVpnRoute.onActiveVpn(context) })
                }
                player.setMediaSource(factory.createMediaSource(item))
                player.prepare(); player.play()
            }
            while (SystemClock.elapsedRealtime() - start < 175_000L) {
                Thread.sleep(250)
                inst.runOnMainSync {
                    position = player.currentPosition
                    playing = player.isPlaying
                    decoder = player.audioFormat?.sampleMimeType
                    error = player.playerError?.let {
                        it.errorCodeName + ":" + generateSequence<Throwable>(it) { cause -> cause.cause }
                            .joinToString("/") { cause -> cause.javaClass.simpleName }
                    }
                }
                val elapsed = SystemClock.elapsedRealtime() - start
                if (error != null) break
                if (first < 0 && playing && position > 0) first = elapsed
                if (wasPlaying && !playing && seekStart == 0L) rebuffers++
                wasPlaying = playing
                if (seekStart > 0) {
                    if (playing && position >= seekToMs + 1_000L) {
                        seekReopenedDecoder = true
                        seekLatency = elapsed - seekStart
                        break
                    }
                    if (elapsed - seekStart > 20_000L) break
                } else {
                    if (position > furthest) { furthest = position; lastPositionAdvance = elapsed }
                    if (playing && position >= playbackGoalMs) {
                        seekStart = elapsed
                        inst.runOnMainSync { player.seekTo(seekToMs) }
                    } else if (elapsed - lastPositionAdvance > 28_000L) break
                }
            }
            val metrics = "startupMs=$first beforeSeekMs=$furthest rebuffers=$rebuffers seekMs=$seekLatency mime=$decoder elapsedMs=" +
                (SystemClock.elapsedRealtime() - start) + " error=$error"
            Log.i("PodcastRadioT19QA", metrics)
            assertNull(metrics, error)
            assertTrue(metrics, first in 0..15_000 && furthest >= playbackGoalMs &&
                seekReopenedDecoder && seekLatency in 0..10_000 && rebuffers <= 1)
            assertEquals(metrics, "audio/mpeg", decoder)
        } finally { inst.runOnMainSync { player.release() } }
    }

    @Test fun observeSameVpnTlsWhenItsDnsHasNoAnswer() {
        val supplied = InstrumentationRegistry.getArguments().getString("radioT19DiagnosticIp")
        assumeTrue(supplied != null)
        require(Regex("[0-9.]+").matches(supplied!!))
        val ip = java.net.InetAddress.getByName(supplied)
        require(PodcastNetwork.publicAddress(ip))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cm = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        val vpn = checkNotNull(cm.activeNetwork)
        assumeTrue(cm.getNetworkCapabilities(vpn)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true)
        val system = runCatching { okhttp3.Dns.SYSTEM.lookup(cdn) }
        val bound = runCatching { vpn.getAllByName(cdn).toList() }
        Log.i("PodcastRadioT19QA", "Same-VPN control: DNS system=" +
            system.fold({ it.joinToString { a -> a.hostAddress.orEmpty() } }, { it.javaClass.simpleName }) +
            " bound=" + bound.fold({ it.joinToString { a -> a.hostAddress.orEmpty() } }, { it.javaClass.simpleName }))
        assumeTrue(system.isFailure && bound.isFailure)
        // Diagnostic only: a current public A record supplied externally by the tester. Never used by production.
        val client = okhttp3.OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).socketFactory(vpn.socketFactory)
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1)).followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .dns(object : okhttp3.Dns {
                override fun lookup(hostname: String): List<java.net.InetAddress> {
                    check(hostname == cdn && cm.activeNetwork == vpn)
                    return listOf(ip)
                }
            }).build()
        val r = okhttp3.Request.Builder().url(audio).header("Range", "bytes=0-8191")
            .header("Accept-Encoding", "identity").build()
        val result = runCatching {
            client.newCall(r).execute().use { resp ->
                val body = resp.body.source()
                val count = if (resp.code == 206 && body.request(8192L)) body.readByteArray(8192L).size else 0
                "code=${resp.code} bytes=$count type=${resp.header("Content-Type")} range=${resp.header("Content-Range")}"
            }
        }.getOrElse { it.javaClass.simpleName }
        Log.i("PodcastRadioT19QA", "Same-VPN normal TLS fixed-address control: $result")
    }

    @Test fun liveInAppDownloadMakesProgressAndCanBeCancelled() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("radioT19Live") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = File(context.cacheDir, "qa-radio-t-download-" + System.nanoTime())
        assertTrue(fixture.mkdir())
        val isolated = object : ContextWrapper(context) {
            override fun getNoBackupFilesDir(): File = fixture
        }
        val entry = PodcastHistoryEntry(PodcastEpisode("Радио-Т 1041", audio, "audio/mpeg", guid = "qa-radio-t-1041"),
            "https://radio-t.com/podcast.rss", "Радио-Т")
        val store = withContext(Dispatchers.Main) { PodcastDownloads(isolated).apply { toggle(entry) } }
        var highest = 0L
        val threshold = 1_048_576L
        val start = SystemClock.elapsedRealtime()
        try {
            withTimeoutOrNull(45_000L) {
                combine(store.entries, store.error) { entries, error ->
                    highest = maxOf(highest, entries.values.firstOrNull()?.bytes ?: 0L)
                    highest to error
                }.first { (bytes, error) -> bytes >= threshold || error != null }
            }
            val info = "downloadBytes=$highest elapsedMs=" + (SystemClock.elapsedRealtime() - start) +
                " error=" + store.error.value
            Log.i("PodcastRadioT19QA", info)
            assertTrue(info, highest >= threshold)
        } finally {
            // Cancel our isolated transfer only; don't cancel anything in the user's store.
            if (store.entries.value.values.any { !it.ready }) withContext(Dispatchers.Main) { store.toggle(entry) }
            withTimeoutOrNull(10_000L) {
                while (File(fixture, "rss-downloads/" + PodcastDownloads.keyFor(entry) + ".part").exists()) delay(100)
            }
            fixture.deleteRecursively()
        }
    }
}
