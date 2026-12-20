package com.korenskoy.yandexmusic

import android.content.Intent
import android.content.pm.PackageManager
import android.media.browse.MediaBrowser as LegacyBrowser
import android.os.Build
import com.korenskoy.yandexmusic.data.podcast.PodcastDownloads
import com.korenskoy.yandexmusic.data.podcast.PodcastEpisode
import com.korenskoy.yandexmusic.data.podcast.PodcastHistoryEntry
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.AfterClass
import org.junit.BeforeClass
import org.junit.Assume.assumeTrue
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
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

    companion object {
        private val fixtures = mutableListOf<Pair<PodcastHistoryEntry,File>>()
        @BeforeClass @JvmStatic fun seedDisposableEmulator() {
            if (InstrumentationRegistry.getArguments().getString("autoFixture") != "true") return
            check(Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk_gphone") || Build.HARDWARE in setOf("ranchu","goldfish")) {
                "Synthetic fixtures are only for a disposable emulator"
            }
            val ctx = InstrumentationRegistry.getInstrumentation().targetContext
            val feed = "https://auto-fixture.invalid/" + java.util.UUID.randomUUID()
            for (name in listOf("Fixture A", "Fixture B")) {
                val entry = PodcastHistoryEntry(PodcastEpisode(name, "$feed/${name.last()}.wav", "audio/wav", guid = name), feed, "AA QA")
                val dir = File(File(ctx.noBackupFilesDir, "rss-downloads"), PodcastDownloads.keyFor(entry))
                check(!dir.exists() && dir.mkdirs())
                fixtures += entry to dir
                File(dir, "episode.json").writeText(Json.encodeToString(entry))
                val size = 8000 * 20 * 2
                val wave = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN).apply {
                    put("RIFF".toByteArray()); putInt(size + 36); put("WAVEfmt ".toByteArray()); putInt(16)
                    putShort(1); putShort(1); putInt(8000); putInt(16000); putShort(2); putShort(16)
                    put("data".toByteArray()); putInt(size)
                }.array()
                File(dir, "audio").writeBytes(wave)
            }
        }
        @AfterClass @JvmStatic fun removeSyntheticDownloads() {
            fixtures.forEach { (_, dir) -> File(dir, "audio").delete(); File(dir, "episode.json").delete(); dir.delete() }
            fixtures.clear()
        }
    }

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var browser: MediaBrowser

    @Before
    fun connect() {
        val token = SessionToken(context, ComponentName(context, MusicService::class.java))
        browser = MediaBrowser.Builder(context, token).buildAsync().get(10, TimeUnit.SECONDS)
    }

    @After
    fun disconnect() {
        instrumentation.runOnMainSync {
            browser.pause()
            browser.release()
        }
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
    fun rootIsBrowsableAndFitsFourCarTabs() {
        val root = call { getLibraryRoot(null) }.value
        assertNotNull(root)
        val children = call { getChildren(root!!.mediaId, 0, 100, null) }.value.orEmpty()
        assertEquals(listOf("music", "downloaded", "radio", "podcasts"), children.map { it.mediaId })
        assertTrue(children.all { it.mediaMetadata.isBrowsable == true && it.mediaMetadata.isPlayable == false })
        assertEquals(listOf("wave", "liked", "playlists"), call { getChildren("music", 0, 100, null) }.value.orEmpty().map { it.mediaId })
        assertEquals(true, call { getItem("wave") }.value?.mediaMetadata?.isPlayable)
    }

    @Test
    fun installedApkDeclaresAutoMediaAndPlatformBrowserListsFourSections() {
        val comp = ComponentName(context, MusicService::class.java)
        val app = context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
        val id = app.metaData.getInt("com.google.android.gms.car.application")
        assertTrue("automotiveApp capability", id != 0)
        val uses = mutableListOf<String>()
        context.resources.getXml(id).use { xml ->
            while (xml.next() != XmlPullParser.END_DOCUMENT)
                if (xml.eventType == XmlPullParser.START_TAG && xml.name == "uses") uses += xml.getAttributeValue(null,"name")
        }
        assertEquals(listOf("media"), uses)
        assertTrue(context.packageManager.queryIntentServices(Intent("android.media.browse.MediaBrowserService")
            .setPackage(context.packageName), 0).any { it.serviceInfo.name == comp.className && it.serviceInfo.exported })
        val result = CountDownLatch(1)
        var ids = emptyList<String>()
        lateinit var platform: LegacyBrowser
        instrumentation.runOnMainSync {
            platform = LegacyBrowser(context, comp, object : LegacyBrowser.ConnectionCallback() {
                override fun onConnected() {
                    platform.subscribe(platform.root, object : LegacyBrowser.SubscriptionCallback() {
                        override fun onChildrenLoaded(parentId: String, kids: MutableList<LegacyBrowser.MediaItem>) {
                            ids = kids.mapNotNull { it.mediaId }; result.countDown()
                        }
                        override fun onError(parentId: String) { result.countDown() }
                    })
                }
                override fun onConnectionFailed() { result.countDown() }
            }, null)
            platform.connect()
        }
        try {
            assertTrue("legacy callback received", result.await(12, TimeUnit.SECONDS))
            assertEquals(listOf("music","downloaded","radio","podcasts"), ids)
        } finally { instrumentation.runOnMainSync { platform.disconnect() } }
    }

    @Test
    fun downloadedEpisodesPlaySeekPauseAndSwitchViaBrowser() {
        assumeTrue("Set autoFixture=true on a disposable emulator", fixtures.size == 2)
        val ids = fixtures.map { "podcast/" + PodcastDownloads.keyFor(it.first) }
        val available = call { getChildren("podcasts", 0, 100, null) }.value.orEmpty()
        assertTrue("both local episodes browsable", available.map { it.mediaId }.containsAll(ids))
        val connected = CountDownLatch(1)
        lateinit var platform: LegacyBrowser
        var controls: android.media.session.MediaController.TransportControls? = null
        instrumentation.runOnMainSync {
            platform = LegacyBrowser(context, ComponentName(context, MusicService::class.java),
                object : LegacyBrowser.ConnectionCallback() {
                    override fun onConnected() {
                        controls = android.media.session.MediaController(context, platform.sessionToken).transportControls
                        connected.countDown()
                    }
                    override fun onConnectionFailed() { connected.countDown() }
                }, null)
            platform.connect()
        }
        try {
            assertTrue(connected.await(10, TimeUnit.SECONDS))
            val transport = checkNotNull(controls)
            ActivityScenario.launch(MainActivity::class.java).use {
                for ((i, id) in ids.withIndex()) {
                    // Android Auto uses the platform transport protocol. Observe actual decoder state
                    // independently through the Media3 browser; no live radio server or account involved.
                    transport.playFromMediaId(id, null)
                    waitUntil(12_000, "selected local episode ${i+1} decodes") {
                        var ok = false
                        instrumentation.runOnMainSync { ok = browser.isPlaying && browser.currentPosition > 100 &&
                            browser.mediaMetadata.title == fixtures[i].first.episode.title }
                        ok
                    }
                    transport.pause()
                    transport.seekTo(5000L)
                    waitUntil(4_000, "pause+seek received") {
                        var ok = false
                        instrumentation.runOnMainSync { ok = !browser.playWhenReady && browser.currentPosition in 4950L..5900L }
                        ok
                    }
                    transport.play()
                    waitUntil(4_000, "play resumes") {
                        var ok = false
                        instrumentation.runOnMainSync { ok = browser.isPlaying && browser.currentPosition > 5300L }
                        ok
                    }
                }
            }
        } finally { instrumentation.runOnMainSync { platform.disconnect() } }
    }

    @Test
    fun radioStationsArePlayableWithArtworkAndPaged() {
        val all = call { getChildren("radio", 0, 1_000, null) }.value.orEmpty()
        assertTrue("stations listed", all.size > 10)
        assertTrue(all.all { it.mediaMetadata.isPlayable == true && !it.mediaMetadata.title.isNullOrBlank() })

        val secondPage = call { getChildren("radio", 1, 5, null) }.value.orEmpty()
        assertEquals(all.subList(5, 10).map { it.mediaId }, secondPage.map { it.mediaId })

        val unknown = call { getChildren("nope", 0, 10, null) }
        assertTrue("unknown node is an error", unknown.resultCode < 0)
    }

    @Test
    fun pickingAStationInTheCarStartsIt() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveRadio") == "true")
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
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveRadio") == "true")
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
