package com.korenskoy.yandexmusic.data.player

import android.content.Context
import android.media.AudioManager
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates synchronous audio-focus checks before playback starts and immediate session release on head-unit sleep
 * without introducing Hilt dependency cycles between [PlaybackController], [PlayerRepositoryImpl], and [MusicService].
 */
@Singleton
class AudioFocusBridge @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    @Volatile
    private var requestBeforePlayHook: (() -> Boolean)? = null

    @Volatile
    private var releaseNowHook: (() -> Unit)? = null

    @Volatile
    private var audioTrackReadyHook: (() -> Unit)? = null

    @Volatile
    private var scoActiveHook: (() -> Boolean)? = null

    @Volatile
    var headUnitAsleep = false
        private set

    fun onHeadUnitAwake() {
        headUnitAsleep = false
    }

    @Volatile
    private var callBlockedHook: (() -> Unit)? = null

    @Volatile
    internal var onSleepBlocked: (() -> Unit)? = null

    fun attach(
        requestBeforePlay: () -> Boolean,
        releaseNow: () -> Unit,
        onAudioTrackReady: () -> Unit,
        isScoActive: (() -> Boolean)? = null,
        onCallBlocked: (() -> Unit)? = null
    ) {
        requestBeforePlayHook = requestBeforePlay
        releaseNowHook = releaseNow
        audioTrackReadyHook = onAudioTrackReady
        scoActiveHook = isScoActive
        callBlockedHook = onCallBlocked
    }

    fun detach() {
        // The singleton player outlives the service. Until reattachment there is nobody
        // to acquire focus for a delayed start, even if the device has left call mode.
        requestBeforePlayHook = { false }
        releaseNowHook = null
        audioTrackReadyHook = null
        scoActiveHook = null
        callBlockedHook = null
        onSleepBlocked = null
    }

    /** True when the device is actively in a phone call, ringtone, VoIP call, or HFP SCO call audio. */
    fun isCallActive(): Boolean {
        if (scoActiveHook?.invoke() == true) return true
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return isCallAudioMode(am.mode)
    }

    /** True if another media player currently produces sound. */
    fun isExternalMusicActive(): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return am.isMusicActive
    }

    /** Observe the call before consuming a pending start. The service will signal route release. */
    internal fun deferForCall(): Boolean {
        if (!isCallActive()) return false
        // The controller may see the new mode before Android delivers the service callback.
        callBlockedHook?.invoke()
        return true
    }

    /** Requests focus synchronously from the running service before audio starts, or blocks if a call is active. */
    fun ensureFocusBeforePlay(): Boolean {
        if (headUnitAsleep) {
            onSleepBlocked?.invoke()
            return false
        }
        if (deferForCall()) return false
        val hook = requestBeforePlayHook ?: return true
        return hook.invoke()
    }

    /** Immediately drops standby, closes equalizer session and abandons system audio focus. */
    fun releaseFocusAndSessionNow() {
        headUnitAsleep = true
        releaseNowHook?.invoke()
    }

    fun onAudioTrackInitialized() {
        audioTrackReadyHook?.invoke()
    }

    companion object {
        fun isCallAudioMode(mode: Int): Boolean =
            mode == AudioManager.MODE_IN_CALL ||
                mode == AudioManager.MODE_RINGTONE ||
                mode == AudioManager.MODE_IN_COMMUNICATION ||
                mode == 4 || // AudioManager.MODE_CALL_SCREENING (API 33+)
                mode == 5 || // AudioManager.MODE_CALL_REDIRECT (API 33+)
                mode == 6 // AudioManager.MODE_COMMUNICATION_REDIRECT (API 33+)
    }
}
