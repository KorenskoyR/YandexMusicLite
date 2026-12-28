package com.korenskoy.yandexmusic.data.history

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ListeningStoreTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val db = Room.inMemoryDatabaseBuilder(context, ListeningDatabase::class.java).build()
    private val store = ListeningStore(db.listening())
    private val track = TrackDetailsDto(id = JsonPrimitive("1234"), title = "Song", durationMs = 100L)
    private fun event(owner: String, at: Long) = ListenEvent.from(owner, track, "VIBE", at)
    private suspend fun rows(owner: String) = store.dao.observe(owner, 0, 1000).first()

    @After fun close() = db.close()

    @Test fun delayedWritesAfterClearAndPausedPlaysAreDiscarded() = runBlocking {
        val old = store.revision.value
        store.record(event("1", 1), old) { true }
        store.record(event("2", 2), old) { true }
        store.clear("1")
        store.record(event("1", 3), old) { true }
        store.pause("1", true)
        store.record(event("1", 4), store.revision.value) { true }
        assertTrue(rows("1").isEmpty())
        assertEquals(1, rows("2").size)
        store.pause("1", false)
        val current = store.revision.value
        store.record(event("1", 5), current) { false }
        store.record(event("1", 6), current) { true }
        store.record(event("1", 7), current) { true }
        assertEquals(listOf(7L, 6L), rows("1").map { it.heardAt })
        store.dao.remove("2", rows("1")[0].event)
        assertEquals(2, rows("1").size)
        store.record(event("1", 8 + HISTORY_KEEP_MS), current) { true }
        assertEquals(1, rows("1").size)
    }

    @Test fun deliberateRewindSurvivesOlderPositionAndOnlyProfileRemovalClearsIt() = runBlocking {
        val old = SpokenPoint("1", "10", "20", 5000, 6000, 1, false)
        val rewind = old.copy(updatedAt = 2, position = 1000)
        store.save(rewind) { true }
        store.save(old) { true }
        store.clear("1")
        assertEquals(rewind, store.dao.point("1", "10"))
        assertEquals(rewind, choosePoint(rewind, old))
        val finish = old.copy(updatedAt = 3, finished = true, position = 0)
        assertEquals(finish, choosePoint(rewind, finish))
        store.clear("1", profileRemoved = true)
        assertNull(store.dao.point("1", "10"))
    }

    @Test fun doNotTreatInvalidOrFutureTimestampsAsProgress() {
        val remote = StreamPoint(JsonPrimitive("10"), 5.2, 60.0, false, "2024-01-01T00:00:00.000Z")
        val time = 1704067200000L
        assertEquals(5200L, remote.point("1", null, time)?.position)
        assertNull(remote.copy(timestamp = null).point("1", null, time))
        assertNull(remote.copy(positionSec = -1.0).point("1", null, time))
        assertNull(remote.copy(positionSec = 61.1).point("1", null, time))
        assertNull(remote.point("1", null, time - 61000))
    }

    @Test fun explicitRewindToZeroWinsOverAnOlderNonZeroChapter() {
        val rewind = SpokenPoint("1", "10", "20", 0, 6000, 5, false)
        val other = rewind.copy(partId = "11", position = 3000, updatedAt = 3)
        val rows = listOf(rewind.copy(partId = "12", position = 6000), rewind, other)
        assertEquals(rewind, rows.resumePoint(setOf("10", "11", "12")))
        assertEquals(other, rows.resumePoint(setOf("11")))
        assertNull(rows.resumePoint(setOf("12")))
    }
}
