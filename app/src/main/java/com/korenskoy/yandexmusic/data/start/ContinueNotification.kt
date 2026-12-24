package com.korenskoy.yandexmusic.data.start

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * MainActivity is exported. Treat its extras only as a reference to a single pending request in
 * this process. No account data goes into Android's intent or into the activity's saved state.
 */
internal class ContinueNotification(
    private val gateway: StartBackgroundCoordinator.Gateway,
    private val scope: CoroutineScope
) {
    private class Request(val uid: String, val revision: Long) {
        val id = UUID.randomUUID().toString()
        val created = SystemClock.elapsedRealtime()
    }

    private var pending: Request? = null
    private var watcher: Job? = null

    @Synchronized
    fun cancel(context: Context) {
        val old = pending ?: return
        pending = null
        watcher?.cancel()
        watcher = null
        DeviceStartReceiver.withdrawContinue(context, old.id)
    }

    @Synchronized
    fun offer(context: Context, intent: Intent) {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val uid = gateway.accountUid() ?: return
        if (!gateway.isAuthorized() || gateway.isPlaying()) return
        cancel(context)
        val request = Request(uid, gateway.playbackRevision())
        pending = request
        intent.putExtra(EXTRA, request.id)
        val app = context.applicationContext
        watcher = scope.launch {
            withTimeoutOrNull(TIMEOUT_MS) { gateway.notificationOverrides(uid).first() }
            synchronized(this@ContinueNotification) {
                if (pending === request) cancel(app)
            }
        }
    }

    @Synchronized
    fun consume(intent: Intent, play: suspend (String) -> Unit) {
        val id = intent.getStringExtra(EXTRA) ?: return
        intent.removeExtra(EXTRA)
        val request = pending?.takeIf { it.id == id } ?: return
        pending = null
        watcher?.cancel()
        watcher = null
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        scope.launch {
            val fresh = SystemClock.elapsedRealtime() - request.created in 0 until TIMEOUT_MS
            val sameSession = gateway.playbackRevision() == request.revision && gateway.accountUid() == request.uid
            if (!fresh || !sameSession) return@launch
            if (gateway.isAuthorized() && !gateway.isPlaying()) play(request.uid)
        }
    }

    companion object {
        const val EXTRA = "com.korenskoy.yandexmusic.extra.CONTINUE_NOTIFICATION"
        const val TIMEOUT_MS = 5 * 60_000L
    }
}
