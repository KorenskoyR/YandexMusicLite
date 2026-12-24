package com.korenskoy.yandexmusic.data.player

import android.app.Application
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.os.Build
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * Regression suite for Android 8.1+ RemoteServiceException (startForegroundService() did not then call startForeground())
 * and hardware media button routing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.O_MR1, 35], application = Application::class)
class MusicServiceForegroundAndMediaButtonTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        AppPresence.playerServiceRunning = false
        AppPresence.playerServiceInForeground = false
        AppPresence.foregroundPromiseActive = false
        AppPresence.mediaButtonHandler = null
        shadowOf(app).clearStartedServices()
    }

    @After
    fun tearDown() {
        AppPresence.playerServiceRunning = false
        AppPresence.playerServiceInForeground = false
        AppPresence.foregroundPromiseActive = false
        AppPresence.mediaButtonHandler = null
        shadowOf(app).clearStartedServices()
    }

    @Test
    fun appMediaButtonReceiverMarksExtraStartedForegroundOnColdPlay() {
        val receiver = AppMediaButtonReceiver()
        val intent = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
            Intent.EXTRA_KEY_EVENT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY)
        )

        receiver.onReceive(app, intent)

        val started = shadowOf(app).nextStartedService
        assertNotNull("Cold PLAY button must start MusicService in foreground", started)
        assertEquals(MusicService::class.java.name, started.component?.className)
        assertTrue(
            "MusicService must receive EXTRA_STARTED_FOREGROUND so it calls startForeground synchronously",
            started.getBooleanExtra(MusicService.EXTRA_STARTED_FOREGROUND, false)
        )
    }

    @Test
    fun heldPlayDoesNotScheduleAnotherForegroundStart() {
        val receiver = AppMediaButtonReceiver()
        for (repeat in 0..2) {
            val key = KeyEvent(100L, 100L + repeat * 200L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY, repeat)
            receiver.onReceive(app, Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, key))
        }
        assertNotNull(shadowOf(app).nextStartedService)
        assertNull("Held PLAY must not start another service", shadowOf(app).nextStartedService)
    }

    @Test
    fun repeatPlayDuringPreparationUsesTheRunningServiceWithoutAnotherForegroundRequest() {
        AppPresence.playerServiceRunning = true
        AppPresence.foregroundPromiseActive = true
        var handled = 0
        AppPresence.mediaButtonHandler = { handled++; true }
        val key = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY)
        AppMediaButtonReceiver().onReceive(app, Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, key))
        assertEquals(1, handled)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun appMediaButtonReceiverDoesNotWakeStoppedServiceOnActionUpOrPause() {
        val receiver = AppMediaButtonReceiver()
        receiver.onReceive(
            app,
            Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
                Intent.EXTRA_KEY_EVENT,
                KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY)
            )
        )
        receiver.onReceive(
            app,
            Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
                Intent.EXTRA_KEY_EVENT,
                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)
            )
        )

        assertNull("Stopped service must not be started by ACTION_UP or PAUSE", shadowOf(app).nextStartedService)
    }

    @Test
    fun appMediaButtonReceiverForwardsPauseAndNextWhenServiceIsRunning() {
        AppPresence.playerServiceRunning = true
        AppPresence.playerServiceInForeground = true
        val receiver = AppMediaButtonReceiver()
        receiver.onReceive(
            app,
            Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
                Intent.EXTRA_KEY_EVENT,
                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT)
            )
        )

        val forwarded = shadowOf(app).nextStartedService
        assertNotNull("Running foreground service must receive NEXT key", forwarded)
        assertFalse(forwarded.getBooleanExtra(MusicService.EXTRA_STARTED_FOREGROUND, false))
    }

    @Test
    fun appMediaButtonReceiverPromotesOrDispatchesInProcessWhenServiceLeftForeground() {
        AppPresence.playerServiceRunning = true
        AppPresence.playerServiceInForeground = false
        var handledCode: Int? = null
        AppPresence.mediaButtonHandler = { code -> handledCode = code; true }
        val receiver = AppMediaButtonReceiver()
        receiver.onReceive(
            app,
            Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
                Intent.EXTRA_KEY_EVENT,
                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)
            )
        )
        assertEquals(KeyEvent.KEYCODE_MEDIA_PAUSE, handledCode)
        assertNull("In-process PAUSE must not call startService/startForegroundService", shadowOf(app).nextStartedService)

        AppPresence.mediaButtonHandler = null
        receiver.onReceive(
            app,
            Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
                Intent.EXTRA_KEY_EVENT,
                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY)
            )
        )
        val promoted = shadowOf(app).nextStartedService
        assertNotNull(promoted)
        assertTrue(promoted.getBooleanExtra(MusicService.EXTRA_STARTED_FOREGROUND, false))
    }

    @Test
    fun appMediaButtonReceiverFallsBackInProcessWhenServiceStartBlocked() {
        AppPresence.playerServiceRunning = true
        AppPresence.playerServiceInForeground = false
        var handledCode: Int? = null
        AppPresence.mediaButtonHandler = { code -> handledCode = code; true }
        val blockingContext = object : ContextWrapper(app) {
            override fun startForegroundService(service: Intent?): ComponentName? {
                throw IllegalStateException("ForegroundServiceStartNotAllowedException")
            }

            override fun startService(service: Intent?): ComponentName? {
                throw IllegalStateException("BackgroundServiceStartNotAllowedException")
            }
        }
        val receiver = AppMediaButtonReceiver()
        receiver.onReceive(
            blockingContext,
            Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
                Intent.EXTRA_KEY_EVENT,
                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            )
        )
        assertEquals(
            "In-process handler must still receive PLAY_PAUSE when FGS promotion is blocked",
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            handledCode
        )

        handledCode = null
        AppPresence.playerServiceInForeground = true
        receiver.onReceive(
            blockingContext,
            Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
                Intent.EXTRA_KEY_EVENT,
                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY)
            )
        )
        assertEquals(
            "In-process handler must still receive PLAY when startService races with backgrounding",
            KeyEvent.KEYCODE_MEDIA_PLAY,
            handledCode
        )
    }

    @Test
    fun previousStartCannotDemoteNewForegroundOrMedia3Playback() {
        assertTrue(ForegroundPromiseRules.ownsWatch(startId = 4, latestStartId = 4, promiseActive = true))
        assertFalse(ForegroundPromiseRules.ownsWatch(startId = 4, latestStartId = 5, promiseActive = true))
        assertFalse(ForegroundPromiseRules.ownsWatch(startId = 5, latestStartId = 5, promiseActive = false))
    }

    @Test
    fun foregroundPromiseRulesPromoteSynchronouslyAndRespectIsStarting() {
        assertTrue(
            "Intent from startForegroundService must trigger immediate startForeground()",
            ForegroundPromiseRules.shouldPromoteImmediately(
                fromFgsExtra = true,
                sdkInt = Build.VERSION_CODES.O_MR1,
                isDownWakeKey = true,
                isPlaybackOngoing = false,
                promiseActive = false
            )
        )
        assertTrue(
            "Cold ACTION_DOWN wake key on API 26+ must promote synchronously even without extra",
            ForegroundPromiseRules.shouldPromoteImmediately(
                fromFgsExtra = false,
                sdkInt = Build.VERSION_CODES.O,
                isDownWakeKey = true,
                isPlaybackOngoing = false,
                promiseActive = false
            )
        )
        assertFalse(
            "Repeated promote is skipped when promise is already active and not triggered via new startForegroundService",
            ForegroundPromiseRules.shouldPromoteImmediately(
                fromFgsExtra = false,
                sdkInt = Build.VERSION_CODES.O_MR1,
                isDownWakeKey = false,
                isPlaybackOngoing = false,
                promiseActive = true
            )
        )
        assertTrue(
            "Promise watcher must keep waiting while track stream URL is still resolving (isStarting=true)",
            ForegroundPromiseRules.shouldKeepWaiting(resumptionPending = false, isPlaying = false, isStarting = true)
        )
        assertFalse(
            "Promise watcher must exit when nothing is pending, starting, or playing",
            ForegroundPromiseRules.shouldKeepWaiting(resumptionPending = false, isPlaying = false, isStarting = false)
        )
        assertFalse(
            "Player has not taken over yet while still starting",
            ForegroundPromiseRules.hasPlayerTakenOver(isPlaybackOngoing = true, isStarting = true)
        )
        assertTrue(
            "Player took over once playback is ongoing and starting finished",
            ForegroundPromiseRules.hasPlayerTakenOver(isPlaybackOngoing = true, isStarting = false)
        )
    }

    @Test
    fun coldResumptionDoesNotImmediatelyCancelPromiseBeforeMedia3Runs() {
        assertTrue(
            "Cold start from startForegroundService must promote synchronously",
            ForegroundPromiseRules.shouldPromoteImmediately(
                fromFgsExtra = true,
                sdkInt = Build.VERSION_CODES.O_MR1,
                isDownWakeKey = true,
                isPlaybackOngoing = false,
                promiseActive = false
            )
        )
        assertTrue(
            "Once Media3 marks resumptionPending=true, watcher keeps service alive",
            ForegroundPromiseRules.shouldKeepWaiting(resumptionPending = true, isPlaying = false, isStarting = false)
        )

        val serviceFile = File("src/main/java/com/korenskoy/yandexmusic/data/player/MusicService.kt")
            .takeIf { it.exists() }
            ?: File("app/src/main/java/com/korenskoy/yandexmusic/data/player/MusicService.kt")
        val source = serviceFile.readText()
        val onStartBody = source.substringAfter("override fun onStartCommand(").substringBefore("override fun onTaskRemoved(")
        val superIdx = onStartBody.indexOf("super.onStartCommand(if (handledLocally) null else intent, flags, startId)")
        val promiseIdx = onStartBody.indexOf("keepTheForegroundPromise(")
        assertTrue("Publish before Media3 can start restoration", promiseIdx in 0 until superIdx)
        assertTrue("Publish before the local handler can touch storage", promiseIdx in 0 until onStartBody.indexOf("handleMediaKeyEvent("))
        assertTrue(
            "The guarded timeout should stop only the start that scheduled it",
            source.contains("stopSelfResult(startId)") && source.contains("promiseWatchHandler.postDelayed")
        )
    }

    @Test
    fun idleForegroundStateAndBackgroundStartPendingRaceAreGuarded() {
        val serviceFile = File("src/main/java/com/korenskoy/yandexmusic/data/player/MusicService.kt")
            .takeIf { it.exists() }
            ?: File("app/src/main/java/com/korenskoy/yandexmusic/data/player/MusicService.kt")
        val source = serviceFile.readText()

        val enterIdleBody = source.substringAfter("private fun enterBackgroundIdleState()").substringBefore("private fun stopAfterRejectedBackgroundStart()")
        val ongoingIdx = enterIdleBody.indexOf("if (isPlaybackOngoing)")
        val removeCallbacksIdx = enterIdleBody.indexOf("promiseWatchHandler.removeCallbacksAndMessages(null)")
        assertTrue("enterBackgroundIdleState must remove promise callbacks only after isPlaybackOngoing check", ongoingIdx in 0 until removeCallbacksIdx)
        val onSuccessBody = enterIdleBody.substringAfter(".onSuccess {").substringBefore("}.onFailure")
        assertTrue("enterBackgroundIdleState .onSuccess must clear promiseForegroundActive so IDLE->play is not sticky", onSuccessBody.contains("promiseForegroundActive = false"))

        val stopBody = source.substringAfter("private fun stopAfterRejectedBackgroundStart()").substringBefore("private fun keepTheForegroundPromise(")
        assertTrue("stopAfterRejectedBackgroundStart must check promiseForegroundActive || backgroundIdleActive", stopBody.contains("promiseForegroundActive || backgroundIdleActive"))

        val handleBgBody = source.substringAfter("private fun handleBackgroundStart(").substringBefore("private fun enterBackgroundIdleState()")
        assertTrue("handleBackgroundStart finally must guard backgroundStartPending with Job identity", handleBgBody.contains("backgroundStartJob === coroutineContext[Job]"))

        val onStartBody = source.substringAfter("override fun onStartCommand(").substringBefore("private fun handleBackgroundStart(")
        assertTrue("Leaving IDLE without keepTheForegroundPromise must re-arm watchThePromise", onStartBody.contains("else if (clearedIdle && !isPlaybackOngoing)"))

        val onUpdateBody = source.substringAfter("override fun onUpdateNotification(").substringBefore("override fun onStartCommand(")
        assertTrue("onUpdateNotification must clear promiseForegroundActive once player takes over", onUpdateBody.contains("hasPlayerTakenOver") && onUpdateBody.contains("promiseForegroundActive = false"))
    }
}
