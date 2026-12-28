package com.korenskoy.yandexmusic.data.repository

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.dto.TrackAlbumDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.history.ListeningTracker
import com.korenskoy.yandexmusic.data.history.ListeningStore
import com.korenskoy.yandexmusic.data.history.ListeningSync
import com.korenskoy.yandexmusic.data.history.SpokenPoint
import com.korenskoy.yandexmusic.domain.repository.AccountSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class ListeningSyncTest : LibraryFixture() {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val owner = requireNotNull(auth.getActiveAccount()).copy(
        hasPlus = true, plusCheckedAt = System.currentTimeMillis()
    )
    private val state get() = ListeningStore.get(app)
    private var saves = 0
    private var refuseRead = false
    private var errorAndResult = false
    private var rejectFirstPart = false
    private val goneEpisodes = mutableSetOf<String>()
    private var readCode = 200
    private var duringRead: (() -> Unit)? = null
    private var duringSave: (() -> Unit)? = null
    private var refuseSave = false
    private var saveReply: Pair<Int, String>? = null
    private var incoming = """{"lastSyncTimestamp":"2026-01-01T00:00:00.000Z"}"""
    private val sync = ListeningSync(
        Retrofit.Builder().baseUrl("https://example.test/").client(
            OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                check(request.tag(AccountSession::class.java)?.uid == owner.uid)
                val response = when (request.url.encodedPath) {
                    "/tracks" -> """[
                        {"id":99,"albums":[{"id":91,"type":"audiobook"}]},
                        {"id":11,"albums":[{"id":21,"type":"audiobook"},{"id":22,"type":"audiobook"}]},
                        {"id":10,"albums":[{"id":23,"type":"audiobook"}]}
                    ]"""
                    "/non-music/bookshelf/liked" -> {
                        if (request.url.queryParameter("page") == "0")
                            """{"entities":[{"album":{"id":12,"type":"audiobook","title":"First"}}],"pager":{"total":2}}"""
                        else """{"entities":[{"album":{"id":13,"type":"podcast","title":"Second"}}],"pager":{"total":2}}"""
                    }
                    "/streams/progress/sync" -> {
                        duringRead?.invoke()
                        if (readCode != 200) return@addInterceptor respond(chain, readCode, "{}")
                        if (errorAndResult) return@addInterceptor respond(
                            chain, 200, """{"result":$incoming,"error":{"name":"refused"}}"""
                        )
                        if (refuseRead) "null" else incoming
                    }
                    "/streams/progress/save-current" -> {
                        check(request.url.queryParameter("positionSec") == "2.5")
                        saves++
                        if (rejectFirstPart && request.url.queryParameter("trackId") == "10") {
                            return@addInterceptor respond(chain, 404, "{}")
                        }
                        if (request.url.queryParameter("trackId") in goneEpisodes) return@addInterceptor respond(chain, 410, "{}")
                        duringSave?.invoke()
                        saveReply?.let { return@addInterceptor respond(chain, it.first, it.second) }
                        if (refuseSave) return@addInterceptor respond(chain, 503, "{}")
                        "\"ok\""
                    }
                    else -> error("Unexpected endpoint")
                }
                respond(chain, 200, """{"result":$response}""")
            }.build()
        ).addConverterFactory(json.asConverterFactory("application/json".toMediaType())).build(), auth, app
    )

    @Test fun rapidPlayJoinsAnAlbumRefreshWithoutReadingTwiceOrSkippingUploadChecks() = runBlocking {
        auth.saveOrUpdateAccount(owner)
        state.clear(owner.uid, true)
        val seen = java.util.concurrent.atomic.AtomicInteger()
        val entered = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        duringRead = {
            seen.incrementAndGet()
            entered.complete(Unit)
            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
        }
        incoming = """{"trackStreams":[{"trackId":10,"positionSec":2.5,"trackLengthSec":60,"finished":false,"timestamp":"2024-01-01T00:00:00Z"}]}"""
        val opening = async { sync.refreshAlbum(owner.uid, "20", listOf("10")) }
        kotlinx.coroutines.withTimeout(5_000) { entered.await() }
        val starting = async(start = CoroutineStart.UNDISPATCHED) { sync.beforePlayback(owner.uid) }
        release.countDown()
        starting.await()
        assertEquals(2500L, state.dao.point(owner.uid, "10")?.position)
        opening.await()
        assertEquals(1, seen.get())
        sync.reconcile()
        assertEquals(2, seen.get())
        assertEquals(0, saves)
    }

    @Test fun slowAlbumReadDoesNotBecomeFreshJustByFinishing() = runBlocking {
        auth.saveOrUpdateAccount(owner)
        state.clear(owner.uid, true)
        val reads = java.util.concurrent.atomic.AtomicInteger()
        duringRead = {
            if (reads.incrementAndGet() == 1) {
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(3))
            }
        }
        sync.refreshAlbum(owner.uid, "20", listOf("10"))
        sync.beforePlayback(owner.uid)
        assertEquals(2, reads.get())
    }

    @Test fun failedOrExpiredReadIsNotReusedForPlayback() = runBlocking {
        auth.saveOrUpdateAccount(owner)
        state.clear(owner.uid, true)
        val reads = java.util.concurrent.atomic.AtomicInteger()
        duringRead = { reads.incrementAndGet() }
        readCode = 503
        sync.beforePlayback(owner.uid)
        readCode = 200
        sync.beforePlayback(owner.uid)
        sync.beforePlayback(owner.uid)
        assertEquals(2, reads.get())
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(3))
        sync.beforePlayback(owner.uid)
        assertEquals(3, reads.get())
        sync.beforePlayback("other")
        assertEquals(3, reads.get())
    }

    @Test fun rejectedSessionDoesNotSendTheRestOfTheQueue() = runBlocking {
        auth.saveOrUpdateAccount(owner)
        state.clear(owner.uid, true)
        val point = SpokenPoint(owner.uid, "10", "20", 2500, 60000, 1704067200000L, false)
        state.save(point) { true }
        state.save(point.copy(partId = "11", updatedAt = point.updatedAt - 1)) { true }
        readCode = 401
        sync.reconcile()
        assertEquals(0, saves)
        readCode = 200
        saveReply = 403 to "{}"
        sync.reconcile()
        assertEquals(1, saves)
        assertTrue(state.dao.point(owner.uid, "10")!!.dirty)
        assertTrue(state.dao.point(owner.uid, "11")!!.dirty)
        state.clear(owner.uid, true)
    }

    @Test fun delayedAcknowledgementDoesNotClaimANewerRewind() = runBlocking {
        auth.saveOrUpdateAccount(owner)
        state.clear(owner.uid, true)
        val point = SpokenPoint(owner.uid, "10", "20", 2500, 60000, 1704067200000L, false)
        state.save(point) { true }
        val rewind = point.copy(position = 1000, updatedAt = point.updatedAt + 1)
        duringSave = { runBlocking { state.save(rewind) { true } } }
        sync.reconcile()
        assertEquals(1, saves)
        assertEquals(rewind, state.dao.point(owner.uid, "10"))
        state.clear(owner.uid, true)
    }

    @Test fun explicitRefusalKeepsTheOfflinePositionPending() = runBlocking {
        auth.saveOrUpdateAccount(owner)
        state.clear(owner.uid, true)
        val point = SpokenPoint(owner.uid, "10", "20", 2500, 60000, 1704067200000L, false)
        state.save(point) { true }
        for (body in listOf("""{"result":false}""", """{"result":null}""", """{"error":{"name":"refused"}}""")) {
            saveReply = 200 to body
            sync.reconcile()
            assertEquals(point, state.dao.point(owner.uid, "10"))
        }
        assertEquals(3, saves)
        state.clear(owner.uid, true)
    }

    @Test fun noContentAcknowledgementDoesNotRepeatTheWrite() = runBlocking {
        auth.saveOrUpdateAccount(owner)
        state.clear(owner.uid, true)
        val point = SpokenPoint(owner.uid, "10", "20", 2500, 60000, 1704067200000L, false)
        state.save(point) { true }
        saveReply = 204 to ""
        sync.reconcile()
        sync.reconcile()
        assertEquals(1, saves)
        assertEquals(point.copy(dirty = false), state.dao.point(owner.uid, "10"))
        state.clear(owner.uid, true)
    }

    @Test fun multiPageShelfAndBothDirectionsPreserveRewindsAndPendingWrites() = runBlocking {
        auth.saveOrUpdateAccount(owner)
        state.clear(owner.uid, true)
        val point = SpokenPoint(owner.uid, "10", "20", 2500, 60000, 1704067200000L, false)
        val shelf = sync.shelf(owner.uid)
        assertTrue(requireNotNull(shelf).complete)
        assertEquals(listOf("12", "13"), shelf.albums.map { it.idString })
        assertNull(sync.shelf("another"))
        state.save(point) { true }
        refuseRead = true
        sync.reconcile()
        assertEquals(0, saves)
        refuseRead = false
        refuseSave = true
        sync.reconcile()
        assertEquals(1, saves)
        assertTrue(state.dao.point(owner.uid, "10")!!.dirty)
        refuseSave = false
        sync.reconcile()
        sync.reconcile()
        assertEquals(2, saves)
        assertFalse(state.dao.point(owner.uid, "10")!!.dirty)
        incoming = """{"trackStreams":[{"trackId":10,"positionSec":1.2,"trackLengthSec":60,"finished":false,"timestamp":"2024-01-02T00:00:00Z"}]}"""
        sync.reconcile()
        assertEquals(1200L, state.dao.point(owner.uid, "10")!!.position)
        assertEquals(2, saves)
        state.clear(owner.uid, true)
    }

    private val pending get() = SpokenPoint(owner.uid, "10", "20", 2500, 60000, 1704067200000L, false)

    @Test fun matchingReadAfterAnInterruptedWriteClearsDirtyWithoutResending() = runBlocking {
        auth.saveOrUpdateAccount(owner)
        state.clear(owner.uid, true)
        state.save(pending) { true }
        incoming = """{"trackStreams":[{"trackId":10,"positionSec":2.5,"trackLengthSec":60,"finished":false,"timestamp":"2024-01-01T00:00:00Z"}]}"""
        sync.reconcile()
        assertEquals(0, saves)
        assertEquals(pending.copy(dirty = false), state.dao.point(owner.uid, "10"))
    }

    @Test fun responseWithErrorIsNotEvidenceThatRemoteIsEmpty() = runBlocking {
        auth.saveOrUpdateAccount(owner)
        state.clear(owner.uid, true)
        state.save(pending) { true }
        errorAndResult = true
        sync.reconcile()
        assertEquals(0, saves)
        assertEquals(pending, state.dao.point(owner.uid, "10"))
    }

    @Test fun aMissingEpisodeDoesNotBlockAnotherBook() = runBlocking {
        auth.saveOrUpdateAccount(owner)
        state.clear(owner.uid, true)
        state.save(pending) { true }
        val book = pending.copy(partId = "11", albumId = "23", updatedAt = pending.updatedAt - 1000)
        state.save(book) { true }
        rejectFirstPart = true
        sync.reconcile()
        assertEquals(2, saves)
        assertEquals(book.copy(dirty = false), state.dao.point(owner.uid, "11"))
        assertEquals(pending, state.dao.point(owner.uid, "10"))
    }

    @Test fun aFullBatchOfGoneEpisodesDoesNotStarveAnOlderBook() = runBlocking {
        auth.saveOrUpdateAccount(owner)
        state.clear(owner.uid, true)
        state.save(pending) { true }
        repeat(12) {
            val part = (it + 101).toString()
            goneEpisodes.add(part)
            state.save(pending.copy(partId = part, albumId = "30", updatedAt = pending.updatedAt + 1 + it)) { true }
        }
        sync.reconcile()
        assertEquals(12, saves)
        sync.reconcile()
        assertEquals(pending.copy(dirty = false), state.dao.point(owner.uid, "10"))
        assertTrue(goneEpisodes.all { state.dao.point(owner.uid, it)?.dirty == true })
        assertTrue(saves <= 24)
    }

    @Test fun previouslyGoneEpisodeAtEndOfSecondBatchIsRetriedWhenAvailable() = runBlocking {
        auth.saveOrUpdateAccount(owner)
        state.clear(owner.uid, true)
        repeat(14) {
            val part = (it + 101).toString()
            goneEpisodes.add(part)
            state.save(pending.copy(partId = part, updatedAt = pending.updatedAt + it)) { true }
        }
        sync.reconcile()
        sync.reconcile()
        assertEquals(24, saves)
        goneEpisodes.clear()
        sync.reconcile()
        assertEquals(false, state.dao.point(owner.uid, "104")?.dirty)
        sync.reconcile()
        assertTrue((101..114).all { state.dao.point(owner.uid, it.toString())?.dirty == false })
        assertEquals(38, saves)
    }

    @Test fun finishedChapterCanResolveTheBookButNotOverrideAnUnrelatedPodcast() = runBlocking {
        auth.saveOrUpdateAccount(owner)
        state.clear(owner.uid, true)
        val done = pending.copy(albumId = "", finished = true, dirty = false)
        state.save(done) { true }
        sync.resolveRecent(owner.uid, setOf("23"))
        assertEquals("", state.dao.point(owner.uid, "10")!!.albumId)
        sync.resolveRecent(owner.uid, setOf("23"), includeFinished = true)
        assertEquals(done.copy(albumId = "23"), state.dao.point(owner.uid, "10"))
    }

    @Test fun objectWithNegativeResultDoesNotAcknowledgeAWrite() = runBlocking {
        auth.saveOrUpdateAccount(owner)
        state.clear(owner.uid, true)
        state.save(pending) { true }
        saveReply = 200 to """{"result":{"success":false}}"""
        sync.reconcile()
        assertEquals(pending, state.dao.point(owner.uid, "10"))
    }

    @Test fun pauseOnTheExactPeriodicSaveStillRequestsSyncOnce() = runBlocking {
        auth.saveOrUpdateAccount(owner)
        state.clear(owner.uid, true)
        var requests = 0
        coroutineScope {
            val tracker = ListeningTracker(app, auth, this) { requests++ }
            tracker.start(TrackDetailsDto(
                id = JsonPrimitive("10"), durationMs = 60000,
                albums = listOf(TrackAlbumDto(id = JsonPrimitive("20"), type = "audiobook"))
            ))
            tracker.tick("10", 5500, "test", true)
            tracker.flush()
            tracker.flush()
        }
        assertEquals(5500L, state.dao.point(owner.uid, "10")?.position)
        assertEquals(1, requests)
    }

    @Test fun aLongBackgroundChapterSchedulesPeriodicSyncWithoutAnActivity() = runBlocking {
        auth.saveOrUpdateAccount(owner)
        state.clear(owner.uid, true)
        var requests = 0
        coroutineScope {
            val tracker = ListeningTracker(app, auth, this) { requests++ }
            tracker.start(TrackDetailsDto(
                id = JsonPrimitive("10"), durationMs = 180000,
                albums = listOf(TrackAlbumDto(id = JsonPrimitive("20"), type = "podcast"))
            ))
            repeat(13) {
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(5))
                tracker.tick("10", (it + 1) * 5000L, "test", true)
            }
        }
        assertEquals(65000L, state.dao.point(owner.uid, "10")?.position)
        assertEquals(1, requests)
    }

    @Test fun equalTimestampWithDifferentPositionDoesNotAcknowledgeARewind() = runBlocking {
        auth.saveOrUpdateAccount(owner)
        state.clear(owner.uid, true)
        state.save(pending) { true }
        incoming = """{"trackStreams":[{"trackId":10,"positionSec":4.5,"trackLengthSec":60,"finished":false,"timestamp":"2024-01-01T00:00:00Z"}]}"""
        sync.reconcile()
        assertEquals(0, saves)
        assertEquals(pending, state.dao.point(owner.uid, "10"))
    }

    @Test fun remotePartIsBoundToTheOpenedAlbumAndNeverLeaksAcrossOwners() = runBlocking {
        auth.saveOrUpdateAccount(owner)
        state.clear(owner.uid, true)
        incoming = """{"trackStreams":[{"trackId":10,"positionSec":2.5,"trackLengthSec":60,"finished":false,"timestamp":"2024-01-01T00:00:00Z"}]}"""
        sync.refreshAlbum("other", "99", listOf("10"))
        assertNull(state.dao.point(owner.uid, "10"))
        sync.refreshAlbum(owner.uid, "20", listOf("10", "11"))
        assertEquals(pending.copy(dirty = false), state.dao.point(owner.uid, "10"))
        sync.refreshAlbum(owner.uid, "21", listOf("10"))
        assertEquals("20", state.dao.point(owner.uid, "10")!!.albumId)
        assertEquals(0, saves)
    }

    @Test fun recentPartsAreBoundByIdAndAmbiguousParentsAreIgnored() = runBlocking {
        auth.saveOrUpdateAccount(owner)
        state.clear(owner.uid, true)
        val point = pending.copy(albumId = "", dirty = false)
        state.save(point) { true }
        state.save(point.copy(partId = "11")) { true }
        sync.resolveRecent(owner.uid, setOf("21", "22", "23", "91"))
        assertEquals(point.copy(albumId = "23"), state.dao.point(owner.uid, "10"))
        assertEquals("", state.dao.point(owner.uid, "11")!!.albumId)
        assertNull(state.dao.point(owner.uid, "99"))
        assertEquals(0, saves)
    }

    @Test fun delayedReadCannotOverwriteARewindMadeDuringTheRequestEvenWithClockSkew() = runBlocking {
        auth.saveOrUpdateAccount(owner)
        state.clear(owner.uid, true)
        state.save(pending.copy(dirty = false)) { true }
        val rewind = pending.copy(position = 1000, updatedAt = pending.updatedAt + 500)
        duringRead = { runBlocking { state.save(rewind) { true } } }
        incoming = """{"trackStreams":[{"trackId":10,"positionSec":5.5,"trackLengthSec":60,"finished":false,"timestamp":"2024-01-01T00:00:01Z"}]}"""
        sync.reconcile()
        assertEquals(0, saves)
        assertEquals(rewind, state.dao.point(owner.uid, "10"))
    }
}
