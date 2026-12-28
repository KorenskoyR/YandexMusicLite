package com.korenskoy.yandexmusic.data.player

import android.media.AudioManager
import android.os.SystemClock

/**
 * Stock Media3-aligned audio-focus state machine for the dual-ExoPlayer crossfade engine
 * (`handleAudioFocus = false` on both players so 3 s crossfade and 400 ms switchSource never conflict):
 *  - [AudioManager.AUDIOFOCUS_LOSS] (permanent): always pause ([StopCause.FOCUS_LOST]), clear state
 *    and never auto-resume. Media3 releases the focus request;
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
        /** An automatic start that a permanent loss must cancel, even while the player is silent. */
        fun hasPendingStart(): Boolean = false
        /** True if Bluetooth/headphones disconnected right before transient loss (A2DP -> HFP call handover race). */
        fun wasRecentlyInterruptedByOutput(): Boolean = false
        fun pause(cause: StopCause)
        fun canResume(): Boolean = true
        fun resume()
        fun duck(on: Boolean)
        /** Diagnostic only. Runs under the policy lock, so the observer must not block or control playback. */
        fun onDecision(decision: FocusDecision) {}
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

    private fun recordDecision(decision: FocusDecision) {
        try {
            actions.onDecision(decision)
        } catch (_: RuntimeException) {
            // A broken diagnostic sink must never interrupt a pause, focus release or resume.
        }
    }

    /**
     * Some head units leave us focused throughout a call. Gate playback independently of
     * focus, without translating DUCK to LOSS or issuing a competing focus request.
     */
    @Synchronized
    fun onCallRouteChanged(busy: Boolean) {
        if (!busy && !callRouteBusy) return
        callRouteBusy = busy
        if (busy) {
            deferActiveStart(startRequested = false)
        } else {
            resumeIfReady()
        }
    }

    private fun resumeIfReady() {
        if (!resumeOnGain) return
        if (!hasFocus) return recordDecision(FocusDecision.WAIT_FOCUS)
        if (callRouteBusy) return recordDecision(FocusDecision.WAIT_CALL_END)
        resumeOnGain = false
        if (actions.canResume()) {
            recordDecision(FocusDecision.RESUME)
            actions.resume()
        } else {
            recordDecision(FocusDecision.RESUME_BLOCKED)
            abandon()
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
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> handleTransientFocusLoss(nowMs)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                val alreadyDucked = isDucked
                isDucked = true
                lastGainWasFromDuckOnly = false
                if (!alreadyDucked) recordDecision(FocusDecision.DUCK)
                actions.duck(true)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                val wasDucked = isDucked
                val cameFromDuckOnly = wasDucked && !resumeOnGain && !lostForAWhile
                focusRegisteredInSystem = true
                hasFocus = true
                lostForAWhile = false
                isDucked = false
                lastGainWasFromDuckOnly = cameFromDuckOnly
                if (wasDucked) recordDecision(FocusDecision.UNDUCK)
                actions.duck(false)
                if (resumeOnGain) {
                    resumeIfReady()
                } else if (!actions.wantsToPlay()) {
                    // Paused by the listener meanwhile: the sound is not held in silence
                    recordDecision(FocusDecision.IDLE_GAIN)
                    abandon()
                }
            }
        }
    }

    private fun handleTransientFocusLoss(nowMs: Long) {
        // A callback queued before abandon() cannot promise a matching GAIN.
        if (!focusRegisteredInSystem && !hasFocus) return recordDecision(FocusDecision.STALE_TRANSIENT)
        val wasDucked = isDucked
        hasFocus = false
        lostForAWhile = true
        isDucked = false
        lastGainWasFromDuckOnly = false
        if (wasDucked) {
            recordDecision(FocusDecision.UNDUCK)
            actions.duck(false)
        }
        val linkedAvrcp = wasRecentUserDevicePause(nowMs)
        val reason = when {
            actions.wantsToPlay() -> FocusDecision.WAIT_FOCUS
            actions.wasRecentlyInterruptedByOutput() -> FocusDecision.WAIT_AFTER_OUTPUT_LOSS
            linkedAvrcp -> FocusDecision.WAIT_AFTER_DEVICE_PAUSE
            else -> null
        }
        if (reason != null) {
            resumeOnGain = true
            // Confirm the pause before reporting it. Playback may have stopped between the two checks.
            if (actions.wantsToPlay()) {
                recordDecision(FocusDecision.TRANSIENT_PAUSE)
                actions.pause(StopCause.FOCUS_TRANSIENT)
            } else {
                recordDecision(reason)
            }
        }
        lastUserDevicePauseAtMs = 0L
    }

    private fun handlePermanentFocusLoss() {
        // System already revoked our focus on permanent loss; never call abandonAudioFocusRequest() afterwards.
        val interrupted = resumeOnGain
        val wasDucked = isDucked
        focusRegisteredInSystem = false
        hasFocus = false
        lostForAWhile = false
        resumeOnGain = false
        isDucked = false
        lastGainWasFromDuckOnly = false
        lastUserDevicePauseAtMs = 0L
        if (wasDucked) recordDecision(FocusDecision.UNDUCK)
        actions.duck(false)
        // The player can already be silent while a queued auto-advance, retry or A2DP recovery is pending.
        val cancelStart = interrupted || actions.wantsToPlay() || actions.hasPendingStart()
        if (cancelStart || actions.wasRecentlyInterruptedByOutput()) {
            recordDecision(FocusDecision.PERMANENT_LOSS)
            actions.pause(StopCause.FOCUS_LOST)
        }
    }

    // A DELAYED request already has a place in the focus queue, just like a transient loss.
    private fun mustWaitBeforePlay(): Boolean =
        callRouteBusy || lostForAWhile || (focusRegisteredInSystem && !hasFocus)

    // At STATE_ENDED there can be a short gap with no playback intent. If an interruption
    // starts in that gap, only the arrival of a real next item may arm resumption.
    private fun deferActiveStart(startRequested: Boolean = true) {
        val active = actions.wantsToPlay()
        if (!active && !startRequested) return
        if (active && (hasFocus || lostForAWhile)) resumeOnGain = true
        val decision = when {
            !callRouteBusy -> FocusDecision.WAIT_FOCUS
            resumeOnGain -> FocusDecision.WAIT_CALL_END
            else -> FocusDecision.CALL_START_BLOCKED
        }
        recordDecision(decision)
        if (active) actions.pause(StopCause.FOCUS_TRANSIENT)
    }

    /** Asks for focus synchronously before starting playback; returns true when sound may play now. */
    @Synchronized
    fun requestBeforePlay(): Boolean {
        if (mustWaitBeforePlay()) {
            deferActiveStart()
            return false
        }
        onWantsToPlay(true)
        return hasFocus
    }

    /** The music started or stopped wanting to play. */
    @Synchronized
    fun onWantsToPlay(playing: Boolean) {
        if (!playing) {
            // Waiting for the sound to come back: holding the place in line is what brings it back
            if (!resumeOnGain && !lostForAWhile) abandon()
            return
        }
        if (mustWaitBeforePlay()) {
            // A pending start may race a call or the assistant. Wait for the existing GAIN.
            deferActiveStart()
            return
        }
        // A new track is still the same focus session. Sleep and listener pause clear duck in abandon().
        if (hasFocus) return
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
                recordDecision(FocusDecision.REQUEST_DELAYED)
                actions.pause(StopCause.FOCUS_DENIED)
            }
            AudioManager.AUDIOFOCUS_REQUEST_FAILED -> {
                recordDecision(FocusDecision.REQUEST_DENIED)
                actions.pause(StopCause.FOCUS_DENIED)
            }
            else -> {
                recordDecision(FocusDecision.NO_FOCUS_MANAGER)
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
        releaseFocus(FocusDecision.LISTENER_CANCELLED)
    }

    @Synchronized
    fun abandon() {
        releaseFocus(FocusDecision.ABANDON_CANCELLED)
    }

    private fun releaseFocus(cancellation: FocusDecision) {
        val shouldAbandon = focusRegisteredInSystem
        val wasDucked = isDucked
        val hadFocus = hasFocus
        val wasWaiting = resumeOnGain || lostForAWhile
        focusRegisteredInSystem = false
        hasFocus = false
        lostForAWhile = false
        isDucked = false
        resumeOnGain = false
        lastUserDevicePauseAtMs = 0L
        if (wasWaiting) recordDecision(cancellation)
        if (wasDucked) recordDecision(FocusDecision.UNDUCK)
        if (wasDucked || hadFocus || shouldAbandon) actions.duck(false)
        if (shouldAbandon) actions.abandon()
    }

    companion object {
        /** [Actions.request] without an AudioManager. */
        const val UNAVAILABLE = -1
        private const val USER_DEVICE_LINK_WINDOW_MS = 1_500L
    }
}
