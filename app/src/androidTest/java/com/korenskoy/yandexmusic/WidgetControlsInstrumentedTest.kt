package com.korenskoy.yandexmusic

import android.Manifest
import android.content.ComponentName
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.lifecycle.ViewModelProvider
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.MusicService
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.presentation.main.MainViewModel
import com.korenskoy.yandexmusic.presentation.radio.RadioViewModel
import com.korenskoy.yandexmusic.widget.mediaButtonIntent
import com.korenskoy.yandexmusic.widget.skipIntent
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The widget's buttons send the same broadcasts as this test; they must control playback with the
 * app's screen closed, as on the home screen.
 */
@RunWith(AndroidJUnit4::class)
class WidgetControlsInstrumentedTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private data class State(
        val id: String?,
        val playing: Boolean,
        val playWhenReady: Boolean,
        val position: Long,
        val buffered: Long,
        val errorCode: Int?
    )

    private fun state(controller: MediaController): State {
        lateinit var result: State
        instrumentation.runOnMainSync {
            result = State(
                controller.currentMediaItem?.mediaId, controller.isPlaying, controller.playWhenReady,
                controller.currentPosition, controller.bufferedPosition, controller.playerError?.errorCode
            )
        }
        return result
    }

    private fun waitUntil(
        controller: MediaController,
        phase: String,
        timeoutMs: Long = 30_000,
        condition: (State) -> Boolean
    ): State {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val current = state(controller)
            if (condition(current)) return current
            if (SystemClock.elapsedRealtime() >= deadline) {
                throw AssertionError(
                    "Timeout: $phase, playing=${current.playing}, ready=${current.playWhenReady}, " +
                        "position=${current.position}, buffered=${current.buffered}, error=${current.errorCode}"
                )
            }
            Thread.sleep(100)
        }
    }

    @Test
    fun widgetButtonsControlLocalQueueWithoutNetworkDependency() {
        val file = File.createTempFile("widget", ".wav", context.cacheDir)
        try {
            writeLabTone(file, 120)
            val queue = (1..2).map {
                TrackDetailsDto(
                    id = JsonPrimitive("local_widget_$it"), title = "Widget $it",
                    durationMs = 120_000L, localUri = Uri.fromFile(file).toString()
                )
            }
            exercise("local", queue.first().idString, { it == queue.last().idString }) { activity ->
                ViewModelProvider(activity)[MainViewModel::class.java]
                    .playTrack(queue.first().idString, queue, PlaylistSource.DEVICE)
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun widgetButtonsPauseResumeAndSkip() {
        exercise("radio", "radio_record", { it.startsWith("radio_") && it != "radio_record" }) { activity ->
            val radio = ViewModelProvider(activity)[RadioViewModel::class.java]
            radio.play(radio.stations.value.first { it.id == "record" })
        }
    }

    private fun exercise(
        source: String,
        startId: String,
        isNext: (String) -> Boolean,
        start: (MainActivity) -> Unit
    ) {
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        TestAuthSeed.seedVerifiedPlusAccount(context)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val requested = SystemClock.elapsedRealtime()
                scenario.onActivity { start(it) }
                val token = SessionToken(context, ComponentName(context, MusicService::class.java))
                val future = MediaController.Builder(context, token).buildAsync()
                try {
                    val controller = future.get(10, TimeUnit.SECONDS)
                    try {
                        val first = waitUntil(controller, "$source source unavailable before widget input") {
                            it.id == startId && it.playing
                        }
                        val readyMs = SystemClock.elapsedRealtime() - requested
                        Log.i("YmlWidget", "$source readyMs=$readyMs bufferedMs=${first.buffered}")
                        waitUntil(controller, "$source position did not advance before widget input", 10_000) {
                            it.id == startId && it.playing && it.position > first.position
                        }
                        Log.i("YmlWidget", "$source advancingMs=${SystemClock.elapsedRealtime() - requested}")
                        scenario.close() // the widget is used from the home screen
                        checkControls(controller, source, startId, isNext)
                    } finally {
                        instrumentation.runOnMainSync { controller.pause() }
                    }
                } finally {
                    instrumentation.runOnMainSync { MediaController.releaseFuture(future) }
                }
            }
        } finally {
            TestAuthSeed.clearAccounts(context)
        }
    }

    private fun checkControls(
        controller: MediaController,
        source: String,
        startId: String,
        isNext: (String) -> Boolean
    ) {
        context.sendBroadcast(mediaButtonIntent(context, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        waitUntil(controller, "$source widget pauses", 10_000) {
            it.id == startId && !it.playing && !it.playWhenReady
        }
        Thread.sleep(250) // clear MediaButtonRules.DEBOUNCE_MS (180 ms) before sending the same key again
        context.sendBroadcast(mediaButtonIntent(context, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        waitUntil(controller, "$source widget resumes") { it.id == startId && it.playing }
        context.sendBroadcast(skipIntent(context, next = true))
        waitUntil(controller, "$source widget skips") { it.id != null && isNext(it.id) && it.playing }
    }
}
