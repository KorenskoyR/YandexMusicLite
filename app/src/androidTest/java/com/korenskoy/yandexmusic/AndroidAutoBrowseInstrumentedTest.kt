package com.korenskoy.yandexmusic

import android.content.ComponentName
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaBrowser
import androidx.media3.session.SessionToken
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.player.MusicService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.TimeUnit

/**
 * Browses MusicService the way Android Auto does (MediaBrowser, no Activity) and starts a radio
 * station from the tree. Radio needs no Yandex account.
 */
@RunWith(AndroidJUnit4::class)
class AndroidAutoBrowseInstrumentedTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var browser: MediaBrowser

    @Before
    fun connect() {
        TestAuthSeed.seedVerifiedPlusAccount(context)
        val token = SessionToken(context, ComponentName(context, MusicService::class.java))
        browser = MediaBrowser.Builder(context, token).buildAsync().get(10, TimeUnit.SECONDS)
    }

    @After
    fun disconnect() {
        instrumentation.runOnMainSync {
            if (::browser.isInitialized) {
                browser.pause()
                browser.release()
            }
        }
        TestAuthSeed.clearAccounts(context)
    }

    /** Browser calls must start on the main thread; the result is awaited on the test thread. */
    private fun <T : Any> call(request: MediaBrowser.() -> ListenableFuture<LibraryResult<T>>): LibraryResult<T> {
        lateinit var future: ListenableFuture<LibraryResult<T>>
        instrumentation.runOnMainSync { future = browser.request() }
        return future.get(10, TimeUnit.SECONDS)
    }

    private fun waitUntil(timeoutMs: Long, message: String, condition: () -> Boolean) {
        val start = System.currentTimeMillis()
        while (!condition()) {
            if (System.currentTimeMillis() - start > timeoutMs) throw AssertionError("Timeout: $message")
            Thread.sleep(50)
        }
    }

    @Test
    fun rootListsWaveLikedDownloadedAndRadio() {
        val root = call { getLibraryRoot(null) }.value
        assertNotNull(root)
        val children = call { getChildren(root!!.mediaId, 0, 100, null) }.value.orEmpty()
        assertEquals(listOf("wave", "liked", "downloaded", "playlists", "radio"), children.map { it.mediaId })
        assertEquals(true, children.first().mediaMetadata.isPlayable)
        assertTrue(children.drop(1).all { it.mediaMetadata.isBrowsable == true })
    }

    @Test
    fun rootHintsAreSpecificToTheRequestAndKeepEverySourceReachable() {
        val legacy = call { getLibraryRoot(null) }.value!!.mediaId
        val constrained = (1..4).associateWith { limit ->
            val params = androidx.media3.session.MediaLibraryService.LibraryParams.Builder()
                .setExtras(android.os.Bundle().apply {
                    putInt("androidx.media.MediaBrowserCompat.Extras.KEY_ROOT_CHILDREN_LIMIT", limit)
                    putBoolean("androidx.media3.session.LibraryParams.Extras.KEY_ROOT_CHILDREN_BROWSABLE_ONLY", true)
                }).build()
            call { getLibraryRoot(params) }.value!!.mediaId
        }
        for ((limit, id) in constrained) {
            val tabs = call { getChildren(id, 0, 100, null) }.value.orEmpty()
            assertEquals(limit, tabs.size)
            assertTrue(tabs.all { it.mediaMetadata.isBrowsable == true && it.mediaMetadata.isPlayable == false })
            val reachable = tabs.flatMap { tab ->
                if (tab.mediaId == "radio") listOf(tab.mediaId)
                else call { getChildren(tab.mediaId, 0, 100, null) }.value.orEmpty().map { it.mediaId }
            }
            assertTrue(reachable.containsAll(listOf("wave", "liked", "playlists", "radio", "downloaded_app", "device")))
            assertEquals(reachable.distinct(), reachable)
        }
        assertEquals(5, call { getChildren(legacy, 0, 100, null) }.value.orEmpty().size)
    }

    @Test
    fun browserSearchDoesNotStartPlaybackAndRespectsPaging() {
        val requested = call { search("radio record", null) }
        assertEquals(0, requested.resultCode)
        val results = call { getSearchResult("radio record", 0, 20, null) }.value.orEmpty()
        assertEquals(listOf("radio/record"), results.map { it.mediaId })
        assertTrue(call { getSearchResult("radio record", 1, 20, null) }.value.orEmpty().isEmpty())
    }

    @Test
    fun expiryHidesCatalogueLinksAndInvalidatesEarlierSearchWithoutLockingRadio() {
        assertEquals(0, call { search("Включи мою волну", null) }.resultCode)
        assertEquals(listOf("wave"), call { getSearchResult("Включи мою волну", 0, 10, null) }.value.orEmpty().map { it.mediaId })
        val auth = dagger.hilt.android.EntryPointAccessors.fromApplication(
            context.applicationContext, DebugAuthEntryPoint::class.java
        ).authRepository()
        val active = requireNotNull(auth.getActiveAccount())
        val expired = active.copy(hasPlus = false, plusCheckedAt = active.plusCheckedAt + 1, plusExpiresAt = null)
        auth.saveOrUpdateAccount(expired)
        assertTrue(auth.getActiveAccount()?.activated == true)
        val root = call { getLibraryRoot(null) }.value!!.mediaId
        val allowed = call { getChildren(root, 0, 100, null) }.value.orEmpty()
        assertEquals(listOf("device", "radio"), allowed.map { it.mediaId })
        assertTrue(call { getChildren("liked", 0, 20, null) }.resultCode < 0)
        assertTrue(call { getItem("wave") }.resultCode < 0)
        assertTrue(call { getItem("downloaded_app") }.resultCode < 0)
        assertTrue(call { getSearchResult("Включи мою волну", 0, 10, null) }.resultCode < 0)
        assertEquals("radio/record", call { getItem("radio/record") }.value?.mediaId)
        assertEquals(0, call { search("radio record", null) }.resultCode)
        assertEquals(listOf("radio/record"), call { getSearchResult("radio record", 0, 10, null) }.value.orEmpty().map { it.mediaId })
    }

    @Test
    fun offlineAndRecentRequestsDoNotPolluteDefaultRoot() {
        val offline = androidx.media3.session.MediaLibraryService.LibraryParams.Builder().setOffline(true).build()
        val recent = androidx.media3.session.MediaLibraryService.LibraryParams.Builder().setRecent(true).build()
        val folders = call { getLibraryRoot(offline) }.value!!.mediaId
        val last = call { getLibraryRoot(recent) }.value!!.mediaId
        assertEquals(listOf("downloaded_app", "device"), call { getChildren(folders, 0, 20, null) }.value.orEmpty().map { it.mediaId })
        val resume = call { getChildren(last, 0, 20, null) }.value.orEmpty()
        assertTrue(resume.size <= 1 && resume.all { it.mediaId == "continue" })
        assertEquals("root", call { getLibraryRoot(null) }.value!!.mediaId)
    }

    @Test
    fun radioStationsArePlayableWithArtworkAndPaged() {
        val all = call { getChildren("radio", 0, 1_000, null) }.value.orEmpty()
        assertTrue("stations listed", all.size > 10)
        assertTrue(all.all { it.mediaMetadata.isPlayable == true && it.mediaMetadata.artworkUri != null })

        val secondPage = call { getChildren("radio", 1, 5, null) }.value.orEmpty()
        assertEquals(all.subList(5, 10).map { it.mediaId }, secondPage.map { it.mediaId })

        val unknown = call { getChildren("nope", 0, 10, null) }
        assertTrue("unknown node is an error", unknown.resultCode < 0)
    }

    @Test
    fun pickingAStationInTheCarStartsIt() {
        val station = call { getItem("radio/record") }.value
        assertNotNull(station)
        // Android 15 grants audio focus only to a foreground app. In a car that comes from the Android Auto
        // binding; here the app itself is brought to the front.
        ActivityScenario.launch(MainActivity::class.java).use {
            instrumentation.runOnMainSync {
                browser.setMediaItem(station!!)
                browser.prepare()
                browser.play()
            }
            waitUntil(30_000, "station plays") {
                var ok = false
                instrumentation.runOnMainSync {
                    ok = browser.isPlaying && browser.currentMediaItem?.mediaId == "radio_record"
                }
                ok
            }
            instrumentation.runOnMainSync { browser.pause() }
        }
    }

    @Test
    fun voiceSearchForAStationNameStartsThatStation() {
        val voiceRequest = androidx.media3.common.MediaItem.Builder()
            .setRequestMetadata(
                androidx.media3.common.MediaItem.RequestMetadata.Builder().setSearchQuery("radio record").build()
            )
            .build()
        ActivityScenario.launch(MainActivity::class.java).use {
            instrumentation.runOnMainSync {
                browser.setMediaItem(voiceRequest)
                browser.prepare()
                browser.play()
            }
            waitUntil(30_000, "station plays") {
                var ok = false
                instrumentation.runOnMainSync {
                    ok = browser.isPlaying && browser.currentMediaItem?.mediaId == "radio_record"
                }
                ok
            }
            instrumentation.runOnMainSync { browser.pause() }
        }
    }
}
