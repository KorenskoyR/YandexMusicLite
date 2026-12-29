package com.korenskoy.yandexmusic

import android.content.ComponentName
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaBrowser
import androidx.media3.session.SessionToken
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.util.concurrent.ListenableFuture
import com.korenskoy.yandexmusic.data.download.CollectionDownloadWorker
import com.korenskoy.yandexmusic.data.download.OfflineCollection
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.DeliverySource
import com.korenskoy.yandexmusic.data.player.MusicService
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.widget.WidgetDependencies
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit

/** Exercise direct MediaBrowser selection, independently of Android Auto voice search. */
@RunWith(AndroidJUnit4::class)
class CarDownloadsInstrumentedTest {
    @Test
    fun choosingAnAppDownloadInTheBrowserKeepsTheEntireQueueOffline() {
        assumeTrue(downloadsLab())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        val deps = EntryPointAccessors.fromApplication(context, CollectionDownloadWorker.Dependencies::class.java)
        check(deps.authRepository().allAccounts.value.isEmpty())
        val id = "901170811"
        val file = File(context.filesDir, "tracks/$id.mp3")
        check(!file.exists() && !deps.downloadManager().isExternalDestination())
        val item = TrackDetailsDto(id = JsonPrimitive(id), title = "Offline car", durationMs = 60_000L)
        val album = OfflineCollection("album:$id", "Offline", tracks = listOf(item))
        TestAuthSeed.seedVerifiedPlusAccount(context)
        try {
            file.parentFile?.mkdirs()
            writeTestMp3(file)
            deps.downloadManager().refresh()
            runBlocking { deps.offlineCollections().save(album) }
            val controller = EntryPointAccessors.fromApplication(context, WidgetDependencies::class.java).playbackController()
            val token = SessionToken(context, ComponentName(context, MusicService::class.java))
            val browser = MediaBrowser.Builder(context, token).buildAsync().get(15, TimeUnit.SECONDS)
            try {
                ActivityScenario.launch(MainActivity::class.java).use {
                    lateinit var lookup: ListenableFuture<LibraryResult<MediaItem>>
                    instrumentation.runOnMainSync { lookup = browser.getItem("downloaded/$id") }
                    val entry = checkNotNull(lookup.get(15, TimeUnit.SECONDS).value)
                    instrumentation.runOnMainSync {
                        browser.setMediaItem(entry)
                        browser.prepare()
                        browser.play()
                    }
                    val deadline = SystemClock.elapsedRealtime() + 20_000
                    while (controller.currentTrack.value?.idString != id || controller.progress.value < 300L) {
                        check(SystemClock.elapsedRealtime() < deadline) { "Downloaded MediaBrowser entry never started" }
                        SystemClock.sleep(80)
                    }
                    assertEquals(PlaylistSource.DOWNLOADS, controller.currentSource.value)
                    instrumentation.runOnMainSync {
                        assertEquals(DeliverySource.DOWNLOAD, controller.deliverySnapshot().source)
                    }
                }
            } finally {
                instrumentation.runOnMainSync {
                    browser.pause()
                    browser.release()
                    controller.pause(silent = true)
                }
            }
        } finally {
            runBlocking { deps.offlineCollections().remove(album.key) }
            file.delete()
            deps.downloadManager().refresh()
            TestAuthSeed.clearAccounts(context)
        }
    }
}
