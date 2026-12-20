package com.korenskoy.yandexmusic

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.podcast.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit opt-in; no user account, audio focus, personal library or data changes. */
@RunWith(AndroidJUnit4::class)
class PodcastDirectoryDeviceTest {
    /** Two separate instrumentation processes; test-only directory, never the owner's history. */
    @Test fun progressAcrossProcessBoundary() {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("historyPhase")
        assumeTrue(phase == "write" || phase == "read")
        val run = args.getString("historyRun").orEmpty()
        require(run.matches(Regex("[0-9]{6,20}")))
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = java.io.File(base.cacheDir, "podcast_history_qa_" + run)
        if (phase == "write") check(folder.mkdir()) else check(folder.isDirectory)
        val isolated = object : android.content.ContextWrapper(base) {
            override fun getNoBackupFilesDir(): java.io.File = folder
        }
        val entry = PodcastHistoryEntry(PodcastEpisode("Fixture", "https://publisher.example/episode.mp3", "audio/mpeg", guid="test-42"),
            "https://publisher.example/feed", "QA publisher")
        val pid = java.io.File(folder,"pid")
        PodcastHistory(isolated).use { store ->
            if (phase == "write") {
                store.begin(entry); store.checkpoint(entry, 67_321L, 3_600_000L, false, true)
                pid.writeText(android.os.Process.myPid().toString())
            } else {
                assertNotEquals(pid.readText(),android.os.Process.myPid().toString())
                assertEquals(67_321L,store.entries.value.single().positionMs)
                assertEquals(67_321L,store.begin(entry).positionMs)
            }
        }
        if (phase == "read") folder.deleteRecursively()
    }
    /** Optional live check: samples catalogue artwork through the exact loader used by the UI. */
    @Test fun publicCoverIsDecodedOnAndroid() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveArt") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val urls = PodcastDirectory.discover().mapNotNull { it.artworkUrl }.distinct().take(3)
        assertTrue("Directory returned no eligible covers", urls.isNotEmpty())
        var decoded = false
        for (url in urls) {
            val bitmap = try { PodcastArtwork.load(context, url, 512) } catch (_: java.io.IOException) { null }
            if (bitmap != null) {
                assertTrue(bitmap.width in 32..512 && bitmap.height in 32..512)
                assertSame(bitmap, PodcastArtwork.cached(url, 512))
                android.util.Log.i("PodcastCatalogQA", "Real public cover: ${bitmap.width} x ${bitmap.height}, bitmap cache hit")
                decoded = true
                break
            }
        }
        assertTrue("No public cover decoded", decoded)
    }
    @Test fun publicSearchOpensPublisherEpisodes() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveCatalog") == "true")
        val results = PodcastDirectory.discover()
        assertTrue("No public shows returned", results.isNotEmpty())
        var readable = false
        for (show in results.take(3)) {
            val feed = runCatching { PodcastRepository.loadFeed(show.feedUrl) }.getOrNull()
            if (feed != null && feed.episodes.any { it.audioUrl.startsWith("https://") }) {
                android.util.Log.i("PodcastCatalogQA", "RU discovery: ${results.size} shows, public feed has ${feed.episodes.size} episodes")
                readable = true; break
            }
        }
        assertTrue("None of the first three publisher feeds exposed a public episode", readable)
    }
}
