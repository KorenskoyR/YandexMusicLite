package com.korenskoy.yandexmusic.data.start

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import com.korenskoy.yandexmusic.MainActivity
import com.korenskoy.yandexmusic.data.player.AppPresence
import com.korenskoy.yandexmusic.data.player.MusicService
import com.korenskoy.yandexmusic.data.player.PlaybackController
import com.korenskoy.yandexmusic.data.player.PlaybackJournal
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.domain.model.StartMusic
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

const val ACTION_START_BACKGROUND = "YandexMusicLite.KorenskoyR.START_BACKGROUND"
const val ACTION_PLAY_BACKGROUND = "YandexMusicLite.KorenskoyR.PLAY_BACKGROUND"
const val ACTION_START_WAVE_BACKGROUND = "YandexMusicLite.KorenskoyR.START_WAVE_BACKGROUND"

enum class BackgroundStartMode {
    IDLE,
    PLAY_CONTINUE,
    PLAY_WAVE,
    PLAY_FROM_SETTINGS;

    companion object {
        fun fromName(raw: String?): BackgroundStartMode? =
            entries.firstOrNull { it.name == raw }

        fun fromExternalAction(action: String?): BackgroundStartMode? = when (action) {
            ACTION_START_BACKGROUND -> IDLE
            ACTION_PLAY_BACKGROUND -> PLAY_CONTINUE
            ACTION_START_WAVE_BACKGROUND -> PLAY_WAVE
            else -> null
        }
    }
}

/** Per-action debounce guard rejecting repeated identical triggers inside [windowMs]. */
internal class ActionDebouncer(
    private val windowMs: Long = DEBOUNCE_MS,
    private val nowMs: () -> Long
) {
    private val lastSeen = mutableMapOf<String, Long>()

    @Synchronized
    fun tryAcquire(action: String): Boolean {
        val now = nowMs()
        val prev = lastSeen[action]
        if (prev != null && now - prev in 0 until windowMs) return false
        lastSeen[action] = now
        return true
    }

    @Synchronized
    fun reset() {
        lastSeen.clear()
    }

    companion object {
        const val DEBOUNCE_MS = 1_000L
    }
}

internal object ExternalControlDispatcher {
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun coordinator(): StartBackgroundCoordinator
    }

    @VisibleForTesting
    internal var debounceClockMs: () -> Long = SystemClock::elapsedRealtime

    @VisibleForTesting
    internal var dispatchOverride: ((Context, BackgroundStartMode, String) -> Unit)? = null

    private val debouncer = ActionDebouncer(ActionDebouncer.DEBOUNCE_MS) { debounceClockMs() }

    @VisibleForTesting
    internal fun resetDebounceForTest() {
        debouncer.reset()
    }

    fun dispatch(context: Context, action: String?): Boolean {
        val mode = BackgroundStartMode.fromExternalAction(action) ?: return false
        val safeAction = action ?: return false
        if (!debouncer.tryAcquire(safeAction)) return false
        val override = dispatchOverride
        if (override != null) {
            override(context, mode, safeAction)
            return true
        }
        val app = context.applicationContext
        val coordinator = EntryPointAccessors.fromApplication(app, Dependencies::class.java).coordinator()
        coordinator.request(app, mode, signal = safeAction)
        return true
    }
}

/**
 * Coordinates background startup for autostart modes and the three exported external control intents.
 * Gates every execution on authorization and Plus, awaits saved-session restoration, and degrades
 * gracefully without crashing when Android 12-16 blocks foreground-service starts.
 */
@Singleton
class StartBackgroundCoordinator internal constructor(
    private val gateway: Gateway,
    private val scope: CoroutineScope
) {
    internal interface Gateway {
        fun isAuthorized(): Boolean
        fun isPlusBlocked(): Boolean
        suspend fun awaitRestoredSession()
        fun hasCurrentTrack(): Boolean
        fun isPlaying(): Boolean
        fun isActiveTrackWave(): Boolean
        suspend fun startMusic(): StartMusic
        suspend fun prepareIdleSession()
        fun play()
        fun playMyVibe()
        fun recordAutostart(detail: String)
    }

    internal enum class Outcome {
        UNAUTHORIZED,
        NO_PLUS,
        IDLE_READY,
        ALREADY_PLAYING,
        STARTED_PLAY,
        STARTED_WAVE
    }

    internal enum class RequestResult {
        STARTED_FOREGROUND,
        STARTED_SERVICE,
        FALLBACK_IN_PROCESS,
        FALLBACK_ACTIVITY,
        FALLBACK_NOTIFICATION
    }

    internal data class Launcher(
        val canDrawOverlay: (Context) -> Boolean = DeviceStartReceiver::mayOpenItself,
        val startForegroundService: (Context, Intent) -> Unit = { c, i -> ContextCompat.startForegroundService(c, i) },
        val startService: (Context, Intent) -> Unit = { c, i -> c.startService(i) },
        val launchActivity: (Context, Intent) -> Unit = { c, i -> DeviceStartReceiver.launchMinimizedActivity(c, i) },
        val notifyToOpen: (Context, Intent) -> Unit = { c, i -> DeviceStartReceiver.notifyToOpen(c, i) }
    )

    @Inject
    constructor(
        authRepository: AuthRepository,
        settingsRepository: SettingsRepository,
        playbackController: Provider<PlaybackController>,
        journal: PlaybackJournal
    ) : this(
        gateway = RealGateway(authRepository, settingsRepository, playbackController, journal),
        scope = CoroutineScope(
            Dispatchers.Main.immediate + SupervisorJob() + CoroutineExceptionHandler { _, err ->
                Log.w(TAG, "Background start failed", err)
                com.korenskoy.yandexmusic.data.crash.CrashLog.recordNonFatal(TAG, err)
            }
        )
    )

    fun request(
        context: Context,
        mode: BackgroundStartMode,
        signal: String,
        forceForeground: Boolean = false,
        allowActivityFallback: Boolean = true
    ): Unit {
        requestWith(context, mode, signal, forceForeground, allowActivityFallback, DEFAULT_LAUNCHER)
    }

    internal fun requestWith(
        context: Context,
        mode: BackgroundStartMode,
        signal: String,
        forceForeground: Boolean = false,
        allowActivityFallback: Boolean = true,
        launcher: Launcher = DEFAULT_LAUNCHER
    ): RequestResult {
        val serviceIntent = Intent(context, MusicService::class.java)
            .putExtra(MusicService.EXTRA_BG_MODE, mode.name)
            .putExtra(MusicService.EXTRA_BG_SIGNAL, signal)
        val useForeground = forceForeground || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !AppPresence.isInForeground)
        try {
            if (useForeground && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                serviceIntent.putExtra(MusicService.EXTRA_STARTED_FOREGROUND, true)
                launcher.startForegroundService(context, serviceIntent)
                return RequestResult.STARTED_FOREGROUND
            }
            launcher.startService(context, serviceIntent)
            return RequestResult.STARTED_SERVICE
        } catch (err: IllegalStateException) {
            return handleBlockedStart(context, mode, signal, allowActivityFallback, launcher, err)
        } catch (err: SecurityException) {
            return handleBlockedStart(context, mode, signal, allowActivityFallback, launcher, err)
        }
    }

    private fun handleBlockedStart(
        context: Context,
        mode: BackgroundStartMode,
        signal: String,
        allowActivityFallback: Boolean,
        launcher: Launcher,
        err: Throwable
    ): RequestResult {
        Log.w(TAG, "Service start blocked for $mode ($signal): ${err.javaClass.simpleName}")
        gateway.recordAutostart("$signal · ${mode.name} · FGS blocked (${err.javaClass.simpleName})")
        if (AppPresence.playerServiceRunning) {
            gateway.recordAutostart("$signal · ${mode.name} · fallback in-process")
            scope.launch { execute(mode, signal, onIdleReady = {}, onStopService = {}) }
            return RequestResult.FALLBACK_IN_PROCESS
        }
        val openIntent = Intent(context, MainActivity::class.java)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION
            )
            .putExtra(MusicService.EXTRA_BG_MODE, mode.name)
            .putExtra(MusicService.EXTRA_BG_SIGNAL, signal)
        if (allowActivityFallback && launcher.canDrawOverlay(context)) {
            try {
                gateway.recordAutostart("$signal · ${mode.name} · fallback minimized activity")
                val minimizedIntent = Intent(openIntent).putExtra(MainActivity.EXTRA_START_MINIMIZED, true)
                launcher.launchActivity(context, minimizedIntent)
                return RequestResult.FALLBACK_ACTIVITY
            } catch (launchErr: ActivityNotFoundException) {
                Log.w(TAG, "Could not launch minimized MainActivity", launchErr)
            } catch (launchErr: SecurityException) {
                Log.w(TAG, "Denied launching minimized MainActivity", launchErr)
            }
        }
        gateway.recordAutostart("$signal · ${mode.name} · fallback notification")
        launcher.notifyToOpen(context, openIntent)
        return RequestResult.FALLBACK_NOTIFICATION
    }

    internal suspend fun execute(
        mode: BackgroundStartMode,
        signal: String,
        onIdleReady: suspend () -> Unit,
        onStopService: () -> Unit
    ): Outcome {
        checkAccess(mode, signal, onStopService)?.let { return it }
        gateway.awaitRestoredSession()
        checkAccess(mode, signal, onStopService)?.let { return it }
        return when (mode) {
            BackgroundStartMode.IDLE -> {
                gateway.prepareIdleSession()
                onIdleReady()
                gateway.recordAutostart("$signal · IDLE · ready")
                Outcome.IDLE_READY
            }
            BackgroundStartMode.PLAY_CONTINUE -> {
                if (gateway.hasCurrentTrack()) {
                    gateway.play()
                    gateway.recordAutostart("$signal · PLAY_CONTINUE · play")
                    Outcome.STARTED_PLAY
                } else {
                    gateway.playMyVibe()
                    gateway.recordAutostart("$signal · PLAY_CONTINUE · wave")
                    Outcome.STARTED_WAVE
                }
            }
            BackgroundStartMode.PLAY_WAVE -> {
                gateway.playMyVibe()
                gateway.recordAutostart("$signal · PLAY_WAVE · wave")
                Outcome.STARTED_WAVE
            }
            BackgroundStartMode.PLAY_FROM_SETTINGS -> {
                if (gateway.isPlaying()) {
                    gateway.recordAutostart("$signal · PLAY_FROM_SETTINGS · already playing")
                    Outcome.ALREADY_PLAYING
                } else {
                    val startMusic = withTimeoutOrNull(SETTINGS_TIMEOUT_MS) { gateway.startMusic() } ?: StartMusic.CONTINUE
                    if (startMusic == StartMusic.WAVE && !gateway.isActiveTrackWave()) {
                        gateway.playMyVibe()
                        gateway.recordAutostart("$signal · PLAY_FROM_SETTINGS · wave")
                        Outcome.STARTED_WAVE
                    } else {
                        gateway.play()
                        gateway.recordAutostart("$signal · PLAY_FROM_SETTINGS · play")
                        Outcome.STARTED_PLAY
                    }
                }
            }
        }
    }

    private fun checkAccess(mode: BackgroundStartMode, signal: String, onStopService: () -> Unit): Outcome? {
        if (!gateway.isAuthorized()) {
            gateway.recordAutostart("$signal · ${mode.name} · unauthorized")
            onStopService()
            return Outcome.UNAUTHORIZED
        }
        if (gateway.isPlusBlocked()) {
            gateway.recordAutostart("$signal · ${mode.name} · no Plus")
            onStopService()
            return Outcome.NO_PLUS
        }
        return null
    }

    private class RealGateway(
        private val authRepository: AuthRepository,
        private val settingsRepository: SettingsRepository,
        private val playbackController: Provider<PlaybackController>,
        private val journal: PlaybackJournal
    ) : Gateway {
        override fun isAuthorized(): Boolean =
            !authRepository.getToken().isNullOrBlank() && authRepository.getActiveAccount() != null

        override fun isPlusBlocked(): Boolean = playbackController.get().isPlusBlocked()

        override suspend fun awaitRestoredSession() = playbackController.get().awaitRestoredSession()

        override fun hasCurrentTrack(): Boolean = playbackController.get().currentTrack.value != null

        override fun isPlaying(): Boolean = playbackController.get().isPlaying.value

        override fun isActiveTrackWave(): Boolean {
            val controller = playbackController.get()
            return controller.waveSeed.value != null &&
                controller.currentSource.value == PlaylistSource.VIBE &&
                controller.currentTrack.value != null
        }

        override suspend fun startMusic(): StartMusic = settingsRepository.startMusic.first()

        override suspend fun prepareIdleSession() {
            playbackController.get().prepareResumption(startPlayback = false)
        }

        override fun play() = playbackController.get().play()

        override fun playMyVibe() = playbackController.get().playMyVibe()

        override fun recordAutostart(detail: String) {
            journal.record(PlaybackJournal.Kind.AUTOSTART, detail = detail)
        }
    }

    companion object {
        private const val TAG = "StartBackgroundCoord"
        private const val SETTINGS_TIMEOUT_MS = 3_000L
        private val DEFAULT_LAUNCHER = Launcher()
    }
}
