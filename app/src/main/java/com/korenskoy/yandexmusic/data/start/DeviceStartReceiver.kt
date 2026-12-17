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
        fun journal(): com.korenskoy.yandexmusic.data.player.PlaybackJournal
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

        /** A start or a waking heard by the app's living process ([DeviceWake]). */
        fun onStart(context: Context, signal: String) = handle(context.applicationContext, signal) {}

        private fun handle(app: Context, signal: String, done: () -> Unit) {
            receiverScope.launch {
                var pendingOpen: Pair<Intent, com.korenskoy.yandexmusic.data.player.PlaybackJournal>? = null
                try {
                    val deps = EntryPointAccessors.fromApplication(app, Dependencies::class.java)
                    val on = withTimeoutOrNull(READ_TIMEOUT_MS) { deps.settings().autoStartWithDevice.first() } == true
                    val journal = deps.journal()
                    when {
                        !on -> Unit
                        // Already on the screen (a waking with the app in front): nothing to open
                        com.korenskoy.yandexmusic.data.player.AppPresence.visibleActivities > 0 ->
                            journal.record(com.korenskoy.yandexmusic.data.player.PlaybackJournal.Kind.AUTOSTART, detail = "$signal · ${app.getString(R.string.journal_autostart_shown)}")
                        !tryClaimOpen(android.os.SystemClock.elapsedRealtime()) -> Unit
                        else -> {
                            requestOpen(app, signal, journal)?.let { pendingOpen = it to journal }
                        }
                    }
                } finally {
                    done()
                }
                pendingOpen?.let { (checkIntent, journal) ->
                    // Wait after pending.finish() so BroadcastReceiver.onReceive stays well under Android's 5s/10s ANR window.
                    kotlinx.coroutines.delay(OPEN_CHECK_MS)
                    val result = if (com.korenskoy.yandexmusic.data.player.AppPresence.visibleActivities > 0) {
                        R.string.journal_autostart_opened
                    } else {
                        notifyToOpen(app, checkIntent)
                        R.string.journal_autostart_refused
                    }
                    journal.record(com.korenskoy.yandexmusic.data.player.PlaybackJournal.Kind.AUTOSTART, detail = "$signal · ${app.getString(result)}")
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

        private fun notifyToOpen(context: Context, open: Intent) {
            val manager = NotificationManagerCompat.from(context)
            if (!manager.areNotificationsEnabled()) return
            manager.createNotificationChannel(
                NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                    .setName(context.getString(R.string.autostart_channel))
                    .build()
            )
            val tap = PendingIntent.getActivity(context, NOTIFICATION_ID, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.autostart_title))
                .setContentText(context.getString(R.string.autostart_text))
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build()
            try {
                manager.notify(NOTIFICATION_ID, notification)
            } catch (e: SecurityException) {
                Log.w(TAG, "No permission for the start notification", e)
            }
        }

        /** Up to Android 9 always; from 10 only with «Поверх других приложений». */
        fun mayOpenItself(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || Settings.canDrawOverlays(context)
    }
}
