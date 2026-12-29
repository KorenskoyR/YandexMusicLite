package com.korenskoy.yandexmusic

import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.korenskoy.yandexmusic.data.download.StorageAccess
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.DeliverySource
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.domain.repository.PlayerRepository
import com.korenskoy.yandexmusic.widget.WidgetDependencies
import dagger.hilt.android.EntryPointAccessors
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Use only on a fresh, disposable emulator. The optional SAF exercise uses the same real player. */
@RunWith(AndroidJUnit4::class)
class DownloadsQueueInstrumentedTest {
    @Test
    fun missingThenBrokenThenPlayableFileInBackground() {
        assumeTrue(downloadsLab())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val downloads = EntryPointAccessors.fromApplication(context.applicationContext, StorageAccess::class.java).downloads()
        val dir = File(context.filesDir, "tracks").apply { mkdirs() }
        val good = File(dir, "901170801.mp3")
        val bad = File(dir, "901170802.mp3")
        check(!good.exists() && !bad.exists() && !downloads.isExternalDestination())
        try {
            writeTestMp3(good)
            bad.writeBytes(ByteArray(90_001) { 0x31 })
            downloads.refresh()
            verifyDownloadedPlayback("901170801", usb = false)
            check(good.isFile && bad.isFile)
        } finally {
            good.delete()
            bad.delete()
            downloads.refresh()
        }
    }
}

internal fun downloadsLab(): Boolean {
    val args = InstrumentationRegistry.getArguments()
    return args.getString("ymlQueue") == "verify" && args.getString("ymlLab") == "disposable" &&
        Build.HARDWARE in setOf("ranchu", "goldfish")
}

internal fun verifyDownloadedPlayback(id: String, usb: Boolean) {
    check(downloadsLab())
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val context = instrumentation.targetContext.applicationContext
    val device = UiDevice.getInstance(instrumentation)
    check(listOf("ro.boot.qemu", "ro.kernel.qemu").any { device.executeShellCommand("getprop $it").trim() == "1" })
    val accounts = EntryPointAccessors.fromApplication(context, DebugAuthEntryPoint::class.java).authRepository()
    check(accounts.allAccounts.value.isEmpty())
    val downloads = EntryPointAccessors.fromApplication(context, StorageAccess::class.java).downloads()
    val controller = EntryPointAccessors.fromApplication(context, WidgetDependencies::class.java).playbackController()
    val player = controller.javaClass.getDeclaredField("playerRepository").run {
        isAccessible = true
        get(controller) as PlayerRepository
    }
    fun waitFor(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $label" }
            SystemClock.sleep(80)
        }
    }
    val tracks = listOf("901170803", "901170802", id).map {
        TrackDetailsDto(id = JsonPrimitive(it), title = "Offline fixture $it", durationMs = 60_000L)
    }
    check(!downloads.isKnownDownloaded(tracks.first().idString))
    TestAuthSeed.seedVerifiedPlusAccount(context)
    try {
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            waitFor("account and downloads") { controller.isSessionRestored.value && downloads.isKnownDownloaded(id) }
            try {
                activity.onActivity {
                    controller.playTrack(tracks.first().idString, tracks, PlaylistSource.DOWNLOADS)
                }
                waitFor("the surviving download") {
                    player.isPlaying.value && player.soundingTrackId.value == id && controller.progress.value > 300L
                }
                val start = controller.progress.value
                device.pressHome()
                waitFor("background audio") { controller.progress.value >= start + 2_000L }
                instrumentation.runOnMainSync {
                    val item = player.getPlayer().currentMediaItem
                    assertEquals(id, item?.mediaId)
                    assertEquals(if (usb) "content" else "file", item?.localConfiguration?.uri?.scheme)
                    assertEquals(PlaylistSource.DOWNLOADS, controller.currentSource.value)
                    assertEquals(DeliverySource.DOWNLOAD, controller.deliverySnapshot().source)
                    check(player.isPlaying.value)
                    controller.pause()
                }
                waitFor("pause") { !player.isPlaying.value }
                instrumentation.runOnMainSync { controller.play() }
                val paused = controller.progress.value
                waitFor("resume") { player.soundingTrackId.value == id && controller.progress.value >= paused + 1_000L }
                Log.i("YmlDownloads", "usb=$usb source=DOWNLOAD background=ok resume=ok")
            } finally {
                instrumentation.runOnMainSync {
                    controller.pause(silent = true)
                    player.stop()
                }
            }
        }
    } finally {
        TestAuthSeed.clearAccounts(context)
    }
}
