package com.korenskoy.yandexmusic.data.player

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages WakeLock and WifiLock both during track transitions and continuous active playback
 * so CPU and Wi-Fi do not enter deep sleep mid-track with the screen turned off (#10).
 */
@Singleton
class PlaybackWakeLockHelper @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private val wakeLock: PowerManager.WakeLock? = createWakeLock("YandexMusicLite:PlaybackWakeLock")
    private val playbackWakeLock: PowerManager.WakeLock? = createWakeLock("YandexMusicLite:Playback")
    private val mainHandler = Handler(Looper.getMainLooper())
    private val wifiLockTimeout = Runnable { releaseWifiLockSafely() }

    @Volatile
    private var playingLockLogical = false

    private val wifiLock: WifiManager.WifiLock? = try {
        wifiManager?.createWifiLock(
            // FULL_HIGH_PERF is deprecated since Android 10 and ignored from Android 14; LOW_LATENCY is its successor
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            },
            "YandexMusicLite:PlaybackWifiLock"
        )?.apply {
            setReferenceCounted(false)
        }
    } catch (e: Exception) {
        Log.e(TAG, "Failed to create WifiLock", e)
        null
    }

    private fun createWakeLock(tag: String): PowerManager.WakeLock? = try {
        powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag)?.apply {
            setReferenceCounted(false)
        }
    } catch (e: Exception) {
        Log.e(TAG, "Failed to create WakeLock $tag", e)
        null
    }

    /** Holds or immediately releases the continuous playback wake lock according to [playing]. */
    @Synchronized
    fun setPlaying(playing: Boolean) {
        playingLockLogical = playing
        try {
            val lock = playbackWakeLock ?: return
            if (playing) {
                if (!lock.isHeld) lock.acquire(PLAYBACK_TIMEOUT_MS)
            } else {
                if (lock.isHeld) lock.release()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error toggling playback lock ($playing)", e)
        }
    }

    /** Renew only while playback is requested. Failure never cancels Media3's independent network lock. */
    fun refreshPlaybackLock() {
        renewPlaybackLock()
    }

    enum class Renewal { IDLE, HELD, RECOVERED, UNAVAILABLE, FAILED }

    /** A periodic journal entry distinguishes a continuously held lock from a successful reacquisition. */
    @Synchronized
    internal fun renewPlaybackLock(): Renewal {
        if (!playingLockLogical) return Renewal.IDLE
        val lock = playbackWakeLock ?: return Renewal.UNAVAILABLE
        return try {
            val before = lock.isHeld
            lock.acquire(PLAYBACK_TIMEOUT_MS)
            when {
                !lock.isHeld -> Renewal.FAILED
                before -> Renewal.HELD
                else -> Renewal.RECOVERED
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error refreshing playback lock", e)
            Renewal.FAILED
        }
    }

    fun isPlaybackWakeLockHeld(): Boolean = playbackWakeLock?.isHeld == true

    /**
     * Acquire locks during track switching or buffering so CPU and Wi-Fi chip don't sleep.
     * Automatically times out after [timeoutMs] to prevent accidental battery drain.
     */
    @Synchronized
    fun acquireTransitionLock(timeoutMs: Long = 30_000L) {
        try {
            wakeLock?.let {
                if (!it.isHeld) {
                    it.acquire(timeoutMs)
                }
            }
            wifiLock?.let {
                mainHandler.removeCallbacks(wifiLockTimeout)
                if (!it.isHeld) {
                    it.acquire()
                }
                mainHandler.postDelayed(wifiLockTimeout, timeoutMs.coerceAtLeast(1_000L))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error acquiring transition lock", e)
        }
    }

    /**
     * Release transition locks once playback has successfully started or failed.
     */
    @Synchronized
    fun releaseTransitionLock() {
        try {
            mainHandler.removeCallbacks(wifiLockTimeout)
            wakeLock?.let {
                if (it.isHeld) {
                    it.release()
                }
            }
            wifiLock?.let {
                if (it.isHeld) {
                    it.release()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing transition lock", e)
        }
    }

    @Synchronized
    private fun releaseWifiLockSafely() {
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
            Log.e(TAG, "Error auto-releasing timed-out wifi lock", e)
        }
    }

    /** Releases all wake and wifi locks immediately. */
    @Synchronized
    fun release() {
        setPlaying(false)
        releaseTransitionLock()
    }

    companion object {
        private const val TAG = "PlaybackWakeLockHelper"
        private const val PLAYBACK_TIMEOUT_MS = 30L * 60L * 1000L
    }
}
