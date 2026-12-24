package com.korenskoy.yandexmusic.data.start

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.korenskoy.yandexmusic.MainActivity
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.player.AppPresence
import com.korenskoy.yandexmusic.data.player.PlaybackJournal
import com.korenskoy.yandexmusic.data.player.StopCause
import com.korenskoy.yandexmusic.domain.model.AutoStartMode
import com.korenskoy.yandexmusic.domain.model.StartMusic
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

/**
 * «Запускать вместе с устройством»: the head unit (or the phone) has started, the app opens by itself. What then
 * plays is «Музыка при запуске», as with any launch. From Android 10 an app opens itself from the background only
 * with «Поверх других приложений» allowed; without it a notification opens it with a tap.
 */
class DeviceStartReceiver : BroadcastReceiver() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun settings(): SettingsRepository
        fun journal(): PlaybackJournal
        fun coordinator(): StartBackgroundCoordinator
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (!WakeRules.isStart(intent.action)) return
        val pending = goAsync()
        handle(context.applicationContext, intent.action.orEmpty()) { pending.finish() }
    }

    companion object {
        private const val TAG = "DeviceStartReceiver"
        private const val CHANNEL_ID = "yandex_music_lite_start"
        private const val NOTIFICATION_ID = 7302
        private const val READ_TIMEOUT_MS = 3_000L

        /** How long after asking to open the app its window must be up, or the notification shows instead. */
        private const val OPEN_CHECK_MS = 3_000L

        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val lastOpenedAt = AtomicLong(0L)

        private fun tryClaimOpen(now: Long): Boolean {
            while (true) {
                val prev = lastOpenedAt.get()
                if (!WakeRules.opens(now, prev)) return false
                if (lastOpenedAt.compareAndSet(prev, now)) return true
            }
        }

        internal enum class StartDecision {
            IGNORE,
            LOG_ALREADY_SHOWN,
            OPEN_FOREGROUND,
            RELAUNCH_AUTO_LAUNCH_VISIBLE,
            START_BACKGROUND_IDLE,
            START_BACKGROUND_PLAY
        }

        internal fun decideStart(
            mode: AutoStartMode,
            startMusic: StartMusic,
            visibleActivities: Int,
            signal: String,
            lastStopCause: StopCause?
        ): StartDecision {
            if (mode == AutoStartMode.OFF) return StartDecision.IGNORE
            if (visibleActivities > 0) {
                if (!WakeRules.isWakeSignal(signal) || lastStopCause == StopCause.USER_APP) {
                    return StartDecision.LOG_ALREADY_SHOWN
                }
                return when (mode) {
                    AutoStartMode.BACKGROUND_PLAY -> StartDecision.START_BACKGROUND_PLAY
                    AutoStartMode.FOREGROUND -> if (startMusic != StartMusic.OFF) {
                        StartDecision.RELAUNCH_AUTO_LAUNCH_VISIBLE
                    } else {
                        StartDecision.LOG_ALREADY_SHOWN
                    }
                    AutoStartMode.BACKGROUND_IDLE, AutoStartMode.OFF -> StartDecision.LOG_ALREADY_SHOWN
                }
            }
            return when (mode) {
                AutoStartMode.OFF -> StartDecision.IGNORE
                AutoStartMode.FOREGROUND -> StartDecision.OPEN_FOREGROUND
                AutoStartMode.BACKGROUND_IDLE -> StartDecision.START_BACKGROUND_IDLE
                AutoStartMode.BACKGROUND_PLAY -> StartDecision.START_BACKGROUND_PLAY
            }
        }

        internal fun resetThrottleForTest() {
            lastOpenedAt.set(0L)
        }

        /** A start or a waking heard by the app's living process ([DeviceWake]). */
        fun onStart(context: Context, signal: String) = handle(context.applicationContext, signal) {}

        private fun handle(app: Context, signal: String, done: () -> Unit) {
            receiverScope.launch {
                var pendingOpen: Pair<Intent, PlaybackJournal>? = null
                try {
                    val deps = EntryPointAccessors.fromApplication(app, Dependencies::class.java)
                    val mode = withTimeoutOrNull(READ_TIMEOUT_MS) { deps.settings().autoStartMode.first() } ?: AutoStartMode.OFF
                    val startMusic = if (mode == AutoStartMode.FOREGROUND) {
                        withTimeoutOrNull(READ_TIMEOUT_MS) { deps.settings().startMusic.first() } ?: StartMusic.OFF
                    } else {
                        StartMusic.OFF
                    }
                    val journal = deps.journal()
                    val decision = decideStart(
                        mode = mode,
                        startMusic = startMusic,
                        visibleActivities = AppPresence.visibleActivities,
                        signal = signal,
                        lastStopCause = journal.lastPause()?.cause
                    )
                    when (decision) {
                        StartDecision.IGNORE -> Unit
                        StartDecision.LOG_ALREADY_SHOWN ->
                            journal.record(PlaybackJournal.Kind.AUTOSTART, detail = "$signal · ${app.getString(R.string.journal_autostart_shown)}")
                        StartDecision.OPEN_FOREGROUND -> {
                            if (tryClaimOpen(android.os.SystemClock.elapsedRealtime())) {
                                requestOpen(app, signal, journal)?.let { pendingOpen = it to journal }
                            }
                        }
                        StartDecision.RELAUNCH_AUTO_LAUNCH_VISIBLE -> {
                            if (tryClaimOpen(android.os.SystemClock.elapsedRealtime())) {
                                relaunchVisibleForAutoPlay(app, signal, journal)
                            }
                        }
                        StartDecision.START_BACKGROUND_IDLE -> {
                            if (tryClaimOpen(android.os.SystemClock.elapsedRealtime())) {
                                deps.coordinator().request(app, BackgroundStartMode.IDLE, signal)
                            }
                        }
                        StartDecision.START_BACKGROUND_PLAY -> {
                            if (tryClaimOpen(android.os.SystemClock.elapsedRealtime())) {
                                deps.coordinator().request(app, BackgroundStartMode.PLAY_FROM_SETTINGS, signal)
                            }
                        }
                    }
                } finally {
                    done()
                }
                pendingOpen?.let { (checkIntent, journal) ->
                    // Wait after pending.finish() so BroadcastReceiver.onReceive stays well under Android's 5s/10s ANR window.
                    kotlinx.coroutines.delay(OPEN_CHECK_MS)
                    val result = if (AppPresence.visibleActivities > 0) {
                        R.string.journal_autostart_opened
                    } else {
                        notifyToOpen(app, checkIntent)
                        R.string.journal_autostart_refused
                    }
                    journal.record(PlaybackJournal.Kind.AUTOSTART, detail = "$signal · ${app.getString(result)}")
                }
            }
        }

        private fun relaunchVisibleForAutoPlay(context: Context, signal: String, journal: PlaybackJournal) {
            val open = Intent(context, MainActivity::class.java)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
                .putExtra(MainActivity.EXTRA_AUTO_LAUNCH, true)
            try {
                context.startActivity(open)
                journal.record(PlaybackJournal.Kind.AUTOSTART, detail = "$signal · ${context.getString(R.string.journal_autostart_opened)}")
            } catch (e: android.content.ActivityNotFoundException) {
                Log.w(TAG, "Could not wake visible MainActivity", e)
            } catch (e: SecurityException) {
                Log.w(TAG, "Not allowed to wake visible MainActivity", e)
            }
        }

        internal fun launchMinimizedActivity(context: Context, open: Intent) {
            VisiblePixel.around(context) {
                try {
                    context.startActivity(open)
                } catch (e: android.content.ActivityNotFoundException) {
                    Log.w(TAG, "Could not open minimized app", e)
                    notifyToOpen(context, open)
                } catch (e: SecurityException) {
                    Log.w(TAG, "Not let to open minimized app", e)
                    notifyToOpen(context, open)
                }
            }
        }

        /** Starts the activity (returning the intent to verify visibility after delay) or posts a fallback notification. */
        private fun requestOpen(
            context: Context,
            signal: String,
            journal: com.korenskoy.yandexmusic.data.player.PlaybackJournal
        ): Intent? {
            val open = Intent(context, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            ).putExtra(MainActivity.EXTRA_AUTO_LAUNCH, true)
            if (mayOpenItself(context)) {
                VisiblePixel.around(context) {
                    try {
                        context.startActivity(open)
                    } catch (e: android.content.ActivityNotFoundException) {
                        Log.w(TAG, "Could not open the app at start", e)
                    } catch (e: SecurityException) {
                        Log.w(TAG, "Not let to open the app at start", e)
                    }
                }
                return open
            }
            notifyToOpen(context, open)
            journal.record(
                com.korenskoy.yandexmusic.data.player.PlaybackJournal.Kind.AUTOSTART,
                detail = "$signal · ${context.getString(R.string.journal_autostart_no_overlay)}"
            )
            return null
        }

        private var shownContinue: String? = null

        @Synchronized
        internal fun withdrawContinue(context: Context, id: String) {
            if (id == shownContinue) {
                shownContinue = null
                NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
            }
        }

        @Synchronized
        internal fun notifyToOpen(context: Context, open: Intent) {
            val manager = NotificationManagerCompat.from(context)
            if (!manager.areNotificationsEnabled()) return
            manager.createNotificationChannel(
                NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                    .setName(context.getString(R.string.autostart_channel))
                    .build()
            )
            val id = open.getStringExtra(ContinueNotification.EXTRA)
            val visible = Intent(open).apply { removeExtra(MainActivity.EXTRA_START_MINIMIZED) }
            val tap = PendingIntent.getActivity(
                context, NOTIFICATION_ID, visible,
                PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT
            )
            val message = if (id == null) R.string.autostart_text else R.string.autostart_continue
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.autostart_title))
                .setContentText(context.getString(message))
                .setTimeoutAfter(if (id == null) 0L else ContinueNotification.TIMEOUT_MS)
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build()
            try {
                manager.notify(NOTIFICATION_ID, notification)
                shownContinue = id
            } catch (e: SecurityException) {
                Log.w(TAG, "No permission for the start notification", e)
            }
        }

        /** Up to Android 9 always; from 10 only with «Поверх других приложений». */
        fun mayOpenItself(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || Settings.canDrawOverlays(context)
    }
}
