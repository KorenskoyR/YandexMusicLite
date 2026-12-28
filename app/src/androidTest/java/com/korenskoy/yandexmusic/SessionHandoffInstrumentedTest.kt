package com.korenskoy.yandexmusic

import android.content.ComponentName
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.session.MediaBrowser
import androidx.media3.session.SessionToken
import java.util.concurrent.TimeUnit
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.Player
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.PlaybackController
import com.korenskoy.yandexmusic.data.player.MusicService
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.domain.model.RepeatMode
import com.korenskoy.yandexmusic.domain.repository.PlayerRepository
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import com.korenskoy.yandexmusic.presentation.main.MainViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.FutureTask

/** Compare a persistent Media3 browser with the platform session. This does not observe the host UI. */
@RunWith(AndroidJUnit4::class)
class SessionHandoffInstrumentedTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private lateinit var controller: PlaybackController
    private lateinit var repo: PlayerRepository
    private lateinit var settings: SettingsRepository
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

    private fun platformController(): MediaController {
        if (android.os.Build.VERSION.SDK_INT <= 30) return notificationController(context)
        val automation = inst.uiAutomation
        automation.adoptShellPermissionIdentity("android.permission.MEDIA_CONTENT_CONTROL")
        try {
            val sessions = checkNotNull(context.getSystemService(MediaSessionManager::class.java))
            return sessions.getActiveSessions(null).single { it.packageName == context.packageName }
        } finally {
            automation.dropShellPermissionIdentity()
        }
    }

    @Test fun sessionAcrossTracks() {
        val args = InstrumentationRegistry.getArguments()
        org.junit.Assume.assumeTrue(args.getString("ymlLab") == "disposable" && args.containsKey("handoff"))
        check(shell("getprop ro.boot.qemu") == "1" || shell("getprop ro.kernel.qemu") == "1")
        val count = requireNotNull(args.getString("handoff")?.toIntOrNull()).also { require(it in 1..20) }
        val file = File.createTempFile("handoff", ".wav", context.cacheDir)
        writeLabTone(file, 10)
        TestAuthSeed.seedVerifiedPlusAccount(context)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                activity.onActivity {
                    val vm = ViewModelProvider(it)[MainViewModel::class.java]
                    controller = field(vm, "playbackController")
                    repo = field(controller, "playerRepository")
                    settings = field(controller, "settingsRepository")
                }
                await("restore") { controller.isSessionRestored.value }
                val original = runBlocking { settings.crossfadeSeconds.first() }
                try {
                    for (fade in listOf(0, 3)) {
                        runBlocking { settings.setCrossfadeSeconds(fade) }
                        await("fade") { field<Long>(repo, "crossfadeDurationMs") == fade * 1000L }
                        for (manual in listOf(true, false)) {
                            measure(file, fade, manual, count)
                            main { controller.stopAndClear() }
                            Thread.sleep(800)
                        }
                    }
                } finally {
                    main { controller.stopAndClear() }
                    runBlocking { settings.setCrossfadeSeconds(original) }
                }
            }
        } finally {
            TestAuthSeed.clearAccounts(context)
            file.delete()
        }
    }

    private fun measure(file: File, fade: Int, manual: Boolean, count: Int) {
        val tag = "fade=$fade manual=$manual"
        val queue = (0..count + 1).map { index ->
            val id = "local_handoff_$index"
            TrackDetailsDto(id = JsonPrimitive(id), title = id, durationMs = 10_000L, localUri = Uri.fromFile(file).toString())
        }
        main {
            controller.playTrack(queue.first().idString, queue, PlaylistSource.DEVICE, respectShufflePin = false)
            controller.setRepeatMode(RepeatMode.OFF)
        }
        await("initial playback") { repo.isPlaying.value && repo.progress.value > 250 }
        val platform = platformController()
        val token = SessionToken(context, ComponentName(context, MusicService::class.java))
        val browser = main { MediaBrowser.Builder(context, token).buildAsync() }.get(12, TimeUnit.SECONDS)
        val events = mutableListOf<String>()
        val callback = object : MediaController.Callback() {
            override fun onSessionDestroyed() { events.add("destroyed") }
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                events.add("p" + state?.state)
            }
        }
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) { events.add("b$playbackState") }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                events.add("play=$playWhenReady/$reason")
            }
        }
        fun matches(index: Int): Boolean {
            val id = queue[index].idString
            return browser.isConnected && browser.mediaMetadata.title?.toString() == id &&
                platform.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) == id &&
                repo.activePlayerState.value.currentMediaItem?.mediaId == id &&
                repo.activePlayerState.value.currentPosition > 250 && repo.isPlaying.value &&
                browser.isPlaying && platform.playbackState?.state == PlaybackState.STATE_PLAYING
        }
        try {
            await("initial metadata $tag") { matches(0) }
            platform.registerCallback(callback, Handler(Looper.getMainLooper()))
            main { browser.addListener(listener) }
            for (index in 1..count) {
                val start = SystemClock.elapsedRealtime()
                main {
                    events.clear()
                    if (manual && index % 2 == 0) {
                        check(browser.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)) {
                            "Browser lost the next command at $index ($tag)"
                        }
                    }
                    when {
                        !manual -> controller.seekTo(if (fade == 0) 8_500L else 6_000L)
                        index % 2 == 0 -> browser.seekToNextMediaItem()
                        else -> platform.transportControls.skipToNext()
                    }
                }
                if (manual) {
                    // A missed command can otherwise look successful at the natural end of the WAV.
                    await("manual selection $index $tag", 3_000) {
                        controller.currentTrack.value?.idString == queue[index].idString
                    }
                }
                await("handoff $index $tag", if (manual) 4_000 else 12_000) { matches(index) }
                check(platformController().sessionToken == platform.sessionToken)
                val trace = main { events.toList() }
                Log.i("YmlHandoff", "$tag index=$index ms=" + (SystemClock.elapsedRealtime() - start) + " events=$trace")
                check("destroyed" !in trace && "p${PlaybackState.STATE_NONE}" !in trace &&
                    "p${PlaybackState.STATE_STOPPED}" !in trace && "p${PlaybackState.STATE_PAUSED}" !in trace) {
                    "Unexpected platform stop $tag index=$index events=$trace"
                }
            }
        } finally {
            platform.unregisterCallback(callback)
            main { browser.removeListener(listener); browser.release() }
        }
    }
}
