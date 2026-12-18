package com.korenskoy.yandexmusic.data.start

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.MainActivity
import com.korenskoy.yandexmusic.data.player.AppPresence
import com.korenskoy.yandexmusic.data.player.MusicService
import com.korenskoy.yandexmusic.domain.model.StartMusic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35, 36], application = Application::class)
class StartBackgroundCoordinatorTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    private class FakeGateway : StartBackgroundCoordinator.Gateway {
        var authorized = true
        var plusBlocked = false
        var hasTrack = true
        var playing = false
        var activeTrackWave = false
        var startMusicMode = StartMusic.CONTINUE
        var restoreGate: CompletableDeferred<Unit> = CompletableDeferred(Unit)
        var restoredAwaited = false
        var idlePrepared = 0
        var playCalls = 0
        var waveCalls = 0
        val logs = mutableListOf<String>()

        override fun isAuthorized(): Boolean = authorized
        override fun isPlusBlocked(): Boolean = plusBlocked
        override suspend fun awaitRestoredSession() {
            restoreGate.await()
            restoredAwaited = true
        }
        override fun hasCurrentTrack(): Boolean = hasTrack
        override fun isPlaying(): Boolean = playing
        override fun isActiveTrackWave(): Boolean = activeTrackWave
        override suspend fun startMusic(): StartMusic = startMusicMode
        override suspend fun prepareIdleSession() { idlePrepared++ }
        override fun play() { playCalls++ }
        override fun playMyVibe() { waveCalls++ }
        override fun recordAutostart(detail: String) { logs += detail }
    }

    @Before
    fun setUp() {
        AppPresence.visibleActivities = 0
        AppPresence.playerServiceRunning = false
        AppPresence.playerServiceInForeground = false
        AppPresence.foregroundPromiseActive = false
    }

    @After
    fun tearDown() {
        AppPresence.visibleActivities = 0
        AppPresence.playerServiceRunning = false
        AppPresence.playerServiceInForeground = false
        AppPresence.foregroundPromiseActive = false
    }

    @Test
    fun unauthorizedOrNoPlusStopsServiceAndLogsWithoutPlaying() = runBlocking {
        val gw = FakeGateway().apply { authorized = false }
        val coord = StartBackgroundCoordinator(gw, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        var stopped = 0
        var idle = 0

        assertEquals(
            StartBackgroundCoordinator.Outcome.UNAUTHORIZED,
            coord.execute(BackgroundStartMode.PLAY_CONTINUE, "sig", { idle++ }, { stopped++ })
        )
        assertEquals(1, stopped)
        assertEquals(0, idle)
        assertEquals(0, gw.playCalls)
        assertTrue(gw.logs.last().contains("unauthorized", ignoreCase = true))

        gw.authorized = true
        gw.plusBlocked = true
        assertEquals(
            StartBackgroundCoordinator.Outcome.NO_PLUS,
            coord.execute(BackgroundStartMode.IDLE, "sig", { idle++ }, { stopped++ })
        )
        assertEquals(2, stopped)
        assertEquals(0, idle)
        assertTrue(gw.logs.last().contains("plus", ignoreCase = true))
    }

    @Test
    fun waitsForRestoredSessionAndDispatchesAllFourModes() = runBlocking {
        val gw = FakeGateway()
        gw.restoreGate = CompletableDeferred()
        val coord = StartBackgroundCoordinator(gw, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))

        val deferred = async(Dispatchers.Unconfined) {
            coord.execute(BackgroundStartMode.IDLE, "s1", {}, {})
        }
        assertFalse(gw.restoredAwaited)
        assertEquals(0, gw.idlePrepared)
        gw.restoreGate.complete(Unit)
        assertEquals(StartBackgroundCoordinator.Outcome.IDLE_READY, deferred.await())
        assertTrue(gw.restoredAwaited)
        assertEquals(1, gw.idlePrepared)

        // PLAY_CONTINUE with track -> play()
        gw.hasTrack = true
        assertEquals(StartBackgroundCoordinator.Outcome.STARTED_PLAY, coord.execute(BackgroundStartMode.PLAY_CONTINUE, "s2", {}, {}))
        assertEquals(1, gw.playCalls)

        // PLAY_CONTINUE without track -> playMyVibe()
        gw.hasTrack = false
        assertEquals(StartBackgroundCoordinator.Outcome.STARTED_WAVE, coord.execute(BackgroundStartMode.PLAY_CONTINUE, "s3", {}, {}))
        assertEquals(1, gw.waveCalls)

        // PLAY_WAVE -> always playMyVibe()
        gw.hasTrack = true
        assertEquals(StartBackgroundCoordinator.Outcome.STARTED_WAVE, coord.execute(BackgroundStartMode.PLAY_WAVE, "s4", {}, {}))
        assertEquals(2, gw.waveCalls)

        // PLAY_FROM_SETTINGS: CONTINUE -> play()
        gw.startMusicMode = StartMusic.CONTINUE
        assertEquals(StartBackgroundCoordinator.Outcome.STARTED_PLAY, coord.execute(BackgroundStartMode.PLAY_FROM_SETTINGS, "s5", {}, {}))
        assertEquals(2, gw.playCalls)

        // PLAY_FROM_SETTINGS: WAVE without active track wave -> playMyVibe()
        gw.startMusicMode = StartMusic.WAVE
        gw.activeTrackWave = false
        assertEquals(StartBackgroundCoordinator.Outcome.STARTED_WAVE, coord.execute(BackgroundStartMode.PLAY_FROM_SETTINGS, "s6", {}, {}))
        assertEquals(3, gw.waveCalls)

        // PLAY_FROM_SETTINGS: WAVE with active track wave -> play() preserves waveSeed
        gw.startMusicMode = StartMusic.WAVE
        gw.activeTrackWave = true
        assertEquals(StartBackgroundCoordinator.Outcome.STARTED_PLAY, coord.execute(BackgroundStartMode.PLAY_FROM_SETTINGS, "s7", {}, {}))
        assertEquals(3, gw.playCalls)

        // PLAY_FROM_SETTINGS while already playing -> skips without switching tracks
        gw.playing = true
        gw.activeTrackWave = false
        gw.startMusicMode = StartMusic.WAVE
        assertEquals(StartBackgroundCoordinator.Outcome.ALREADY_PLAYING, coord.execute(BackgroundStartMode.PLAY_FROM_SETTINGS, "s8", {}, {}))
        assertEquals(3, gw.playCalls)
        assertEquals(3, gw.waveCalls)
        gw.playing = false
    }

    @Test
    fun requestSetsForegroundExtraAndHandlesFallbackChain() {
        val gw = FakeGateway()
        val coord = StartBackgroundCoordinator(gw, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))

        var startedFgsIntent: Intent? = null
        val ok = coord.requestWith(
            context = app,
            mode = BackgroundStartMode.PLAY_CONTINUE,
            signal = "BOOT",
            launcher = StartBackgroundCoordinator.Launcher(
                startForegroundService = { _, i -> startedFgsIntent = i }
            )
        )
        assertEquals(StartBackgroundCoordinator.RequestResult.STARTED_FOREGROUND, ok)
        assertNotNull(startedFgsIntent)
        assertTrue(startedFgsIntent!!.getBooleanExtra(MusicService.EXTRA_STARTED_FOREGROUND, false))
        assertEquals(BackgroundStartMode.PLAY_CONTINUE.name, startedFgsIntent!!.getStringExtra(MusicService.EXTRA_BG_MODE))

        // FGS blocked + service running -> in-process fallback
        AppPresence.playerServiceRunning = true
        val inProc = coord.requestWith(
            context = app,
            mode = BackgroundStartMode.PLAY_CONTINUE,
            signal = "SIG_1",
            launcher = StartBackgroundCoordinator.Launcher(
                startForegroundService = { _, _ -> throw IllegalStateException("ForegroundServiceStartNotAllowedException") }
            )
        )
        assertEquals(StartBackgroundCoordinator.RequestResult.FALLBACK_IN_PROCESS, inProc)
        assertEquals(1, gw.playCalls)

        // FGS blocked + service stopped + overlay allowed -> MainActivity minimized
        AppPresence.playerServiceRunning = false
        var launchedActivity: Intent? = null
        val act = coord.requestWith(
            context = app,
            mode = BackgroundStartMode.IDLE,
            signal = "SIG_2",
            launcher = StartBackgroundCoordinator.Launcher(
                canDrawOverlay = { true },
                startForegroundService = { _, _ -> throw IllegalStateException("ForegroundServiceStartNotAllowedException") },
                launchActivity = { _, i -> launchedActivity = i }
            )
        )
        assertEquals(StartBackgroundCoordinator.RequestResult.FALLBACK_ACTIVITY, act)
        assertEquals(MainActivity::class.java.name, launchedActivity?.component?.className)
        assertTrue(launchedActivity?.getBooleanExtra(MainActivity.EXTRA_START_MINIMIZED, false) == true)
        assertEquals(BackgroundStartMode.IDLE.name, launchedActivity?.getStringExtra(MusicService.EXTRA_BG_MODE))

        // FGS blocked + service stopped + no overlay -> notification fallback (must NOT minimize on tap)
        var notifiedIntent: Intent? = null
        val notif = coord.requestWith(
            context = app,
            mode = BackgroundStartMode.PLAY_WAVE,
            signal = "SIG_3",
            launcher = StartBackgroundCoordinator.Launcher(
                canDrawOverlay = { false },
                startForegroundService = { _, _ -> throw IllegalStateException("ForegroundServiceStartNotAllowedException") },
                notifyToOpen = { _, i -> notifiedIntent = i }
            )
        )
        assertEquals(StartBackgroundCoordinator.RequestResult.FALLBACK_NOTIFICATION, notif)
        assertNotNull(notifiedIntent)
        assertFalse(
            "Fallback notification says tap to open, so it must not pass EXTRA_START_MINIMIZED=true",
            notifiedIntent!!.getBooleanExtra(MainActivity.EXTRA_START_MINIMIZED, false)
        )

        // allowActivityFallback = false prevents looping back to MainActivity
        var notifiedNoLoop = false
        val noLoop = coord.requestWith(
            context = app,
            mode = BackgroundStartMode.IDLE,
            signal = "SIG_4",
            allowActivityFallback = false,
            launcher = StartBackgroundCoordinator.Launcher(
                canDrawOverlay = { true },
                startForegroundService = { _, _ -> throw IllegalStateException("ForegroundServiceStartNotAllowedException") },
                notifyToOpen = { _, _ -> notifiedNoLoop = true }
            )
        )
        assertEquals(StartBackgroundCoordinator.RequestResult.FALLBACK_NOTIFICATION, noLoop)
        assertTrue(notifiedNoLoop)
    }
}
