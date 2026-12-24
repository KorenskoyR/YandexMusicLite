package com.korenskoy.yandexmusic.data.cache

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.PlaybackQueue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PlaybackArchiveTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val json = Json { ignoreUnknownKeys = true }
    private val directory = File(context.filesDir, "playback_queue")
    private val manifest = File(context.filesDir, "playback_state.json")
    private val store = PlaybackStateStore(context, json)
    private fun fresh() = PlaybackStateStore(context, json)

    private fun queue(n: Int) = List(n) { i ->
        val id = (i % 53).toString()
        TrackDetailsDto(JsonPrimitive(id), "Title $i\n🎙", localUri = "content://media/$i")
    }

    private fun snapshot(list: List<TrackDetailsDto>, index: Int, shuffled: Boolean = false) =
        PlaybackSnapshot(
            userFolder = "owner",
            source = "DEVICE",
            queue = list,
            currentTrackId = list[index].idString,
            positionMs = 88_677,
            currentIndex = index,
            shuffled = shuffled,
            originalOrderIds = if (shuffled) list.asReversed().map { it.idString } else null
        )

    @After
    fun clean() = runBlocking { store.clear() }

    @Test
    fun windowBoundariesKeepOrderRepeatedIdsAndPositionAcrossColdLoads() = runBlocking {
        for (size in listOf(149, 150, 151, 260)) {
            val list = queue(size)
            for (index in listOf(0, 5, 51, size - 1)) {
                for (shuffled in listOf(false, true)) {
                    val before = snapshot(list, index, shuffled)
                    store.save(before)
                    val loaded = checkNotNull(fresh().load())
                    assertEquals(before, loaded)
                    assertEquals(index, loaded.resolveIndex())
                    assertEquals(list[index].title, loaded.queue[loaded.resolveIndex()].title)
                    val compact = json.decodeFromString(PlaybackSnapshot.serializer(), manifest.readText())
                    assertEquals(PlaybackQueue.snapshotWindow(list, index), compact.queue)
                }
            }
        }
    }

    @Test
    fun waveKeepsItsBoundedWindowAndLegacyWindowDoesNotGrowAFalseTail() = runBlocking {
        val list = queue(260)
        store.save(snapshot(list, 100).copy(source = "VIBE"))
        val wave = checkNotNull(fresh().load())
        assertEquals(list.subList(50, 250), wave.queue)
        assertEquals(50, wave.resolveIndex())
        val old = snapshot(list.take(155), 5).copy(currentIndex = -1)
        manifest.writeText(json.encodeToString(PlaybackSnapshot.serializer(), old))
        assertEquals(5, fresh().load()?.resolveIndex())
        assertEquals(155, fresh().load()?.queue?.size)
        assertEquals(5, old.copy(currentIndex = 800).resolveIndex())
    }

    @Test
    fun positionOnlyReusesOrderAndDamageFallsBackToTheCorrectOccurrence() = runBlocking {
        val before = snapshot(queue(260), 220)
        store.save(before)
        val file = checkNotNull(directory.listFiles()).single()
        val second = before.copy(positionMs = 100_000)
        store.save(second)
        assertEquals(file, checkNotNull(directory.listFiles()).single())
        File(context.filesDir, "playback_state.json.tmp").writeText("unfinished")
        assertEquals(second, fresh().load())
        file.writeText("interrupted")
        val recovered = checkNotNull(fresh().load())
        assertEquals(before.queue.subList(170, 260), recovered.queue)
        assertEquals(50, recovered.resolveIndex())
        assertEquals(100_000, recovered.positionMs)
    }

    @Test
    fun switchingAccountsDoesNotReuseOrRecoverTheOtherAccountsOrder() = runBlocking {
        val before = snapshot(queue(260), 5)
        store.save(before)
        val archive = checkNotNull(directory.listFiles()).single()
        val originalBytes = archive.readBytes()
        store.save(before.copy(userFolder = "other"))
        val next = checkNotNull(directory.listFiles()).single()
        assertNotEquals(archive.name, next.name)
        next.writeBytes(originalBytes)
        val recovered = checkNotNull(fresh().load())
        assertEquals("other", recovered.userFolder)
        assertEquals(155, recovered.queue.size)
        store.clear()
        assertTrue(directory.listFiles().isNullOrEmpty())
        assertEquals(null, fresh().load())
    }
}
