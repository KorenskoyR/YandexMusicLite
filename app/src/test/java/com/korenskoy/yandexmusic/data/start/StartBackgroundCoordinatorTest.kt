package com.korenskoy.yandexmusic.data.start

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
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
import kotlinx.coroutines.flow.MutableSharedFlow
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35, 36], application = Application::class)
class StartBackgroundCoordinatorTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    private class FakeGateway : StartBackgroundCoordinator.Gateway {
        var authorized = true
        var uid = "first"
        val overrides = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var plusBlocked = false
        var revision = 0L
        var refreshCount = 0
        var refreshGate = CompletableDeferred(Unit)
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
        override fun accountUid(): String? = uid.takeIf { authorized }
        override fun notificationOverrides(uid: String) = overrides
        override fun isPlusBlocked(): Boolean = plusBlocked
        override fun playbackRevision(): Long = revision
        override suspend fun refreshPlus() {
            refreshCount++
            refreshGate.await()
        }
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
        assertEquals(0, gw.refreshCount)
        assertTrue(gw.logs.last().contains("unauthorized", ignoreCase = true))

        gw.authorized = true
        gw.plusBlocked = true
        assertEquals(
            StartBackgroundCoordinator.Outcome.NO_PLUS,
            coord.execute(BackgroundStartMode.IDLE, "sig", { idle++ }, { stopped++ })
        )
        assertEquals(2, stopped)
        assertEquals(0, idle)
        assertTrue(gw.logs.last().contains("Плюс не подтверждён"))
    }

    @Test
    fun externalPlaySurvivesPlusRefreshDuringColdRestore() = runBlocking {
        val gw = FakeGateway().apply {
            plusBlocked = true
            restoreGate = CompletableDeferred()
        }
        val coord = StartBackgroundCoordinator(gw, this)
        var stops = 0
        val result = async(Dispatchers.Unconfined) {
            coord.execute(BackgroundStartMode.PLAY_CONTINUE, ACTION_PLAY_BACKGROUND, {}, { stops++ })
        }
        assertEquals(0, gw.playCalls)
        gw.plusBlocked = false
        gw.restoreGate.complete(Unit)
        assertEquals(StartBackgroundCoordinator.Outcome.STARTED_PLAY, result.await())
        assertEquals(0, stops)
        assertEquals(1, gw.playCalls)
        assertEquals(0, gw.refreshCount)
    }

    @Test
    fun stalePlusWaitsForReconnectionAndHonorsPauseOrAccountSwitch() = runBlocking {
        for (superseded in listOf(false, true)) {
            val gw = FakeGateway().apply {
                plusBlocked = true
                refreshGate = CompletableDeferred()
            }
            val coord = StartBackgroundCoordinator(gw, this)
            val result = async(Dispatchers.Unconfined) {
                coord.execute(BackgroundStartMode.PLAY_CONTINUE, ACTION_PLAY_BACKGROUND, {}, { error("unexpected stop") })
            }
            assertEquals(1, gw.refreshCount)
            assertEquals(0, gw.playCalls)
            if (superseded) gw.revision++
            gw.plusBlocked = false
            gw.refreshGate.complete(Unit)
            val expected = if (superseded) StartBackgroundCoordinator.Outcome.SUPERSEDED
            else StartBackgroundCoordinator.Outcome.STARTED_PLAY
            assertEquals(expected, result.await())
            assertEquals(if (superseded) 0 else 1, gw.playCalls)
            assertEquals(0, gw.waveCalls)
        }
    }

    @Test
    fun lateDenialCannotStopTheServiceAfterANewerCommand() = runBlocking {
        val gw = FakeGateway().apply {
            plusBlocked = true
            refreshGate = CompletableDeferred()
        }
        val coord = StartBackgroundCoordinator(gw, this)
        val result = async(Dispatchers.Unconfined) {
            coord.execute(BackgroundStartMode.PLAY_CONTINUE, ACTION_PLAY_BACKGROUND, {}, { error("stale stop") })
        }
        gw.revision++
        gw.refreshGate.complete(Unit)
        assertEquals(StartBackgroundCoordinator.Outcome.SUPERSEDED, result.await())
        assertEquals(0, gw.playCalls)
    }

    @Test
    fun validOfflinePlusNeverWaitsForNetworkAndDeniedRefreshNeverPlays() = runBlocking {
        val gw = FakeGateway()
        val coord = StartBackgroundCoordinator(gw, this)
        var stops = 0
        for (mode in BackgroundStartMode.entries) {
            coord.execute(mode, "offline", {}, { stops++ })
        }
        assertEquals(0, gw.refreshCount)
        assertEquals(0, stops)
        assertEquals(2, gw.playCalls)
        assertEquals(1, gw.waveCalls)
        gw.plusBlocked = true
        for (mode in BackgroundStartMode.entries) {
            val result = coord.execute(mode, "denied", {}, { stops++ })
            assertEquals(StartBackgroundCoordinator.Outcome.NO_PLUS, result)
        }
        assertEquals(BackgroundStartMode.entries.size, stops)
        assertEquals(2, gw.playCalls)
        assertEquals(1, gw.waveCalls)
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

    private fun blockedPlay(coordinator: StartBackgroundCoordinator) {
        val result = coordinator.requestWith(
            context = app,
            mode = BackgroundStartMode.PLAY_CONTINUE,
            signal = ACTION_PLAY_BACKGROUND,
            launcher = StartBackgroundCoordinator.Launcher(
                canDrawOverlay = { false },
                startForegroundService = { _, _ -> throw IllegalStateException("blocked") }
            )
        )
        assertEquals(StartBackgroundCoordinator.RequestResult.FALLBACK_NOTIFICATION, result)
    }

    private val manager get() = app.getSystemService(NotificationManager::class.java)

    private fun tap(coordinator: StartBackgroundCoordinator): Intent {
        blockedPlay(coordinator)
        val notice = manager.activeNotifications.single { it.id == 7302 }.notification
        assertEquals("Нажмите, чтобы продолжить воспроизведение", notice.extras.getCharSequence(Notification.EXTRA_TEXT))
        notice.contentIntent.send()
        val open = shadowOf(app).nextStartedActivity
        assertEquals(MainActivity::class.java.name, open.component?.className)
        assertFalse(MainActivity.shouldStartMinimized(open))
        return open
    }

    @Test
    fun blockedExternalPlayOffersAnExplicitContinueAction() {
        val gw = FakeGateway()
        val coordinator = StartBackgroundCoordinator(gw, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        val open = tap(coordinator)
        val copy = Intent(open)
        assertEquals(0, gw.playCalls)
        coordinator.onContinueNotification(open)
        coordinator.onContinueNotification(open)
        coordinator.onContinueNotification(copy)
        assertFalse(open.hasExtra(ContinueNotification.EXTRA))
        assertEquals(1, gw.playCalls)
        assertEquals(0, gw.waveCalls)
        assertEquals("offline Plus did not need a refresh", 0, gw.refreshCount)
        assertTrue(gw.restoredAwaited)
    }

    @Test
    fun oldNotificationCannotOverrideANewSessionOrPause() {
        val gw = FakeGateway()
        val coordinator = StartBackgroundCoordinator(gw, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        val paused = tap(coordinator)
        gw.revision++
        coordinator.onContinueNotification(paused)
        val switched = tap(coordinator)
        gw.uid = "second"
        coordinator.onContinueNotification(switched)
        coordinator.onContinueNotification(tap(coordinator).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
        val expired = tap(coordinator)
        ShadowSystemClock.advanceBy(Duration.ofMillis(ContinueNotification.TIMEOUT_MS))
        coordinator.onContinueNotification(expired)
        val previous = tap(coordinator)
        val current = tap(coordinator)
        coordinator.onContinueNotification(previous)
        coordinator.onContinueNotification(Intent(current).putExtra(ContinueNotification.EXTRA, "unknown"))
        assertEquals(0, gw.playCalls)
        coordinator.onContinueNotification(current)
        assertEquals(1, gw.playCalls)
    }

    @Test
    fun notificationHonorsAccessAndInvalidationDuringRestore() {
        for (cause in listOf("pause", "account", "plus", "logout")) {
            val gw = FakeGateway().apply { restoreGate = CompletableDeferred() }
            val coordinator = StartBackgroundCoordinator(gw, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
            val intent = tap(coordinator)
            coordinator.onContinueNotification(intent)
            when (cause) {
                "pause" -> gw.revision++
                "account" -> gw.uid = "second"
                "plus" -> gw.plusBlocked = true
                "logout" -> gw.authorized = false
            }
            gw.restoreGate.complete(Unit)
            assertEquals(cause, 0, gw.playCalls + gw.waveCalls)
        }
    }

    @Test
    fun notificationDisabledOrWithdrawnNeverPlays() {
        val gw = FakeGateway()
        val coordinator = StartBackgroundCoordinator(gw, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        shadowOf(manager).setNotificationsEnabled(false)
        blockedPlay(coordinator)
        assertTrue(manager.activeNotifications.none { it.id == 7302 })
        shadowOf(manager).setNotificationsEnabled(true)
        blockedPlay(coordinator)
        assertTrue(manager.activeNotifications.any { it.id == 7302 })
        gw.overrides.tryEmit(Unit)
        assertTrue(manager.activeNotifications.none { it.id == 7302 })
        assertEquals(0, gw.playCalls)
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
