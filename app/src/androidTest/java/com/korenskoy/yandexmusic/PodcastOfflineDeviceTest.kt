package com.korenskoy.yandexmusic

import android.content.ContextWrapper
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.player.localPodcastSources
import com.korenskoy.yandexmusic.data.podcast.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@OptIn(UnstableApi::class)
class PodcastOfflineDeviceTest {
    @Test fun publicMp3PersistsDecodesLocallyAndRemoves() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveDownload") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = java.io.File(context.cacheDir, "rss-downloads-qa-${android.os.Process.myPid()}")
        check(folder.mkdir())
        val isolated = object : ContextWrapper(context) {
            override fun getNoBackupFilesDir() = folder
        }
        val entry = PodcastHistoryEntry(PodcastEpisode("MDN sample", "https://developer.mozilla.org/shared-assets/audio/t-rex-roar.mp3",
            "audio/mpeg", guid = "repro"), "https://publisher.example/feed", "QA")
        var exo: ExoPlayer? = null
        try {
            val store = withContext(Dispatchers.Main) { PodcastDownloads(isolated).apply { toggle(entry) } }
            val downloaded = withTimeout(60_000) { store.entries.first { it.values.any(PodcastDownload::ready) }.values.single() }
            val file = checkNotNull(store.fileFor(entry))
            assertEquals(file.length(), downloaded.bytes)
            assertTrue(file.length() > 5_000L)
            val fresh = withContext(Dispatchers.Main) { PodcastDownloads(isolated) }
            val reloaded = withTimeout(10_000) { fresh.entries.first { it.values.any(PodcastDownload::ready) }.values.single() }
            assertEquals(entry, reloaded.entry)
            withContext(Dispatchers.Main) {
                val player = ExoPlayer.Builder(context).build()
                exo = player
                val local = MediaItem.Builder().setUri(Uri.fromFile(checkNotNull(fresh.fileFor(entry)))).setMimeType("audio/mpeg").build()
                player.setMediaSource(localPodcastSources(context).createMediaSource(local))
                player.volume = 0f
                player.prepare()
                player.play()
                withTimeout(10_000) {
                    while (player.currentPosition < 300L && player.playerError == null && player.playbackState != Player.STATE_ENDED) delay(50)
                }
                check(player.playerError == null)
                assertTrue(player.currentPosition >= 300L)
                assertEquals("audio/mpeg", player.audioFormat?.sampleMimeType)
                player.release()
                exo = null
                fresh.remove(entry)
            }
            withTimeout(5_000) { fresh.entries.first { it.isEmpty() } }
            assertNull(fresh.fileFor(entry))
        } finally {
            withContext(Dispatchers.Main) { exo?.release() }
            folder.deleteRecursively()
        }
    }
    @Test fun liveInternationalCatalogueAndRadioTDiagnostic() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveNewCatalogue") == "true")
        val shows = PodcastDirectory.discover(PodcastStorefront.INTERNATIONAL)
        assertTrue("The chart returned no eligible public RSS", shows.isNotEmpty())
        var episodes = 0
        for (show in shows.take(4)) {
            val feed = runCatching { PodcastRepository.loadFeed(show.feedUrl) }.getOrNull()
            if (feed != null && feed.episodes.isNotEmpty()) {
                episodes = feed.episodes.size
                break
            }
        }
        assertTrue("No public RSS from the chart loaded", episodes > 0)
        val radioDiagnostic = withContext(Dispatchers.IO) {
            runCatching {
                EpisodeStream(PodcastNetwork.audioClient, PodcastNetwork.audioRecovery).use { stream ->
                    stream.open("https://cdn.radio-t.com/rt_podcast1042.mp3", 0, 262144L)
                    val chunk = ByteArray(8192)
                    var total = 0
                    while (total < 262144) {
                        val n = stream.read(chunk, 0, chunk.size)
                        if (n < 0) break
                        total += n
                    }
                    "bytes=" + total
                }
            }.fold({ it }, { it.javaClass.simpleName })
        }
        println("Chart rows=${shows.size}; podcast episodes=$episodes; Radio-T $radioDiagnostic")
    }
}
