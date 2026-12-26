package com.korenskoy.yandexmusic.data.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat

internal enum class MediaButtonAction {
    PLAY,
    PAUSE,
    PLAY_PAUSE,
    STOP,
    NEXT,
    PREVIOUS,
    IGNORE
}

/**
 * Pure routing and debounce rules for steering-wheel / headset hardware media buttons.
 * Ensures PAUSE / STOP / NEXT / PREVIOUS are never silently dropped on Android 8+ when the service is alive.
 */
internal class MediaKeyHistory {
    private var code = KeyEvent.KEYCODE_UNKNOWN
    private var atMs = 0L

    fun accept(key: Int, nowMs: Long): Boolean {
        if (MediaButtonRules.isDuplicatePress(key, code, nowMs, atMs)) return false
        code = key
        atMs = nowMs
        return true
    }

    fun onSessionPause() {
        // A separate transport pause ends the previous Play, even inside the debounce window.
        if (code == KeyEvent.KEYCODE_MEDIA_PLAY) code = KeyEvent.KEYCODE_UNKNOWN
    }
}

internal object MediaButtonRules {
    const val DEBOUNCE_MS = 180L

    fun routeAction(keyCode: Int): MediaButtonAction = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_PLAY -> MediaButtonAction.PLAY
        KeyEvent.KEYCODE_MEDIA_PAUSE -> MediaButtonAction.PAUSE
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_HEADSETHOOK -> MediaButtonAction.PLAY_PAUSE
        KeyEvent.KEYCODE_MEDIA_STOP -> MediaButtonAction.STOP
        KeyEvent.KEYCODE_MEDIA_NEXT -> MediaButtonAction.NEXT
        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> MediaButtonAction.PREVIOUS
        else -> MediaButtonAction.IGNORE
    }

    fun shouldWakeStoppedService(keyCode: Int): Boolean = when (routeAction(keyCode)) {
        MediaButtonAction.PLAY,
        MediaButtonAction.PLAY_PAUSE -> true
        else -> false
    }

    fun shouldToggleToPause(isPlaying: Boolean, isStarting: Boolean): Boolean =
        isPlaying || isStarting

    fun isDuplicatePress(
        keyCode: Int,
        lastKeyCode: Int,
        nowMs: Long,
        lastHandledAtMs: Long,
        debounceMs: Long = DEBOUNCE_MS
    ): Boolean = keyCode == lastKeyCode && lastHandledAtMs > 0L && (nowMs - lastHandledAtMs) < debounceMs
}

/**
 * Replaces Media3's stock MediaButtonReceiver which drops PAUSE/STOP/NEXT/PREV on Android 8+.
 * Routes all media button broadcasts to [MusicService] when running, and safely wakes it for PLAY when stopped.
 */
class AppMediaButtonReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_MEDIA_BUTTON) return
        val keyEvent = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java) ?: return
        if (keyEvent.action != KeyEvent.ACTION_DOWN) return
        val action = MediaButtonRules.routeAction(keyEvent.keyCode)
        if (action == MediaButtonAction.IGNORE) return
        if (keyEvent.repeatCount > 0 && MediaButtonRules.shouldWakeStoppedService(keyEvent.keyCode)) return

        val serviceIntent = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
            setClass(context, MusicService::class.java)
            putExtra(Intent.EXTRA_KEY_EVENT, keyEvent)
            putExtra(MusicService.EXTRA_BUTTON_RECEIVED_MS, SystemClock.elapsedRealtime())
        }

        if (AppPresence.playerServiceRunning) {
            val isInProcEligible = AppPresence.foregroundPromiseActive ||
                action == MediaButtonAction.PAUSE ||
                action == MediaButtonAction.STOP ||
                action == MediaButtonAction.NEXT ||
                action == MediaButtonAction.PREVIOUS
            if (isInProcEligible && AppPresence.mediaButtonHandler?.invoke(keyEvent.keyCode) == true) {
                return
            }
            if (AppPresence.isInForeground) {
                runCatching { context.startService(serviceIntent) }
                    .onFailure {
                        Log.w(TAG, "Could not forward media button to foreground MusicService", it)
                        AppPresence.mediaButtonHandler?.invoke(keyEvent.keyCode)
                    }
            } else {
                serviceIntent.putExtra(MusicService.EXTRA_STARTED_FOREGROUND, true)
                runCatching { ContextCompat.startForegroundService(context, serviceIntent) }
                    .onFailure {
                        Log.w(TAG, "Foreground service start blocked while forwarding media button", it)
                        com.korenskoy.yandexmusic.data.crash.CrashLog.recordNonFatal("AppMediaButtonReceiver", it)
                        AppPresence.mediaButtonHandler?.invoke(keyEvent.keyCode)
                    }
            }
            return
        }

        // Process is not alive: only wake the service on DOWN press of Play / Play-Pause.
        if (MediaButtonRules.shouldWakeStoppedService(keyEvent.keyCode)) {
            serviceIntent.putExtra(MusicService.EXTRA_STARTED_FOREGROUND, true)
            runCatching { ContextCompat.startForegroundService(context, serviceIntent) }
                .onFailure {
                    Log.w(TAG, "Foreground service start blocked on media button", it)
                    com.korenskoy.yandexmusic.data.crash.CrashLog.recordNonFatal("AppMediaButtonReceiver", it)
                }
        }
    }

    companion object {
        private const val TAG = "AppMediaButtonReceiver"
        @Volatile
        private var lastClock = 0L

        fun nowMs(): Long = SystemClock.elapsedRealtime().also { lastClock = it }
    }
}
