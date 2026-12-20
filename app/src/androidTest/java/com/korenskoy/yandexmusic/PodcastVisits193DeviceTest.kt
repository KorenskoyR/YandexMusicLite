package com.korenskoy.yandexmusic

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.podcast.PodcastPersonalShow
import com.korenskoy.yandexmusic.data.podcast.PodcastVisits
import com.korenskoy.yandexmusic.data.podcast.RadioTOfficial
import com.korenskoy.yandexmusic.data.podcast.choosePodcastPersonalShow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Exercises persistence using two isolated app-private stores. No user history or network. */
@RunWith(AndroidJUnit4::class)
class PodcastVisits193DeviceTest {
    @Test fun aggregatePersistsAndStaysInsideItsOwnDeviceProfile(): Unit = runBlocking {
        val installed = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(installed.cacheDir, "qa-rss-visits-" + System.nanoTime())
        assertTrue(root.mkdir())
        try {
            fun profile(name: String): ContextWrapper {
                val dir = File(root, name)
                assertTrue(dir.isDirectory || dir.mkdir())
                return object : ContextWrapper(installed) {
                    override fun getNoBackupFilesDir(): File = dir
                }
            }

            val a = profile("one")
            val b = profile("two")
            val first = PodcastVisits(a)
            val another = PodcastVisits(b)
            val radio = PodcastPersonalShow("Радио-Т", "https://feeds.feedburner.com/Radio-t", RadioTOfficial.SERIES_ART)
            val other = PodcastPersonalShow("Другой подкаст", "https://publisher.example/rss")
            val now = 1_800_000_000_000L
            first.opened(radio, true, now).join()
            first.opened(radio.copy(feedUrl = RadioTOfficial.RSS), true, now + 60_000).join()
            another.opened(other, true, now + 60_000).join()
            val relaunch = PodcastVisits(a)
            val entries = withTimeout(3_000) { relaunch.entries.first { it.isNotEmpty() } }
            assertEquals(1, entries.size)
            val choice = checkNotNull(choosePodcastPersonalShow(entries, emptyList(), now + 60_000))
            assertEquals("Радио-Т", choice.title)
            assertEquals(RadioTOfficial.SERIES_ART, choice.artworkUrl)
            assertTrue(choice.frequent)
            val second = checkNotNull(choosePodcastPersonalShow(another.entries.value, emptyList(), now + 60_000))
            assertEquals(other.title, second.title)
            assertFalse(second.frequent)
            assertTrue(File(a.noBackupFilesDir, "rss-visits-v1.json").isFile)
            assertTrue(File(b.noBackupFilesDir, "rss-visits-v1.json").isFile)
        } finally { root.deleteRecursively() }
    }
}
