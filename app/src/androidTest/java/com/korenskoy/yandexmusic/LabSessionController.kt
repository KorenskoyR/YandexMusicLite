package com.korenskoy.yandexmusic

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSession
import android.os.SystemClock

// Some API 30 images reject getActiveSessions even with the instrumentation shell identity.
// Only consult our own media notification, and require exactly one live session token.
internal fun notificationController(context: Context): MediaController {
    val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
    val deadline = SystemClock.elapsedRealtime() + 5_000
    while (true) {
        @Suppress("DEPRECATION")
        val tokens = manager.activeNotifications
            .filter { it.packageName == context.packageName }
            .mapNotNull { it.notification.extras.getParcelable<MediaSession.Token>(Notification.EXTRA_MEDIA_SESSION) }
            .distinct()
        if (tokens.isNotEmpty()) {
            return MediaController(context, tokens.single()).also { check(it.packageName == context.packageName) }
        }
        check(SystemClock.elapsedRealtime() < deadline) { "Missing media notification for the test session" }
        SystemClock.sleep(50)
    }
}
