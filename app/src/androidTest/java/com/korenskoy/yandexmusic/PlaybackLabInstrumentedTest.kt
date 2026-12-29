package com.korenskoy.yandexmusic

import android.content.Intent
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import androidx.lifecycle.ViewModelProvider
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.AudioFocusBridge
import com.korenskoy.yandexmusic.data.player.JournalStore
import com.korenskoy.yandexmusic.data.player.LinkState
import com.korenskoy.yandexmusic.data.player.PlaybackController
import com.korenskoy.yandexmusic.data.player.PlaybackJournal
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.data.player.StopCause
import com.korenskoy.yandexmusic.data.repository.RadioRepository
import com.korenskoy.yandexmusic.domain.repository.PlayerRepository
import com.korenskoy.yandexmusic.presentation.main.MainViewModel
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

internal fun writeLabTone(file: File, seconds: Int, frequency: Int = 330) {
    val rate = 8_000
    val size = seconds * rate * 2
    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray()).putInt(16)
        putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        put("data".toByteArray()).putInt(size)
    }
    val samples = ByteBuffer.allocate(rate * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
        repeat(rate) { putShort((sin(2 * PI * frequency * it / rate) * 950).toInt().toShort()) }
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

    /** Optional on a disposable emulator only. Never send the ordinary journal or an assertion containing it. */
    private inner class FocusTrace(private val id: String) {
        private val file = File(context.filesDir, PlaybackJournal.FILE_NAME)
        private val privateMarkers = listOf(
            "local_lab_", "Lab ", ".wav", "://", "journal 1", "eqAnnounces=", context.packageName, probe.substringBefore('/')
        )
        private val timed = Regex("""^\+\d+\s+мс\s+""")
        private val transition = Regex("""\b(?:NEXT|SWITCH|TRACK|DISCONTINUITY|PREPARE)\b""")
        private var beforeNext = ""

        fun interrupted() {
            if (id == "nav") {
                beforeNext = journal.focusReport()
                val rows = publish("focus", beforeNext)
                check(rows.any { " NAV_AUDIO " in it || " DUCK " in it })
                check(rows.none { " PAUSE " in it || " PAUSED " in it || " PLAY " in it })
                return
            }
            waitFor("position probes after permitted Play", 7_000) {
                val latest = journal.focusReport().substringAfter("Эпизод №").substringBefore("Эпизод №")
                latest.lines().count { " CHECK " in it || " STILL " in it } >= 2
            }
            beforeNext = journal.focusReport()
            val rows = publish("focus", beforeNext)
            val loss = if (id == "media") "LOSS" else "TRANSIENT"
            val required = if (id == "twoCalls") 2 else 1
            check(rows.count { " $loss " in it } >= required) { "Missing $loss in $id focus trace" }
            val decision = when (id) {
                "manual" -> "LISTENER_CANCELLED"
                "media" -> "PERMANENT_LOSS"
                else -> "RESUME"
            }
            check(rows.any { " $decision " in it }) { "Missing $decision in $id" }
            check(rows.any { " MOVING " in it })
            check(rows.none { " STILL " in it })
            if (id == "manual" || id == "media") check(rows.none { " RESUME " in it })
        }

        fun switched() {
            var saved = ""
            waitFor("saved focus trace after Next", 12_000) {
                saved = journal.focusReport()
                val changed = saved.substringAfter("Эпизод №").substringBefore("Эпизод №")
                val transitionAt = transition.find(changed)?.range?.first ?: return@waitFor false
                val after = changed.substring(transitionAt)
                " MOVING " in after && " CHECK " in after && saved != beforeNext && restoredBlock() == saved
            }
            val rows = publish("next", saved)
            check(rows.any { transition.containsMatchIn(it) }) { "Missing track transition in $id focus trace" }
        }

        fun clearAndVerify() {
            waitFor("player stopped before clearing focus trace") { !repo.isPlaying.value }
            instrumentation.runOnMainSync { journal.clear() }
            check(journal.focusReport().isEmpty()) { "Focus trace retained after clear" }
            waitFor("cleared focus trace persisted", 10_000) { restoredBlock() == "" }
            check(journal.focusReport().isEmpty()) { "Late event restored the cleared focus trace" }
        }

        // A fresh instance exercises the on-disk decoder. Never attach a second writer to the real store.
        private fun restoredBlock(): String? {
            val snapshot = try {
                file.readText()
            } catch (_: IOException) {
                return null
            }
            if (!snapshot.startsWith("journal ") || !snapshot.contains("\nS\t") || !snapshot.endsWith('\n')) return null
            val readOnly = object : JournalStore {
                override fun load() = snapshot
                override fun requestSave(urgent: Boolean, text: () -> String) = Unit
            }
            return PlaybackJournal(store = readOnly).focusReport()
        }

        // am instrument -w -r. Join chunks by case, phase and 1-based index, then decode the UTF-8 block.
        private fun publish(phase: String, block: String): List<String> {
            check(block.startsWith("Аудиофокус")) { "Missing focus report header ($id/$phase)" }
            check(privateMarkers.none { block.contains(it, ignoreCase = true) }) { "Unexpected private data in focus report" }
            val lines = block.lines().map { it.trimStart() }
            val minimum = if (id == "twoCalls") 2 else 1
            check(lines.count { it.startsWith("Эпизод №") } in minimum..10) { "Unexpected number of focus episodes" }
            val rows = lines.filter { timed.containsMatchIn(it) }
            check(rows.isNotEmpty()) { "Missing monotonic event times in focus report" }
            val parts = Base64.encodeToString(block.toByteArray(Charsets.UTF_8), Base64.NO_WRAP).chunked(2400)
            parts.forEachIndexed { index, part ->
                val payload = "$id:$phase:${index + 1}/${parts.size}:$part"
                instrumentation.sendStatus(2, Bundle().apply { putString("ymlFocusTrace", payload) })
            }
            return rows
        }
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

    private fun interruptRetryOnDevice(case: String) {
        val audio = checkNotNull(context.getSystemService(AudioManager::class.java))
        val mute = case == "radioMute"
        check(!audio.isStreamMute(AudioManager.STREAM_MUSIC))
        try {
            if (mute) {
                audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
                waitFor("music stream muted", 600) { audio.isStreamMute(AudioManager.STREAM_MUSIC) }
            } else {
                val wake = (context.applicationContext as YandexMusicApp).deviceWake.get()
                instrumentation.runOnMainSync {
                    val bridge = field<AudioFocusBridge>(controller, "audioFocusBridge")
                    wake.dispatchForTest(Intent("com.dudu.acc.off"))
                    check(bridge.headUnitAsleep)
                    wake.dispatchForTest(Intent(Intent.ACTION_SCREEN_ON))
                    check(!bridge.headUnitAsleep)
                }
            }
            // Cross the original retry deadline, including the case of a slow first buffer.
            val until = SystemClock.elapsedRealtime() + 2_500
            do {
                Thread.sleep(100)
                check(!repo.isPlaying.value && !controller.isStarting.value) { "Radio restarted during $case" }
            } while (SystemClock.elapsedRealtime() < until)
            var pending = true
            instrumentation.runOnMainSync { pending = controller.radioReconnectPending }
            check(!pending) { "Radio retry survived $case" }
        } finally {
            if (mute) audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
        }
        if (!mute) instrumentation.runOnMainSync { controller.play() }
    }

    /** Replace one live item with either a clean EOF or a read error. The retry opens the real station. */
    private fun interruptRadioRetry(case: String) {
        val token = UUID.randomUUID().toString().replace("-", "")
        val input = File(context.cacheDir, "radio-$token.wav")
        check(!input.exists())
        val eof = case == "radioEof" || case == "radioEofTransient"
        try {
            if (eof) writeLabTone(input, 2)
            verifyRadioRecovery(case, input, token)
        } finally {
            if (eof) input.delete()
        }
    }

    private fun verifyRadioRecovery(case: String, input: File, token: String) {
        val stationId = checkNotNull(repo.currentTrackId.value)
        instrumentation.runOnMainSync {
            val player = repo.getPlayer()
            val item = checkNotNull(player.currentMediaItem)
            player.setMediaItem(item.buildUpon().setUri(Uri.fromFile(input)).build())
            player.prepare()
        }
        fun pending(): Boolean {
            var active = false
            instrumentation.runOnMainSync { active = field<kotlinx.coroutines.Job?>(controller, "radioRetryJob")?.isActive == true }
            return active
        }
        waitFor("radio retry scheduled", 10_000) {
            check(controller.currentTrack.value?.idString == stationId) { "Radio station changed after interruption" }
            pending() && !repo.isPlaying.value
        }
        val errorAt = SystemClock.elapsedRealtime()
        Thread.sleep(720)
        check(pending()) { "Retry already over before focus probe" }
        if (case == "radioMute" || case == "radioSleep") {
            interruptRetryOnDevice(case)
        } else if (case != "radioRetry" && case != "radioEof") {
            val mode = if (case == "radioLoss") "media" else "transient"
            val launch = shell("am start -W -n $probe --es mode $mode --es token $token --ei holdMs 3700")
            check("Error" !in launch)
            fun saw(stage: String): Boolean = shell("logcat -d -s YmlProbe:I").contains("$token $stage $mode")
            waitFor("radio competitor acquired focus", 4_000) { saw("GRANTED") }
            val waited = SystemClock.elapsedRealtime() - errorAt
            Log.i("YmlLab", "radio case=$case probeAfterMs=$waited")
            check(waited < 1_500) { "Retry window elapsed before the focus grant was observed" }
            val loss = if (case == "radioLoss") "LOSS" else "TRANSIENT"
            var restarted = false
            waitFor("radio competitor released", 6_000) {
                val released = saw("RELEASED")
                if (!released && repo.isPlaying.value) restarted = true
                released
            }
            val observed = journal.focusReport().lines().any { " $loss " in it }
            Log.i("YmlLab", "radio case=$case observed=$observed restarted=$restarted")
            check(observed && !restarted) { "Radio lost focus listener or replayed during interruption" }
        }
        if (case == "radioLoss") {
            Thread.sleep(1_500)
            check(!repo.isPlaying.value && !pending()) { "Radio replayed after permanent loss" }
            instrumentation.runOnMainSync { controller.play() }
        }
        waitFor("station playing again", 40_000) { repo.soundingTrackId.value == stationId && repo.isPlaying.value }
        progress()
        Log.i("YmlLab", "COMPLETE $case")
    }

    /** Hold the station at a deterministic EOF with both transports down. A separate PCM source
     * checks the actual Android music stream after the service has released its focus request. */
    private fun radioNetworkReturn(case: String) {
        val station = checkNotNull(repo.currentTrackId.value)
        val audio = checkNotNull(context.getSystemService(AudioManager::class.java))
        val tone = File.createTempFile("radio", ".wav", context.cacheDir)
        val other = if (case == "radioBusy") android.media.MediaPlayer() else null
        try {
            writeLabTone(tone, 3)
            withNetworkChanges {
                val primary = disableBackupNetwork()
                instrumentation.runOnMainSync {
                    val player = repo.getPlayer()
                    val item = checkNotNull(player.currentMediaItem)
                    player.setMediaItem(item.buildUpon().setUri(Uri.fromFile(tone)).build())
                    player.prepare()
                }
                shell("svc $primary disable")
                waitFor("radio offline", 15_000) { connectivity.activeNetwork == null }
                waitFor("station stopped while offline") {
                    repo.currentTrackId.value == null && !repo.isPlaying.value && !audio.isMusicActive
                }
                Thread.sleep(1_000)
                other?.apply {
                    setDataSource(tone.path)
                    isLooping = true
                    prepare()
                    start()
                    waitFor("other music active") { audio.isMusicActive }
                }
            }
            waitFor("network detected", 30_000) { controller.linkState.value == LinkState.GOOD }
            if (other != null) {
                Thread.sleep(3_000)
                check(other.isPlaying && audio.isMusicActive)
                check(!repo.isPlaying.value && !controller.isStarting.value) { "Radio overtook other audio" }
                other.stop()
                instrumentation.runOnMainSync { controller.play() }
            }
            waitFor("same station after network return", 40_000) {
                repo.isPlaying.value && repo.soundingTrackId.value == station
            }
            progress()
            Log.i("YmlLab", "COMPLETE $case")
        } finally {
            other?.release()
            tone.delete()
        }
    }

    /** Same service and output as the local-file run, but with a real, continuous HTTPS stream. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun backgroundRadio(case: String) {
        val args = InstrumentationRegistry.getArguments()
        val seconds = if (case == "backgroundRadio") requireNotNull(args.getString("radioSeconds")).toInt() else 60
        check(seconds in setOf(60, 1_800, 7_200))
        val station = RadioRepository(context).getBuiltinStations().single { it.id == "rus_radio" }
        TestAuthSeed.seedVerifiedPlusAccount(context)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                val observers = mutableListOf<Pair<ExoPlayer, RadioLoadTrace>>()
                activity.onActivity {
                    vm = ViewModelProvider(it)[MainViewModel::class.java]
                    controller = field(vm, "playbackController")
                    repo = field(controller, "playerRepository")
                    journal = field(controller, "journal")
                    journal.clear()
                    if (case == "backgroundRadio") {
                        for (slot in listOf("playerA", "playerB")) {
                            val player = field<ExoPlayer>(repo, slot)
                            val trace = RadioLoadTrace(slot)
                            player.addAnalyticsListener(trace)
                            observers += player to trace
                        }
                    }
                    controller.playRadioStation(station)
                }
                try {
                    waitFor("live audio", 40_000L) { repo.soundingTrackId.value == "radio_${station.id}" }
                    if (case == "radioOffline" || case == "radioBusy") return radioNetworkReturn(case)
                    if (case != "backgroundRadio") return interruptRadioRetry(case)
                    val start = SystemClock.elapsedRealtime()
                    val first = repo.progress.value
                    var next = 60_000L
                    var longest = 0L
                    var lastMove = start
                    var previous = first
                    do {
                        Thread.sleep(250)
                        val now = SystemClock.elapsedRealtime()
                        val elapsed = now - start
                        val position = repo.progress.value
                        check(repo.isPlaying.value && repo.currentTrackId.value == "radio_${station.id}") {
                            "Radio paused or replaced after ${elapsed}ms"
                        }
                        longest = maxOf(longest, now - lastMove)
                        if (position > previous) lastMove = now
                        previous = position
                        if (elapsed >= next) {
                            Log.i("YmlLab", "sampleMs=$elapsed positionDelta=${position - first} maxGap=$longest")
                            next += 60_000L
                        }
                    } while (elapsed < seconds * 1_000L)
                    val elapsed = SystemClock.elapsedRealtime() - start
                    val delta = repo.progress.value - first
                    Log.i("YmlLab", "radioMs=$elapsed positionDelta=$delta maxGap=$longest")
                    check(longest < 2_500 && abs(delta - elapsed) < 2_500) {
                        "Radio motion gap=$longest drift=${delta - elapsed} ms"
                    }
                } finally {
                    instrumentation.runOnMainSync {
                        observers.forEach { (player, trace) -> player.removeAnalyticsListener(trace) }
                        vm.stopAndClearPlayer()
                    }
                }
            }
        } finally {
            TestAuthSeed.clearAccounts(context)
        }
        Log.i("YmlLab", "COMPLETE backgroundRadio")
    }

    @Test
    fun runScenario() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("requires a dedicated lab emulator", args.getString("ymlLab") == "disposable")
        check(shell("getprop ro.kernel.qemu") == "1" || shell("getprop ro.boot.qemu") == "1")
        val id = requireNotNull(args.getString("ymlCase"))
        if (id in setOf(
                "backgroundRadio", "radioLoss", "radioTransient", "radioRetry",
                "radioMute", "radioSleep", "radioEof", "radioEofTransient", "radioOffline", "radioBusy"
            )
        ) return backgroundRadio(id)
        val runId = requireNotNull(args.getString("ymlRun"))
        val trace = if (args.getString("ymlFocusTrace") == "verify") {
            require(id in setOf("twoCalls", "manual", "media", "assistant", "nav")) { "Unsupported focus trace case" }
            FocusTrace(id)
        } else null
        val seconds = when (id) {
            "offline7200" -> 7_320
            "offline1800" -> 1_920
            else -> 360
        }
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
                        "twoCalls" -> {
                            repeat(2) { focus("transient") }
                            focus("hud")
                            focus("assistant")
                        }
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
                            check(duration in listOf(1, 3, 5, 15, 30, 60, 90, 120, 180, 1800, 7200))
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
                    trace?.interrupted()
                    instrumentation.runOnMainSync { vm.playNext() }
                    waitFor("next track") { vm.currentTrack.value?.idString == queue[1].idString }
                    waitFor("second track progresses") { vm.progress.value in 400L..14_000L && repo.isPlaying.value }
                    trace?.switched()
                } finally {
                    instrumentation.runOnMainSync { vm.stopAndClearPlayer() }
                }
                trace?.clearAndVerify()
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
