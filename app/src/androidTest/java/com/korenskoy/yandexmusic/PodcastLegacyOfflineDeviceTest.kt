package com.korenskoy.yandexmusic

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.podcast.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** An isolated v1.8 app-private copy; never touches user downloads or the user's app-private store. */
@RunWith(AndroidJUnit4::class)
class PodcastLegacyOfflineDeviceTest {
    @Test fun existingOfflineBytesAndGuidArePreservedWithoutAnImporter(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = File(context.cacheDir, "qa-legacy-podcasts-" + System.nanoTime())
        assertTrue(fixture.mkdir())
        try {
            val isolated = object : ContextWrapper(context) {
                override fun getNoBackupFilesDir(): File = fixture
            }
            val entry = PodcastHistoryEntry(PodcastEpisode("Old sample", "https://publisher.example/sample.wav",
                "audio/wav", guid = "published-opaque-id"), "https://publisher.example/rss", "QA")
            val previous = File(fixture, "rss-downloads/" + PodcastDownloads.keyFor(entry))
            assertTrue(previous.mkdirs())
            File(previous, "episode.json").writeText(Json.encodeToString(entry))
            val oldBytes = ByteArray(512) { (it % 59).toByte() }
            File(previous, "audio").writeBytes(oldBytes)
            // v1.7–v1.8 put this next to a copy brought in through the now-removed chooser.
            assertTrue(File(previous, "imported").createNewFile())
            val db = withContext(Dispatchers.Main) { PodcastDownloads(isolated) }
            val choice = withTimeout(3_000) { db.entries.first { it.values.any(PodcastDownload::ready) }.values.single() }
            assertEquals(entry, choice.entry)
            assertEquals(oldBytes.size.toLong(), choice.bytes)
            withContext(Dispatchers.Main) { db.toggle(entry) }
            assertArrayEquals(oldBytes, checkNotNull(db.fileFor(entry)).readBytes())
            assertTrue(File(previous, "imported").isFile)
        } finally { fixture.deleteRecursively() }
    }
}
