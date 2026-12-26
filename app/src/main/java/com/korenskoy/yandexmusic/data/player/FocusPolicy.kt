package com.korenskoy.yandexmusic.data.player

import android.media.AudioManager
import android.os.SystemClock

/**
 * Stock Media3-aligned audio-focus state machine for the dual-ExoPlayer crossfade engine
 * (`handleAudioFocus = false` on both players so 3 s crossfade and 400 ms switchSource never conflict):
 *  - [AudioManager.AUDIOFOCUS_LOSS] (permanent): always pause ([StopCause.FOCUS_LOST]), clear state
 *    without calling `abandonAudioFocusRequest()` (already revoked by Android), and never auto-resume;
 *  - [AudioManager.AUDIOFOCUS_LOSS_TRANSIENT]: pause ([StopCause.FOCUS_TRANSIENT]), hold place in
 *    Android's focus stack, and resume strictly when Android delivers [AudioManager.AUDIOFOCUS_GAIN];
 *  - [AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK]: always duck (never convert into a pause);
 *  - [AudioManager.AUDIOFOCUS_GAIN]: unduck; resume once any confirmed call route has closed;
 *  - explicit listener pause ([onListenerPause]): clear pending resume/transient flags and abandon immediately.
 */
class FocusPolicy(private val actions: Actions) {

    interface Actions {
        /** Asks Android for the sound: one of [AudioManager]'s AUDIOFOCUS_REQUEST_* results, or [UNAVAILABLE]. */
        fun request(): Int
        fun abandon()
        /** Whether the music plays or is starting. */
        fun wantsToPlay(): Boolean
        /** True if Bluetooth/headphones disconnected right before transient loss (A2DP -> HFP call handover race). */
        fun wasRecentlyInterruptedByOutput(): Boolean = false
        fun pause(cause: StopCause)
        fun resume()
        fun duck(on: Boolean)
    }

    @Volatile
    var hasFocus = false
        private set

    /** Resume only with focus and a free call route. They can return in either order. */
    @Volatile
    var resumeOnGain = false
        private set

    /** Another app holds the sound for a while. */
    @Volatile
    var lostForAWhile = false
        private set

    /** True while ducked for a navigator/notification so GAIN does not re-open equalizer sessions. */
    @Volatile
    var isDucked = false
        private set

    @Volatile
    var lastGainWasFromDuckOnly = false
        private set

    private var lastUserDevicePauseAtMs = 0L
    private var focusRegisteredInSystem = false
    private var callRouteBusy = false

    /**
     * Some head units leave us focused throughout a call. Gate playback independently of
     * focus, without translating DUCK to LOSS or issuing a competing focus request.
     */
    @Synchronized
    fun onCallRouteChanged(busy: Boolean) {
        if (callRouteBusy == busy) return
        callRouteBusy = busy
        if (busy) {
            if (actions.wantsToPlay()) {
                if (hasFocus || lostForAWhile) resumeOnGain = true
                actions.pause(StopCause.FOCUS_TRANSIENT)
            }
        } else {
            resumeIfReady()
        }
    }

    private fun resumeIfReady() {
        if (resumeOnGain && hasFocus && !callRouteBusy) {
            resumeOnGain = false
            actions.resume()
        }
    }

    /** Records an AVRCP / external media button PAUSE so a transient loss arriving within 1.5s can arm resume. */
    @Synchronized
    fun recordUserDevicePause(nowMs: Long = safeElapsedMs()) {
        lastUserDevicePauseAtMs = nowMs
    }

    private fun wasRecentUserDevicePause(nowMs: Long): Boolean =
        lastUserDevicePauseAtMs > 0L && (nowMs - lastUserDevicePauseAtMs) in 0L..USER_DEVICE_LINK_WINDOW_MS

    @Synchronized
    fun onFocusChange(change: Int) = onFocusChange(change, safeElapsedMs())

    private fun safeElapsedMs(): Long = try {
        SystemClock.elapsedRealtime()
    } catch (_: RuntimeException) {
        0L
    }

    @Synchronized
    fun onFocusChange(change: Int, nowMs: Long) {
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> handlePermanentFocusLoss()
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                // A callback queued before abandon() cannot promise a matching GAIN.
                if (!focusRegisteredInSystem && !hasFocus) return
                val wasDucked = isDucked
                hasFocus = false
                lostForAWhile = true
                isDucked = false
                lastGainWasFromDuckOnly = false
                if (wasDucked) actions.duck(false)
                val linkedAvrcp = wasRecentUserDevicePause(nowMs)
                if (actions.wantsToPlay() || actions.wasRecentlyInterruptedByOutput() || linkedAvrcp) {
                    resumeOnGain = true
                    if (actions.wantsToPlay()) actions.pause(StopCause.FOCUS_TRANSIENT)
                }
                lastUserDevicePauseAtMs = 0L
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                isDucked = true
                lastGainWasFromDuckOnly = false
                actions.duck(true)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                val cameFromDuckOnly = isDucked && !resumeOnGain && !lostForAWhile
                focusRegisteredInSystem = true
                hasFocus = true
                lostForAWhile = false
                isDucked = false
                lastGainWasFromDuckOnly = cameFromDuckOnly
                actions.duck(false)
                if (resumeOnGain) {
                    resumeIfReady()
                } else if (!actions.wantsToPlay()) {
                    // Paused by the listener meanwhile: the sound is not held in silence
                    abandon()
                }
            }
        }
    }

    private fun handlePermanentFocusLoss() {
        // System already revoked our focus on permanent loss; never call abandonAudioFocusRequest() afterwards.
        val interrupted = resumeOnGain
        focusRegisteredInSystem = false
        hasFocus = false
        lostForAWhile = false
        resumeOnGain = false
        isDucked = false
        lastGainWasFromDuckOnly = false
        lastUserDevicePauseAtMs = 0L
        actions.duck(false)
        if (interrupted || actions.wantsToPlay()) actions.pause(StopCause.FOCUS_LOST)
    }

    // A DELAYED request already has a place in the focus queue, just like a transient loss.
    private fun mustWaitBeforePlay(): Boolean =
        callRouteBusy || lostForAWhile || (focusRegisteredInSystem && !hasFocus)

    /** Asks for focus synchronously before starting playback; returns true when sound may play now. */
    @Synchronized
    fun requestBeforePlay(): Boolean {
        if (mustWaitBeforePlay()) return false
        onWantsToPlay(true, clearStuckDuck = true)
        return hasFocus
    }

    /** The music started or stopped wanting to play. */
    @Synchronized
    fun onWantsToPlay(playing: Boolean) = onWantsToPlay(playing, clearStuckDuck = false)

    @Synchronized
    private fun onWantsToPlay(playing: Boolean, clearStuckDuck: Boolean) {
        if (!playing) {
            // Waiting for the sound to come back: holding the place in line is what brings it back
            if (!resumeOnGain && !lostForAWhile) abandon()
            return
        }
        if (mustWaitBeforePlay()) {
            // A pending start may race a call or the assistant. Wait for the existing GAIN.
            if (actions.wantsToPlay()) actions.pause(StopCause.FOCUS_TRANSIENT)
            return
        }
        if (hasFocus) {
            // Clear stuck 20% duckFactor when explicitly starting/resuming playback (e.g. after sleep without GAIN),
            // without prematurely unducking an already-playing stream mid-navigator prompt.
            if (clearStuckDuck && isDucked) {
                isDucked = false
                actions.duck(false)
            }
            return
        }
        when (actions.request()) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> {
                focusRegisteredInSystem = true
                hasFocus = true
                lostForAWhile = false
                isDucked = false
                actions.duck(false)
                // Playing already: nothing to bring back later
                resumeOnGain = false
            }
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                focusRegisteredInSystem = true
                resumeOnGain = true
                actions.pause(StopCause.FOCUS_DENIED)
            }
            AudioManager.AUDIOFOCUS_REQUEST_FAILED -> {
                actions.pause(StopCause.FOCUS_DENIED)
            }
            else -> {
                hasFocus = true // no AudioManager: nothing to share with
                lostForAWhile = false
                isDucked = false
                actions.duck(false)
                resumeOnGain = false
            }
        }
    }

    /** Explicit listener/device/sleep pause: clear pending resume/transient flags and abandon system focus immediately. */
    @Synchronized
    fun onListenerPause() {
        abandon()
    }

    @Synchronized
    fun abandon() {
        val shouldAbandon = focusRegisteredInSystem
        val wasDucked = isDucked
        val hadFocus = hasFocus
        focusRegisteredInSystem = false
        hasFocus = false
        lostForAWhile = false
        isDucked = false
        resumeOnGain = false
        lastUserDevicePauseAtMs = 0L
        if (wasDucked || hadFocus || shouldAbandon) actions.duck(false)
        if (shouldAbandon) actions.abandon()
    }

    companion object {
        /** [Actions.request] without an AudioManager. */
        const val UNAVAILABLE = -1
        private const val USER_DEVICE_LINK_WINDOW_MS = 1_500L
    }
}
