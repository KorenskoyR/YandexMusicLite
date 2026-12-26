package com.korenskoy.yandexmusic.data.repository

import android.app.Application
import com.korenskoy.yandexmusic.data.network.AuthInterceptor
import com.korenskoy.yandexmusic.domain.repository.AccountSession
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.TimeUnit
import com.korenskoy.yandexmusic.data.cache.CacheDatabase
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import com.korenskoy.yandexmusic.data.download.AutoDownloadBaseline
import com.korenskoy.yandexmusic.data.download.OfflineCollections
import com.korenskoy.yandexmusic.data.download.OfflineCollection
import com.korenskoy.yandexmusic.data.download.OfflineDownloads
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.domain.model.UserAccount
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LibraryMutationTest : LibraryFixture() {
    @org.junit.Before
    @org.junit.After
    fun isolateOwners() = runBlocking {
        for (profile in listOf("driver", other.folderName)) {
            check(cache.clearUserCache(profile))
        }
    }

    @Test fun failedQueueTransactionDoesNotAcknowledgeAnUnwrittenLike() = runBlocking {
        val db = CacheDatabase.get(ApplicationProvider.getApplicationContext()).openHelper.writableDatabase
        cache.savePendingReactions(folder, listOf("LIKE:333"))
        db.execSQL("CREATE TRIGGER reject_writes BEFORE INSERT ON list_items " +
            "WHEN NEW.list = 'pending_reactions' BEGIN SELECT RAISE(ABORT, 'disk full'); END")
        try {
            offline = true
            val repo = LibraryRepository(api, auth, cache)
            assertEquals(false, withTimeout(15000) { change(repo, true).await() })
            assertTrue(repo.likedIds.value.isEmpty())
            assertEquals(listOf("LIKE:333"), cache.loadPendingReactions(folder))
        } finally {
            db.execSQL("DROP TRIGGER reject_writes")
        }
    }

    @Test fun lostReplyIsReconciledBeforeResend() = runBlocking {
        loseReply = true
        val repo = LibraryRepository(api, auth, cache)
        assertTrue(withTimeout(15000) { change(repo, true).await() })
        assertTrue("222" in liked)
        loseReply = false
        LibraryRepository(api, auth, cache).flushPendingReactions()
        assertEquals(listOf("track-ids=222"), bodies.toList())
        assertTrue(cache.loadPendingReactions(folder).isEmpty())
    }

    @Test fun directUnlikeDuringFlushFinishesLast() = runBlocking {
        val repo = LibraryRepository(api, auth, cache)
        cache.savePendingReactions(folder, listOf("LIKE:222"))
        delayFirst = true
        val flush = async(kotlinx.coroutines.Dispatchers.IO) { repo.flushPendingReactions() }
        check(entered.await(20, TimeUnit.SECONDS))
        val last = change(repo, false)
        release.countDown()
        withTimeout(20000) { flush.await(); check(last.await()) }
        assertEquals(listOf("add-multiple", "remove"), seen.map { it.substringAfterLast("/") })
        assertTrue(liked.isEmpty())
        assertTrue(cache.loadPendingReactions(folder).isEmpty())
    }

    @Test fun secondTrackSurvivesReplacementOfFirst() = runBlocking {
        val repo = LibraryRepository(api, auth, cache)
        cache.savePendingReactions(folder, listOf("UNLIKE:222", "LIKE:333"))
        assertTrue(withTimeout(15000) { change(repo, true).await() })
        repo.flushPendingReactions()
        assertEquals(setOf("222", "333"), liked)
        assertEquals(listOf("track-ids=222", "track-ids=333"), bodies.toList())
    }

    @Test fun clearMusicKeepsBothOutboxes() = runBlocking {
        cache.savePendingReactions(folder, listOf("LIKE:222"))
        val saved = PendingPlaylistAdds.save(PendingPlaylistAdd("1003", newTrack))
        cache.savePendingPlaylistAdds(folder, listOf(saved))
        cache.savePendingPlaylistAdds("other", listOf(saved))
        cache.savePendingReactions("other", listOf("LIKE:3"))
        cache.saveRecentTrackIds(folder, listOf("222"))
        assertEquals(listOf("LIKE:222"), cache.loadPendingReactions(folder))
        assertEquals(listOf(saved), cache.loadPendingPlaylistAdds(folder))
        check(cache.clearUserCache(folder, true))
        val fresh = PlaylistCacheManager(ApplicationProvider.getApplicationContext(), json)
        assertEquals(emptyList<String>(), fresh.loadRecentTrackIds(folder))
        assertEquals(listOf("LIKE:3"), fresh.loadPendingReactions("other"))
        assertEquals(listOf(saved), fresh.loadPendingPlaylistAdds("other"))
        assertEquals(listOf("LIKE:222"), fresh.loadPendingReactions(folder))
        assertEquals(listOf(saved), fresh.loadPendingPlaylistAdds(folder))
        check(fresh.clearUserCache(folder))
        assertTrue(fresh.loadPendingReactions(folder).isEmpty())
        assertTrue(fresh.loadPendingPlaylistAdds(folder).isEmpty())
    }
    private fun change(repo: LibraryRepository, like: Boolean): CompletableDeferred<Boolean> {
        val done = CompletableDeferred<Boolean>()
        repo.setLiked(newTrack, like) { done.complete(it) }
        return done
    }

    @Test fun latestIntentWinsOnRestart() = runBlocking {
        val repo = LibraryRepository(api, auth, cache)
        offline = true
        check(withTimeout(15000) { change(repo, true).await() })
        assertEquals(listOf("LIKE:222"), cache.loadPendingReactions(folder))
        offline = false
        check(withTimeout(15000) { change(repo, false).await() })
        LibraryRepository(api, auth, cache).flushPendingReactions()
        assertEquals(listOf("remove"), seen.map { it.substringAfterLast("/") })
    }

    @Test fun offlineControlOnce() = runBlocking {
        val repo = LibraryRepository(api, auth, cache)
        offline = true
        check(withTimeout(15000) { change(repo, true).await() })
        offline = false
        repeat(2) { LibraryRepository(api, auth, cache).flushPendingReactions() }
        assertEquals(listOf("add-multiple"), seen.map { it.substringAfterLast("/") })
        assertTrue(cache.loadPendingReactions(folder).isEmpty())
    }

    @Test fun pendingMutationCannotFollowAccountSwitch() = runBlocking { switchDuringRequest(false) }

    @Test fun originalLoginDoesNotReviveAfterRoundTrip() = runBlocking { switchDuringRequest(true) }

    private suspend fun switchDuringRequest(roundTrip: Boolean) {
        val repo = LibraryRepository(api, auth, cache)
        val a = auth.getActiveAccount()!!
        delayFirst = true
        val first = change(repo, true)
        check(entered.await(20, TimeUnit.SECONDS))
        val second = change(repo, false)
        try {
            withTimeout(15000) {
                while (cache.loadPendingReactions(folder) != listOf("UNLIKE:222")) kotlinx.coroutines.delay(10)
            }
            auth.saveOrUpdateAccount(other)
            repo.resetForAccountChange()
            if (roundTrip) {
                auth.saveOrUpdateAccount(a)
                repo.resetForAccountChange()
            }
        } finally {
            release.countDown()
        }
        withTimeout(20000) {
            assertEquals(listOf(false, false), listOf(first.await(), second.await()))
        }
        assertEquals(listOf("/users/$UID/likes/tracks/add-multiple"), seen.toList())
        assertEquals(listOf("track-ids=222"), bodies.toList())
        assertEquals(listOf("UNLIKE:222"), cache.loadPendingReactions(a.folderName))
        assertTrue(cache.loadPendingReactions(other.folderName).isEmpty())
        assertTrue(repo.likedIds.value.isEmpty())
    }

    @Test fun interceptorRejectsReusedCredentialsFromAnEarlierLogin() {
        val real = AuthRepositoryImpl(ApplicationProvider.getApplicationContext())
        val a = auth.getActiveAccount()!!
        real.saveOrUpdateAccount(a)
        val tag = checkNotNull(AccountSession.capture(real))
        real.saveOrUpdateAccount(other)
        check(real.switchAccount(a.uid))
        assertTrue(!tag.current())
        val client = OkHttpClient.Builder().addInterceptor(AuthInterceptor(real))
            .addInterceptor { error("must stop before transport") }.build()
        val request = okhttp3.Request.Builder().url("https://api.music.yandex.net/users/$UID/likes/tracks")
            .tag(AccountSession::class.java, tag).build()
        org.junit.Assert.assertThrows(java.io.IOException::class.java) { client.newCall(request).execute() }
        val again = checkNotNull(AccountSession.capture(real))
        real.clearAllAccounts()
        real.saveOrUpdateAccount(a)
        assertTrue(!again.current())
    }

    @Test fun dislikeSupersedesSavedLike() = runBlocking {
        val repo = LibraryRepository(api, auth, cache)
        offline = true
        check(withTimeout(15000) { change(repo, true).await() })
        val done = CompletableDeferred<Boolean>()
        repo.dislike(newTrack) { done.complete(it) }
        check(withTimeout(15000) { done.await() })
        assertEquals(listOf("DISLIKE:222"), cache.loadPendingReactions(folder))
        offline = false
        repeat(2) { LibraryRepository(api, auth, cache).flushPendingReactions() }
        assertEquals(listOf("/users/$UID/dislikes/tracks/add-multiple"), seen.toList())
    }

    @Test fun partialListDoesNotDropUnsentTrack() = runBlocking {
        val repo = repository()
        check(repo.queueAdd(rockOnly(), newTrack))
        cache.saveUserPlaylists(folder, listOf(rockOnly().copy(kind = kotlinx.serialization.json.JsonPrimitive(1004))))
        val fresh = repository()
        fresh.loadCached()
        assertEquals(1, fresh.pendingAdds.value.size)
        assertEquals("1004", fresh.playlists.value.single().kindString)
        offline = true
        fresh.flushPendingAdds()
        assertEquals(1, cache.loadPendingPlaylistAdds(folder).size)
        offline = false
        repeat(2) { repository().flushPendingAdds() }
        assertEquals(1, changes.size)
        assertTrue(cache.loadPendingPlaylistAdds(folder).isEmpty())
    }

    private val other = UserAccount(uid = "123456789", login = "other", token = "fixture")

    private suspend fun shared(
        otherKeeps: Boolean,
        likeOnly: Boolean = false,
        interrupted: Boolean = false,
        primary: String? = null
    ) {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val lib = LibraryRepository(api, auth, cache)
        val store = OfflineCollections(ctx, auth)
        val a = auth.getActiveAccount()!!
        auth.allAccounts.value = listOf(a, other)
        auth.saveOrUpdateAccount(other)
        store.reload()
        if (otherKeeps || interrupted) store.save(OfflineCollection("album:55", "saved", null, listOf(newTrack)))
        if (interrupted) {
            val file = java.io.File(ctx.filesDir, "offline_collections_${other.folderName}.json")
            check(file.renameTo(java.io.File(file.path + ".tmp")))
            if (primary != null) file.writeText(primary)
        }
        if (likeOnly) cache.saveLikedTracks(folder, listOf(newTrack))
        auth.saveOrUpdateAccount(a)
        store.reload()
        assertTrue("222" !in store.keptTrackIds())
        if (!interrupted) assertEquals(otherKeeps, "222" in store.allKeptTrackIdsExcept(folder))
        val settings = java.lang.reflect.Proxy.newProxyInstance(
            SettingsRepository::class.java.classLoader, arrayOf(SettingsRepository::class.java)
        ) { _, method, _ ->
            check(method.name == "getAutoDownloadLikedTracks")
            MutableStateFlow(false)
        } as SettingsRepository
        val file = java.io.File(ctx.filesDir, "tracks/222.mp3")
        file.parentFile!!.mkdirs()
        file.writeBytes(ByteArray(1_200_000) { 42 })
        val downloads = TrackDownloadManager(ctx, OkHttpClient())
        val repo = OfflineDownloads(ctx, store, downloads, lib, settings, AutoDownloadBaseline(ctx), auth, cache)
        assertTrue(file.exists())
        val outcome = repo.removeTrackFromDevice("222")
        assertEquals("file existence after $outcome", otherKeeps || likeOnly, file.exists())
        if (otherKeeps || likeOnly) {
            repo.afterUnlike("222", checkNotNull(lib.session()))
            assertTrue(file.exists())
            if (primary == "{") return // Unreadable ownership must fail closed.
            auth.saveOrUpdateAccount(other)
            val fresh = OfflineCollections(ctx, auth)
            fresh.reload()
            assertTrue("222" in fresh.keptTrackIds() || "222" in cache.retainedLikes(folder))
        }
    }

    @Test fun keepSecondAccountFile() = runBlocking { shared(true) }
    @Test fun interruptedCollectionWriteStillProtectsTheOtherProfile() = runBlocking {
        shared(true, interrupted = true)
    }

    @Test fun staleTempDoesNotHoldTrackRemovedInMainFile() = runBlocking {
        shared(false, interrupted = true, primary = "[]")
    }

    @Test fun damagedOwnershipDoesNotPermitDeletion() = runBlocking {
        shared(true, interrupted = true, primary = "{")
    }

    @Test fun keepOtherProfileLike() = runBlocking { shared(false, likeOnly = true) }
    @Test fun removeUnclaimedControl() = runBlocking { shared(false) }
}
