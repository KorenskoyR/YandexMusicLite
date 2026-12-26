package com.korenskoy.yandexmusic

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.PlaybackController
import com.korenskoy.yandexmusic.data.player.PlaybackJournal
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.data.player.StopCause
import com.korenskoy.yandexmusic.domain.repository.PlayerRepository
import com.korenskoy.yandexmusic.presentation.main.MainViewModel
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

internal fun writeLabTone(file: File, seconds: Int) {
    val rate = 8_000
    val size = seconds * rate * 2
    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray()).putInt(16)
        putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        put("data".toByteArray()).putInt(size)
    }
    val samples = ByteBuffer.allocate(rate * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
        repeat(rate) { putShort((sin(2 * PI * 330 * it / rate) * 950).toInt().toShort()) }
    }
    file.outputStream().use { stream ->
        stream.write(header.array())
        repeat(seconds) { stream.write(samples.array()) }
    }
}

/** Opt-in disposable AVD only. Run one case per instrumentation process via the lab runner. */
@RunWith(AndroidJUnit4::class)
class PlaybackLabInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)!!
    private lateinit var vm: MainViewModel
    private lateinit var controller: PlaybackController
    private lateinit var repo: PlayerRepository
    private lateinit var journal: PlaybackJournal
    private val probe = "io.yml.qa.audioprobe/.ProbeActivity"

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText().trim() }

    private fun waitFor(label: String, timeout: Long = 15_000, condition: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + timeout
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < until) { "Timed out: $label" }
            Thread.sleep(80)
        }
    }

    private fun progress() {
        val start = vm.progress.value
        waitFor("position advances", 8_000) {
            repo.isPlaying.value && !vm.isBuffering.value && vm.progress.value > start + 350
        }
    }

    private fun volume(): Float {
        var current = 0f
        instrumentation.runOnMainSync { current = repo.getPlayer().volume }
        return current
    }

    private fun focus(mode: String, manual: Boolean = false) {
        val token = UUID.randomUUID().toString().replace("-", "")
        val baseline = volume()
        check(baseline > 0f)
        val duck = mode in setOf("nav", "notification", "hud")
        val pausedBefore = journal.state.value.events.count { it.kind == PlaybackJournal.Kind.PAUSED }
        val launch = shell("am start -W -n $probe --es mode $mode --es token $token --ei holdMs 4500")
        check(!launch.contains("Error")) { launch }
        fun saw(stage: String): Boolean {
            val lines = shell("logcat -d -s YmlProbe:I").lines().filter { it.contains(token) }
            check(lines.none { it.contains(" ERROR ") }) { "$lines" }
            return lines.any { it.contains("$token $stage $mode") }
        }
        waitFor("probe acquired focus", 4_000) { saw("GRANTED") }
        if (duck) {
            progress()
            check(journal.state.value.events.count { it.kind == PlaybackJournal.Kind.PAUSED } == pausedBefore)
            Log.i("YmlLab", "duck mode=$mode playerVolume=${volume()} baseline=$baseline")
        } else {
            val reason = if (mode == "media") StopCause.FOCUS_LOST else StopCause.FOCUS_TRANSIENT
            waitFor("service paused for $reason", 3_000) { !repo.isPlaying.value && controller.lastStopCause() == reason }
            if (manual) instrumentation.runOnMainSync { controller.pause() }
        }
        check(!saw("RELEASED")) { "Probe ended before the interruption was verified" }
        waitFor("probe abandoned focus", 7_000) { saw("RELEASED") }
        if (manual || mode == "media") {
            val until = SystemClock.elapsedRealtime() + 2_500
            while (SystemClock.elapsedRealtime() < until) {
                check(!repo.isPlaying.value) { "Unexpected auto-resume after $mode" }
                Thread.sleep(50)
            }
            instrumentation.runOnMainSync { controller.play() }
        }
        progress()
        waitFor("player volume restored", 4_000) { abs(volume() - baseline) < 0.02f }
    }

    private fun hasTransport(type: Int): Boolean =
        connectivity.getNetworkCapabilities(connectivity.activeNetwork)?.hasTransport(type) == true

    private fun withNetworkChanges(block: () -> Unit) {
        val wifi = shell("settings get global wifi_on")
        val data = shell("settings get global mobile_data")
        check(wifi in listOf("0", "1") && data in listOf("0", "1")) { "Unknown initial network state" }
        check(connectivity.activeNetwork != null) { "No initial network" }
        try {
            block()
        } finally {
            shell("svc data " + if (data == "1") "enable" else "disable")
            shell("svc wifi " + if (wifi == "1") "enable" else "disable")
            waitFor("network restored", 35_000) { connectivity.activeNetwork != null }
        }
    }

    // Wait for the backup transport to go away while the primary is still usable.
    // Otherwise failover can produce a brief null default before cellular takes over.
    @Suppress("DEPRECATION") // A bounded snapshot poll on the disposable AVD, not a network monitor.
    private fun disableBackupNetwork(): String {
        val primary = checkNotNull(connectivity.activeNetwork) { "No network before outage" }
        val onWifi = hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        check(onWifi || hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) { "Unexpected transport" }
        val backup = if (onWifi) "data" else "wifi"
        val setting = if (onWifi) "mobile_data" else "wifi_on"
        shell("svc $backup disable")
        waitFor("backup transport disabled", 20_000) {
            shell("settings get global $setting") == "0" && connectivity.allNetworks.none { network ->
                network != primary &&
                    connectivity.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            }
        }
        check(connectivity.activeNetwork == primary) { "Default network changed during outage setup" }
        return if (onWifi) "wifi" else "data"
    }

    private fun outage(seconds: Int, during: (() -> Unit)? = null) {
        val primary = disableBackupNetwork()
        shell("svc $primary disable")
        waitFor("no default network", 20_000) { connectivity.activeNetwork == null }
        val start = SystemClock.elapsedRealtime()
        val before = vm.progress.value
        var nextSample = 60_000L
        during?.invoke()
        while (SystemClock.elapsedRealtime() - start < seconds * 1_000L) {
            check(connectivity.activeNetwork == null) { "Network returned early" }
            check(repo.isPlaying.value) { "Local file paused while offline" }
            val now = SystemClock.elapsedRealtime() - start
            if (now >= nextSample) {
                Log.i("YmlLab", "sampleMs=$now positionDelta=${vm.progress.value - before}")
                nextSample += 60_000L
            }
            Thread.sleep(100)
        }
        check(connectivity.activeNetwork == null) { "Network returned early" }
        val elapsed = SystemClock.elapsedRealtime() - start
        val delta = vm.progress.value - before
        Log.i("YmlLab", "offlineMs=$elapsed positionDelta=$delta")
        if (during == null) check(abs(delta - elapsed) < 2_500) {
            "Position jumped or stalled by ${delta - elapsed} ms"
        }
        shell("svc data enable")
        waitFor("default network recovered", 35_000) { connectivity.activeNetwork != null }
        progress()
    }

    @Test
    fun runScenario() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("requires a dedicated lab emulator", args.getString("ymlLab") == "disposable")
        check(shell("getprop ro.kernel.qemu") == "1" || shell("getprop ro.boot.qemu") == "1")
        val id = requireNotNull(args.getString("ymlCase"))
        val runId = requireNotNull(args.getString("ymlRun"))
        val seconds = if (id == "offline1800") 1_920 else 360
        val file = File.createTempFile("lab", ".wav", context.cacheDir)
        val queue = (1..3).map {
            TrackDetailsDto(
                id = JsonPrimitive("local_lab_$it"), title = "Lab $it",
                durationMs = seconds * 1_000L, localUri = Uri.fromFile(file).toString()
            )
        }
        writeLabTone(file, seconds)
        TestAuthSeed.seedVerifiedPlusAccount(context)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                activity.onActivity {
                    vm = ViewModelProvider(it)[MainViewModel::class.java]
                    controller = field(vm, "playbackController")
                    repo = field(controller, "playerRepository")
                    journal = field(controller, "journal")
                    journal.clear()
                    vm.playTrack(queue.first().idString, queue, PlaylistSource.DEVICE)
                }
                try {
                    progress()
                    when (id) {
                        "nav", "hud", "assistant", "notification", "transient", "alarm", "media" -> focus(id)
                        "manual" -> focus("transient", manual = true)
                        "offlineNav" -> withNetworkChanges { outage(12) { focus("nav") } }
                        "offlineCall" -> withNetworkChanges { outage(15) { focus("transient") } }
                        "offlineManual" -> withNetworkChanges { outage(15) { focus("transient", manual = true) } }
                        "unstable" -> withNetworkChanges { listOf(1, 3, 5).forEach { outage(it) } }
                        "handoff" -> withNetworkChanges {
                            shell("svc data enable")
                            shell("svc wifi enable")
                            waitFor("Wi-Fi is default", 35_000) { hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }
                            shell("svc wifi disable")
                            waitFor("cellular is default", 35_000) { hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) }
                            progress()
                            shell("svc wifi enable")
                            waitFor("Wi-Fi restored", 35_000) { hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }
                            progress()
                        }
                        else -> {
                            val duration = id.removePrefix("offline").toInt()
                            check(duration in listOf(1, 3, 5, 15, 30, 60, 90, 120, 180, 1800))
                            withNetworkChanges { outage(duration) }
                        }
                    }
                    check(vm.currentTrack.value?.idString == queue.first().idString)
                    check(vm.currentPlaylist.value.map { it.idString } == queue.map { it.idString })
                    val events = journal.state.value.events
                    val backwards = events.filter { it.kind == PlaybackJournal.Kind.POSITION_BACK }
                    val stalls = events.filter { it.kind == PlaybackJournal.Kind.OUTPUT_STALL }
                    val result = "scenario=$id POSITION_BACK=${backwards.size} OUTPUT_STALL=${stalls.size}"
                    Log.i("YmlLab", result)
                    check(backwards.isEmpty() && stalls.isEmpty()) { result }
                    instrumentation.runOnMainSync { vm.playNext() }
                    waitFor("next track") { vm.currentTrack.value?.idString == queue[1].idString }
                    waitFor("second track progresses") { vm.progress.value in 400L..14_000L && repo.isPlaying.value }
                } finally {
                    instrumentation.runOnMainSync { vm.stopAndClearPlayer() }
                }
            }
        } finally {
            TestAuthSeed.clearAccounts(context)
            file.delete()
        }
        Log.i("YmlLab", "COMPLETE $runId $id")
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(instance: Any, name: String): T =
        instance.javaClass.getDeclaredField(name).run { isAccessible = true; get(instance) as T }
}
