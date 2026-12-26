package com.korenskoy.yandexmusic.data.repository

import android.app.Application
import com.korenskoy.yandexmusic.domain.model.UserAccount
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/**
 * «В плейлист» in the car: a track added without a connection waits on the device and goes out once there is
 * one; a playlist that has the track is known without asking; what the server refuses is not sent forever.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PlaylistQuickAddTest : LibraryFixture() {
    @Test fun unreadableQueueIsRetainedAndDoesNotBreakReload() = runBlocking {
        val playlists = repository()
        val invalid = listOf("{")
        val before = cache.loadPendingPlaylistAdds(folder)
        try {
            check(cache.savePendingPlaylistAdds(folder, invalid))
            playlists.loadCached()
            playlists.flushPendingAdds(afterRefresh = true)
            assertTrue(!playlists.queueAdd(rockOnly(), newTrack))
            assertEquals(invalid, cache.loadPendingPlaylistAdds(folder))
            assertTrue(changes.isEmpty())
        } finally {
            check(cache.savePendingPlaylistAdds(folder, before))
        }
    }

    @Test fun switchingWhileReadingPlaylistDoesNotTerminateNetworkObserver() = runBlocking {
        val playlists = repository()
        val first = auth.getActiveAccount()!!
        val other = UserAccount(uid = "777", login = "second", token = "second-token")
        val originalFolder = folder
        val before = cache.loadPendingPlaylistAdds(folder)
        try {
            playlists.refresh()
            check(playlists.queueAdd(rockOnly(), newTrack))
            onPlaylistRead = { auth.saveOrUpdateAccount(other) }
            playlists.flushPendingAdds()
            assertTrue(changes.isEmpty())
            assertTrue(cache.loadPendingPlaylistAdds(originalFolder).isNotEmpty())
            auth.saveOrUpdateAccount(first)
            onPlaylistRead = null
            playlists.flushPendingAdds()
            assertEquals(1, changes.size)
            assertTrue(cache.loadPendingPlaylistAdds(originalFolder).isEmpty())
        } finally {
            check(cache.savePendingPlaylistAdds(originalFolder, before))
        }
    }

    @Test fun revisionConflictSurvivesUntilNewRead() = runBlocking {
        val playlists = repository()
        playlists.refresh()
        playlists.queueAdd(rockOnly(), newTrack)
        conflict = true
        playlists.flushPendingAdds()
        assertTrue(cache.loadPendingPlaylistAdds(folder).isNotEmpty())
        conflict = false
        alreadyAdded = true
        repository().flushPendingAdds()
        assertTrue(cache.loadPendingPlaylistAdds(folder).isEmpty())
        assertEquals(1, changes.size)
    }

    @Test fun failedQueueWriteDoesNotPublishWaitingState() = runBlocking {
        val db = com.korenskoy.yandexmusic.data.cache.CacheDatabase.get(
            androidx.test.core.app.ApplicationProvider.getApplicationContext()
        ).openHelper.writableDatabase
        val playlists = repository()
        val before = cache.loadPendingPlaylistAdds(folder)
        db.execSQL("CREATE TRIGGER reject_add BEFORE INSERT ON list_items " +
            "WHEN NEW.list = 'pending_playlist_adds' BEGIN SELECT RAISE(ABORT, 'disk full'); END")
        try {
            assertTrue(!playlists.queueAdd(rockOnly(), newTrack))
            assertTrue(playlists.pendingAdds.value.isEmpty())
            assertEquals(before, cache.loadPendingPlaylistAdds(folder))
        } finally {
            db.execSQL("DROP TRIGGER reject_add")
        }
    }

    @Test fun explicitMissingPlaylistEndsRetries() = runBlocking {
        val playlists = repository()
        playlists.refresh()
        playlists.queueAdd(rockOnly(), newTrack)
        missing = true
        playlists.flushPendingAdds()
        assertTrue(cache.loadPendingPlaylistAdds(folder).isEmpty())
        assertTrue(changes.isEmpty())
    }

    @Test
    fun aTrackAddedWithoutAConnectionGoesOutWhenThereIsOne() = runBlocking {
        val playlists = repository()
        playlists.refresh()
        val rock = playlists.playlists.value.single()
        offline = true

        try {
            playlists.addTrack(rock, newTrack)
            error("offline, so the add must fail")
        } catch (e: IOException) {
            playlists.queueAdd(rock, newTrack)
        }
        assertEquals(listOf("222"), playlists.pendingAdds.value.map { it.trackId })
        assertEquals("a queued track counts as there", setOf("1003"), playlists.playlistsWith("222"))

        // Still offline: nothing is lost
        playlists.flushPendingAdds()
        assertEquals(1, playlists.pendingAdds.value.size)

        offline = false
        // The queue lives on the device, a new start of the app finds it
        val restarted = repository()
        restarted.loadCached()
        restarted.flushPendingAdds()

        assertTrue("the track went to the server: $changes", changes.single().contains("222"))
        assertTrue(restarted.pendingAdds.value.isEmpty())
    }

    @Test
    fun aTrackTheServerRefusesIsNotSentAgain() = runBlocking {
        val playlists = repository()
        playlists.refresh()
        playlists.queueAdd(playlists.playlists.value.single(), newTrack)
        refuse = true

        playlists.flushPendingAdds()
        playlists.flushPendingAdds()

        assertEquals("sent once, then dropped", 1, changes.size)
        assertTrue(playlists.pendingAdds.value.isEmpty())
    }

    @Test
    fun withoutTheListOfPlaylistsTheQueueWaits() = runBlocking {
        // An account of its own: nothing of it is cached by the other tests
        val other = FakeAuth(UserAccount(uid = "555", login = "no_list", token = "token"))
        val playlists = UserPlaylistsRepository(api, other, LibraryRepository(api, other, cache), cache)
        playlists.queueAdd(rockOnly(), newTrack)

        // No list yet (not loaded, nothing cached): a queued track must not be taken for one of a deleted playlist
        playlists.flushPendingAdds()

        assertTrue(changes.isEmpty())
        assertEquals(1, playlists.pendingAdds.value.size)
    }

    @Test
    fun aPlaylistThatHasTheTrackIsKnownWithoutAsking() = runBlocking {
        val playlists = repository()
        playlists.refresh()
        playlists.tracks(playlists.playlists.value.single())

        assertEquals(setOf("1003"), playlists.playlistsWith("111"))
        assertTrue(playlists.playlistsWith("999").isEmpty())
    }

    @Test
    fun theSameTrackForTheSamePlaylistIsQueuedOnce() {
        val add = PendingPlaylistAdd("1003", newTrack)
        val queue = PendingPlaylistAdds.add(PendingPlaylistAdds.add(emptyList(), add), add.copy())
        assertEquals(1, queue.size)
        assertEquals(2, PendingPlaylistAdds.add(queue, PendingPlaylistAdd("1004", newTrack)).size)
    }

    @Test
    fun aQueuedTrackKeepsItsTitleAndAlbum() {
        val saved = PendingPlaylistAdds.save(PendingPlaylistAdd("1003", newTrack))
        val back = PendingPlaylistAdds.parse(saved)!!
        assertEquals("1003", back.kind)
        assertEquals("Новая", back.track.title)
        assertEquals("5", back.track.albumId)
        assertNull(PendingPlaylistAdds.parse("garbage"))
        assertNull(PendingPlaylistAdds.parse("1003\n{not json"))
        assertNull(PendingPlaylistAdds.parse("\n{}"))
    }
}
