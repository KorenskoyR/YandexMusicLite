package com.korenskoy.yandexmusic

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.podcast.PodcastDirectory
import com.korenskoy.yandexmusic.data.podcast.PodcastDirectoryShow
import com.korenskoy.yandexmusic.data.podcast.PodcastEpisode
import com.korenskoy.yandexmusic.data.podcast.PodcastFavorites
import com.korenskoy.yandexmusic.data.podcast.PodcastHistoryEntry
import com.korenskoy.yandexmusic.data.podcast.PodcastStorefront
import com.korenskoy.yandexmusic.presentation.podcast.PodcastCatalogSearch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Opt-in checks use temporary app-private fixtures, not the owner's downloads or library. */
@RunWith(AndroidJUnit4::class)
class PodcastFavorites16DeviceTest {
    @Test fun anEpisodeSurvivesReopeningFavoriteStorage() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = File(context.cacheDir, "qa-rss-favorites-" + System.nanoTime())
        assertTrue(folder.mkdir())
        val isolated = object : ContextWrapper(context) {
            override fun getNoBackupFilesDir(): File = folder
        }
        try {
            val ep = PodcastEpisode("QA episode", "https://publisher.example/episode.mp3", "audio/mpeg", guid = "episode-1")
            val entry = PodcastHistoryEntry(ep, "https://publisher.example/feed", "QA")
            val first = PodcastFavorites(isolated, this)
            assertEquals(PodcastFavorites.Result.Added, first.toggle(entry))
            val reopened = PodcastFavorites(isolated, this)
            assertEquals(entry, withTimeout(5_000) { reopened.entries.first { it.isNotEmpty() } }.single())
            val moved = entry.copy(episode = ep.copy(audioUrl = "https://publisher.example/moved.mp3"))
            assertEquals(PodcastFavorites.Result.Removed, reopened.toggle(moved))
            assertTrue(reopened.entries.value.isEmpty())
        } finally {
            folder.deleteRecursively()
        }
        Unit
    }

    @Test fun liveSearchOnTheRealDeviceDeliversLatestQuery() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveCatalog16") == "true")
        withContext(Dispatchers.Main) {
            val calls = mutableListOf<String>()
            val final = CompletableDeferred<Result<List<PodcastDirectoryShow>>>()
            val search = PodcastCatalogSearch(this, load = { q, region ->
                calls += q
                PodcastDirectory.search(q, region)
            }, started = { _, _, _ -> }, finished = { final.complete(it) })
            search.submit("ра", PodcastStorefront.RUSSIA, live = true)
            delay(100)
            search.submit("радио", PodcastStorefront.RUSSIA, live = true)
            assertTrue(withTimeout(20_000) { final.await() }.getOrThrow().isNotEmpty())
            assertEquals(listOf("радио"), calls)
        }
    }
}
