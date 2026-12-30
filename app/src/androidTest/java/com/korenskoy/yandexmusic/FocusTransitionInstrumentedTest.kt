package com.korenskoy.yandexmusic

import android.Manifest
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.Player
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.AppPresence
import com.korenskoy.yandexmusic.data.player.PlaybackController
import com.korenskoy.yandexmusic.data.player.PlaybackJournal
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.domain.model.RepeatMode
import com.korenskoy.yandexmusic.domain.repository.PlayerRepository
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import com.korenskoy.yandexmusic.presentation.main.MainViewModel
import com.korenskoy.yandexmusic.widget.mediaButtonIntent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.FutureTask

// Local opt-in test only. Run on a fresh disposable emulator, one variant per process.
// am instrument -w -e ymlLab disposable -e class com.korenskoy.yandexmusic.FocusTransitionInstrumentedTest <package>.test/androidx.test.runner.AndroidJUnitRunner
@RunWith(AndroidJUnit4::class)
class FocusTransitionInstrumentedTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private lateinit var controller: PlaybackController
    private lateinit var repo: PlayerRepository
    private lateinit var settings: SettingsRepository
    private lateinit var journal: PlaybackJournal
    private lateinit var players: List<Player>
    private var losses = 0
    private var suppressions = 0
    private val listener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS) losses++
        }
        override fun onPlaybackSuppressionReasonChanged(reason: Int) {
            if (reason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) suppressions++
        }
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText().trim() }

    private fun <T> main(block: () -> T): T = FutureTask<T> { block() }.also(inst::runOnMainSync).get()

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(instance: Any, name: String): T =
        instance.javaClass.getDeclaredField(name).run { isAccessible = true; get(instance) as T }

    private fun await(label: String, timeoutMs: Long = 12_000, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!main(ready)) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out ${label}" }
            Thread.sleep(60)
        }
    }

    @Test fun transitions() = runTransitions(
        listOf("hard" to 0, "fade" to 3, "manual" to 3, "timer" to 3, "interrupt" to 3)
    )

    @Test fun muteAtEnd() = runTransitions(listOf("mute" to 0))

    @Test fun widgetAtNaturalEnd() = runTransitions(
        listOf(
            "widgetBroadcast" to 0, "widgetTransport" to 0, "widgetRepeat" to 0,
            "widgetEnableRepeat" to 0, "widgetDisableRepeat" to 0
        )
    )

    private fun runTransitions(cases: List<Pair<String, Int>>) {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("ymlLab") == "disposable")
        check(shell("getprop ro.kernel.qemu") == "1" || shell("getprop ro.boot.qemu") == "1")
        // When the competing app finishes, the notification prompt would keep the activity at STARTED.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            inst.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        // Distinct frequencies make both sides independently measurable in digital output.
        val audio = listOf(330, 550, 770).map { hz ->
            File.createTempFile("transition", ".wav", context.cacheDir).also { writeLabTone(it, 10, hz) }
        }
        val failures = mutableListOf<String>()
        TestAuthSeed.seedVerifiedPlusAccount(context)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                activity.onActivity {
                    val vm = ViewModelProvider(it)[MainViewModel::class.java]
                    controller = field(vm, "playbackController")
                    repo = field(controller, "playerRepository")
                    settings = field(controller, "settingsRepository")
                    journal = field(controller, "journal")
                    players = listOf(field<Player>(repo, "playerA"), field<Player>(repo, "playerB"))
                    players.forEach { p -> p.addListener(listener) }
                }
                val original = runBlocking { settings.crossfadeSeconds.first() }
                try {
                    await("restored") { controller.isSessionRestored.value }
                    for ((name, fade) in cases) {
                        try {
                            measure(audio, name, fade)
                            Log.i("YmlTransition", "PASS $name")
                        } catch (e: Exception) {
                            failures.add(name)
                            Log.e("YmlTransition", "FAIL $name ${e.javaClass.simpleName} ${e.message?.take(100)}")
                        } finally {
                            main { controller.cancelSleepTimer(); controller.stopAndClear() }
                            Thread.sleep(800)
                        }
                    }
                } finally {
                    main { players.forEach { it.removeListener(listener) } }
                    runBlocking { settings.setCrossfadeSeconds(original) }
                }
            }
        } finally {
            TestAuthSeed.clearAccounts(context)
            audio.forEach { it.delete() }
        }
        check(failures.isEmpty()) { "Failed transitions: $failures" }
        Log.i("YmlTransition", "COMPLETE ${cases.size}")
    }

    private data class Point(val id: String?, val position: Long, val playing: Boolean, val volume: Float)
    // The positions of the two AudioTracks can be published on different ticks. Measure both
    // displacements over each uninterrupted period of concurrent playback, not per-tick coincidences.
    private class Overlap {
        private var start = 0L
        private var first = emptyList<Long>()
        var best = listOf(0L, 0L, 0L)
            private set
        val duration get() = best.min()
        fun observe(now: Long, points: List<Point>) {
            if (points.isEmpty()) {
                first = emptyList()
                return
            }
            if (first.isEmpty()) {
                first = points.map { it.position }
                start = now
            }
            val offsets = listOf(now - start, points[0].position - first[0], points[1].position - first[1])
            if (offsets.min() > duration) best = offsets
        }
    }

    private fun sample() = main {
        players.map { Point(it.currentMediaItem?.mediaId, it.currentPosition, it.isPlaying, it.volume) }
    }

    private fun interruptOverlap(incoming: String) {
        await("both engines playing") { players.all { it.isPlaying && it.volume > 0.01f } }
        val token = "fade" + SystemClock.elapsedRealtime()
        val probe = "io.yml.qa.audioprobe/.ProbeActivity"
        val launch = shell("am start -n $probe --es mode transient --es token $token --ei holdMs 3500")
        check(!launch.contains("Error")) { launch }
        await("both engines paused during overlap", 2_500) {
            !repo.isPlaying.value && players.none { it.isPlaying } &&
                controller.lastStopCause() == com.korenskoy.yandexmusic.data.player.StopCause.FOCUS_TRANSIENT
        }
        val events = shell("logcat -d -s YmlProbe:I")
        check(events.contains("$token GRANTED transient") && !events.contains("$token RELEASED transient"))
        await("only the incoming track resumes", 7_000) {
            players.count { it.isPlaying } == 1 && players.any {
                it.currentMediaItem?.mediaId == incoming && it.isPlaying && it.currentPosition > 600 && it.volume > 0.5f
            }
        }
        check(shell("logcat -d -s YmlProbe:I").contains("$token RELEASED transient"))
    }

    private fun muteBeforeEndDelivery(ids: List<String>) {
        // PlayerRepository updates isPlaying just before offering STATE_ENDED. Intercept that
        // main-thread turn deterministically instead of racing it with a hardware volume event.
        var captured = false
        val observer = main {
            CoroutineScope(Dispatchers.Main.immediate).launch {
                repo.isPlaying.first { !it }
                val player = repo.activePlayerState.value
                if (player.playbackState == Player.STATE_ENDED && player.playWhenReady) {
                    controller.onMediaMute(true)
                    captured = true
                }
            }
        }
        try {
            await("natural end intercepted", 15_000) { captured }
            Thread.sleep(450)
            main {
                check(players.none { it.isPlaying || it.playWhenReady })
                check(controller.currentTrack.value?.idString == ids.first())
                controller.onMediaMute(false)
                controller.onMediaMute(false)
            }
            await("second track sounding after unmute", 5_000) {
                players.singleOrNull { it.isPlaying }?.let {
                    it.currentMediaItem?.mediaId == ids[1] && it.currentPosition > 350L
                } == true
            }
        } finally {
            main {
                observer.cancel()
                controller.onMediaMute(false)
            }
        }
    }

    private fun toggleAtNaturalEnd(ids: List<String>, name: String) {
        val broadcast = name == "widgetBroadcast"
        // The widget was showing Pause when the old player reached its natural end.
        var sent = false
        var accepted = false
        val observer = main {
            CoroutineScope(Dispatchers.Main.immediate).launch {
                repo.isPlaying.first { !it }
                val player = repo.activePlayerState.value
                if (player.playbackState != Player.STATE_ENDED || !player.playWhenReady) return@launch
                sent = true
                val key = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                if (broadcast) {
                    context.sendBroadcast(mediaButtonIntent(context, key))
                } else {
                    accepted = AppPresence.mediaButtonHandler?.invoke(key) == true
                }
            }
        }
        try {
            await("end while playing", 15_000) { sent }
            val pause = context.getString(R.string.journal_key_pause)
            val play = context.getString(R.string.journal_key_play)
            fun decisions() = journal.state.value.events
                .filter { it.kind == PlaybackJournal.Kind.MEDIA_KEY }
                .mapNotNull { it.detail?.substringBefore(" · ") }
                .filter { it == pause || it == play }
            await("button recorded by service", 5_000) { decisions().isNotEmpty() }
            Thread.sleep(800)
            main {
                val keys = decisions()
                val paused = keys.singleOrNull() == pause
                val active = repo.activePlayerState.value
                // A stopped, cleared standby player can retain playWhenReady without a media item.
                val stillActive = players.any { it.isPlaying || (it.mediaItemCount > 0 && it.playWhenReady) } ||
                    active.playWhenReady || controller.isStarting.value || repo.isPlaying.value
                val slots = players.map { "${it.playbackState}/${it.mediaItemCount}/${it.playWhenReady}/${it.isPlaying}" }
                val index = ids.indexOf(controller.currentTrack.value?.idString)
                Log.i("YmlTransition", "widget broadcast=$broadcast accepted=$accepted keys=${keys.size} " +
                    "pause=$paused active=$stillActive index=$index slots=$slots starting=${controller.isStarting.value}")
                check((broadcast || accepted) && paused && !stillActive) { "Pause did not survive track end" }
            }
            main {
                when (name) {
                    "widgetEnableRepeat" -> controller.setRepeatMode(RepeatMode.ONE)
                    "widgetDisableRepeat" -> controller.setRepeatMode(RepeatMode.OFF)
                    else -> Unit
                }
            }
            val resumeId = if (name == "widgetRepeat" || name == "widgetEnableRepeat") ids.first() else ids[1]
            context.sendBroadcast(mediaButtonIntent(context, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
            await("explicit resume starts the expected track", 5_000) {
                players.singleOrNull { it.isPlaying }?.let {
                    it.currentMediaItem?.mediaId == resumeId && it.currentPosition > 350L
                } == true
            }
        } finally {
            main { observer.cancel() }
        }
    }

    private fun measure(audio: List<File>, name: String, fade: Int) {
        val ids = (1..3).map { "local_probe_${name}_$it" }
        val queue = ids.mapIndexed { index, id -> TrackDetailsDto(
            id = JsonPrimitive(id), title = id, durationMs = 10_000L, localUri = Uri.fromFile(audio[index]).toString()
        ) }
        runBlocking { settings.setCrossfadeSeconds(fade) }
        await("crossfade setting") { field<Long>(repo, "crossfadeDurationMs") == fade * 1000L }
        main {
            losses = 0
            suppressions = 0
            journal.clear()
            controller.playTrack(ids.first(), queue, PlaylistSource.DEVICE, respectShufflePin = false)
            val repeat = name == "widgetRepeat" || name == "widgetDisableRepeat"
            controller.setRepeatMode(if (repeat) RepeatMode.ONE else RepeatMode.OFF)
            if (name == "timer") controller.setSleepAtEndOfTrack()
        }
        await("first render") { players.any { it.isPlaying && it.currentMediaItem?.mediaId == ids.first() && it.currentPosition > 250 } }
        if (name == "interrupt") return interruptOverlap(ids[1])
        if (name == "mute") return muteBeforeEndDelivery(ids)
        if (name.startsWith("widget")) return toggleAtNaturalEnd(ids, name)
        var previous = sample()
        val seen = linkedSetOf<Int>()
        val stamp = SystemClock.elapsedRealtime()
        val until = stamp + 30_000L
        val overlaps = List(2) { Overlap() }
        var sampleFocus = "none"
        var manualPaused = false
        var maxGap = 0L
        var lastSound = stamp
        while (SystemClock.elapsedRealtime() < until) {
            Thread.sleep(60L)
            val points = sample()
            val now = SystemClock.elapsedRealtime()
            val moving = points.indices.filter {
                val p = points[it]
                p.playing && previous[it].id == p.id && p.position > previous[it].position && p.volume > 0.001f
            }
            moving.forEach { seen.add(ids.indexOf(points[it].id)) }
            if (moving.isNotEmpty()) {
                maxGap = maxOf(maxGap, now - lastSound)
                lastSound = now
            }
            val active = points.filter { it.playing && it.volume > 0.001f }.sortedBy { ids.indexOf(it.id) }
            overlaps.forEachIndexed { index, window ->
                val pair = active.size == 2 && active[0].id == ids[index] && active[1].id == ids[index + 1]
                window.observe(now, if (pair) active else emptyList())
            }
            if (sampleFocus == "none" && points.any { it.id == ids[1] && it.playing && it.position >= 300 }) {
                // Capture only counts for our own package, never the platform dump or controller names.
                val stack = shell("dumpsys audio").substringAfter("Audio Focus stack entries", "")
                    .substringBefore("External focus policy").substringBefore("Audio Focus policy")
                    .lineSequence().take(12).filter { it.contains(context.packageName) && it.contains("client") }.toList()
                sampleFocus = "stackRows=${stack.size}"
            }
            if (name == "manual" && points.any { it.id == ids[1] && it.playing && it.position >= 600 }) {
                main { controller.pause() }
                manualPaused = true
                Thread.sleep(3_500L)
                break
            }
            if (name == "timer" && main { !repo.isPlaying.value && !controller.isStarting.value }) {
                Thread.sleep(900)
                break
            }
            if (points.any { it.playing && it.id == ids.last() && it.position > fade * 1000L + 1_000L }) break
            previous = points
        }
        val final = sample()
        val events = journal.state.value.events
        val focus = events.filter { it.kind == PlaybackJournal.Kind.FOCUS }.map { it.detail.orEmpty().substringBefore(' ').take(22) }
        val lost = main { losses }
        val suppressed = main { suppressions }
        val overlapMs = overlaps.map { it.duration }
        Log.i("YmlTransition", "$name seen=$seen overlapMs=$overlapMs clocks=${overlaps.map { it.best }} maxGapMs=$maxGap " +
            "final=${final.map { if(it.playing) ids.indexOf(it.id) else -1 }} $sampleFocus losses=$lost suppression=$suppressed focus=$focus")
        when (name) {
            "manual" -> check(manualPaused && final.none { it.playing } && !repo.isPlaying.value && controller.currentTrack.value?.idString == ids[1])
            "timer" -> check(seen.toList() == listOf(0) && final.none { it.playing } && !repo.isPlaying.value &&
                controller.currentTrack.value?.idString == ids[0] && controller.sleepTimer.value == null)
            else -> {
                check(seen.toList() == listOf(0, 1, 2)) { "missing rendered transition" }
                check(final.count { it.playing } == 1 && final.any { it.id == ids.last() && it.playing && it.position > fade * 1000L + 1_000L })
                if (fade == 0) check(overlapMs.all { it == 0L })
                else check(overlapMs.all { it in 2_000L..3_800L }) { "missing concurrent fade" }
                check(lost == 0 && suppressed == 0) { "unexpected audio focus interruption" }
            }
        }
    }
}
