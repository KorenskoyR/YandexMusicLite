package com.korenskoy.yandexmusic.data.player

import android.media.AudioManager
import android.os.SystemClock

/**
 * The sound shared with other apps (Android's audio focus), as rules apart from the service, so each order of
 * events can be checked:
 *  - another app takes the sound for good (a video, another player): the music pauses and stays paused
 *    (unless a call/assistant is active — e.g. Voyah/Twix units that send LOSS instead of LOSS_TRANSIENT);
 *  - for a while (a call, an assistant): it pauses and comes back after, also when it was only starting, or a
 *    track came to start meanwhile;
 *  - with a quieter voice on top (a navigator, a notification): it plays on, quieter — unless a voice assistant
 *    mic session is active, in which case it pauses immediately and resumes afterwards (#57);
 *  - while the sound is away, nothing starts over it without asking again: during a call Android says no, and
 *    the music waits for the call to end;
 *  - a pause by the listener is kept (except when AVRCP USER_DEVICE pause came < 1.5s before call/transient handover).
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
        /** True while an external voice assistant (e.g. Alice in Yandex Navigator) holds audio/mic. */
        fun isAssistantActive(): Boolean = false
        /** True while a phone/VoIP call, HFP SCO, or external voice assistant is active. */
        fun isCallOrAssistantActive(): Boolean = false
        fun pause(cause: StopCause)
        fun resume()
        fun duck(on: Boolean)
        /** Schedules a deferred fallback call-end focus request so the BT dialer can emit AUDIOFOCUS_GAIN first. */
        fun scheduleCallResumeFallback(delayMs: Long, action: () -> Unit) = action()
        /** Cancels any pending deferred fallback call-end focus request. */
        fun cancelCallResumeFallback() = Unit
    }

    @Volatile
    var hasFocus = false
        private set

    /** The music comes back when the sound does. */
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
    private var pausedByUserDuringInterrupt = false
    private var focusRegisteredInSystem = false
    private var transientLossFromSystem = false

    /** Records an AVRCP / external media button PAUSE so a call arriving within 1.5s can still auto-resume. */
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
            AudioManager.AUDIOFOCUS_LOSS -> handlePermanentFocusLoss(nowMs)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                actions.cancelCallResumeFallback()
                hasFocus = false
                lostForAWhile = true
                transientLossFromSystem = true
                isDucked = false
                lastGainWasFromDuckOnly = false
                val linkedAvrcp = wasRecentUserDevicePause(nowMs)
                if (actions.wantsToPlay() || actions.wasRecentlyInterruptedByOutput() || linkedAvrcp) {
                    resumeOnGain = true
                    pausedByUserDuringInterrupt = false
                    if (actions.wantsToPlay()) actions.pause(StopCause.FOCUS_TRANSIENT)
                }
                lastUserDevicePauseAtMs = 0L
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (actions.isAssistantActive()) {
                    hasFocus = false
                    lostForAWhile = true
                    isDucked = false
                    lastGainWasFromDuckOnly = false
                    pauseForTransientInterruption(nowMs)
                } else {
                    isDucked = true
                    lastGainWasFromDuckOnly = false
                    actions.duck(true)
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                actions.cancelCallResumeFallback()
                val cameFromDuckOnly = isDucked && !resumeOnGain && !lostForAWhile
                focusRegisteredInSystem = true
                hasFocus = true
                lostForAWhile = false
                transientLossFromSystem = false
                isDucked = false
                lastGainWasFromDuckOnly = cameFromDuckOnly
                actions.duck(false)
                if (resumeOnGain) {
                    if (actions.isCallOrAssistantActive()) {
                        // Call/assistant still active (e.g. MODE_IN_CALL): hold resumeOnGain until it truly finishes.
                        lostForAWhile = true
                    } else {
                        resumeOnGain = false
                        pausedByUserDuringInterrupt = false
                        actions.resume()
                    }
                } else if (!actions.wantsToPlay() && !actions.isCallOrAssistantActive()) {
                    // Paused by the listener meanwhile: the sound is not held in silence
                    abandon()
                }
            }
        }
    }

    private fun handlePermanentFocusLoss(nowMs: Long) {
        // System already revoked our focus on permanent loss; never call abandonAudioFocusRequest() afterwards.
        actions.cancelCallResumeFallback()
        focusRegisteredInSystem = false
        hasFocus = false
        transientLossFromSystem = false
        isDucked = false
        lastGainWasFromDuckOnly = false
        actions.duck(false)
        if (actions.isCallOrAssistantActive()) {
            // Voyah / Twix and some Bluetooth HFP stacks send AUDIOFOCUS_LOSS instead of TRANSIENT during calls/Alice
            lostForAWhile = true
            pauseForTransientInterruption(nowMs)
            return
        }
        lostForAWhile = false
        resumeOnGain = false
        pausedByUserDuringInterrupt = false
        if (actions.wantsToPlay()) actions.pause(StopCause.FOCUS_LOST)
    }

    private fun pauseForTransientInterruption(nowMs: Long) {
        if (actions.wantsToPlay() || wasRecentUserDevicePause(nowMs)) {
            resumeOnGain = true
            pausedByUserDuringInterrupt = false
            if (actions.wantsToPlay()) actions.pause(StopCause.FOCUS_TRANSIENT)
        }
        lastUserDevicePauseAtMs = 0L
    }

    /** External call, HFP SCO, or assistant mic started without prior audiofocus callback (#57). */
    @Synchronized
    fun onExternalCallOrAssistantStarted(nowMs: Long = safeElapsedMs()) {
        actions.cancelCallResumeFallback()
        val linkedAvrcp = wasRecentUserDevicePause(nowMs)
        lastUserDevicePauseAtMs = 0L
        hasFocus = false
        isDucked = false
        actions.duck(false)
        lostForAWhile = true
        if (actions.wantsToPlay()) {
            resumeOnGain = true
            pausedByUserDuringInterrupt = false
            actions.pause(StopCause.FOCUS_TRANSIENT)
        } else if (linkedAvrcp) {
            resumeOnGain = true
            pausedByUserDuringInterrupt = false
        }
    }

    /** External call/SCO/assistant ended: always auto-resumes if interrupted (assistants capped at 30s). */
    @Synchronized
    fun onExternalCallOrAssistantEnded(
        isAssistantOnly: Boolean = false,
        durationMs: Long = 0L
    ) {
        if (!resumeOnGain || pausedByUserDuringInterrupt) {
            lostForAWhile = false
            return
        }
        if (isAssistantOnly && durationMs > MAX_ASSISTANT_AUTO_RESUME_MS) {
            resumeOnGain = false
            lostForAWhile = false
            return
        }
        if (actions.isAssistantActive() || actions.isCallOrAssistantActive()) {
            // Assistant mic or call is still active: keep waiting rather than stealing focus prematurely.
            return
        }
        if (hasFocus) {
            actions.cancelCallResumeFallback()
            lostForAWhile = false
            transientLossFromSystem = false
            resumeOnGain = false
            actions.duck(false)
            actions.resume()
            return
        }
        if (!isAssistantOnly && lostForAWhile && transientLossFromSystem) {
            // Wait up to CALL_GAIN_WAIT_MS for the system/BT dialer to return AUDIOFOCUS_GAIN cleanly
            // before actively requesting focus back (avoids fighting outgoing call dialers).
            actions.cancelCallResumeFallback()
            actions.scheduleCallResumeFallback(CALL_GAIN_WAIT_MS) {
                completeDeferredCallResume()
            }
            return
        }
        requestFocusAfterExternalInterrupt()
    }

    @Synchronized
    private fun completeDeferredCallResume() {
        if (hasFocus || !resumeOnGain || pausedByUserDuringInterrupt) return
        if (actions.isAssistantActive() || actions.isCallOrAssistantActive()) return
        transientLossFromSystem = false
        requestFocusAfterExternalInterrupt()
    }

    private fun requestFocusAfterExternalInterrupt() {
        when (actions.request()) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> {
                focusRegisteredInSystem = true
                hasFocus = true
                lostForAWhile = false
                transientLossFromSystem = false
                isDucked = false
                actions.duck(false)
                resumeOnGain = false
                actions.resume()
            }
            UNAVAILABLE -> {
                hasFocus = true
                lostForAWhile = false
                transientLossFromSystem = false
                isDucked = false
                actions.duck(false)
                resumeOnGain = false
                actions.resume()
            }
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                focusRegisteredInSystem = true
                // Keep lostForAWhile/resumeOnGain = true until AUDIOFOCUS_GAIN arrives
            }
            else -> {
                // System still denies focus right now; keep lostForAWhile/resumeOnGain if GAIN arrives
            }
        }
    }

    /** Asks for focus synchronously before starting playback; returns true when sound may play now. */
    @Synchronized
    fun requestBeforePlay(): Boolean {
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
        if (actions.isCallOrAssistantActive()) {
            if (lostForAWhile) resumeOnGain = true
            actions.pause(StopCause.FOCUS_DENIED)
            return
        }
        if (hasFocus) {
            // Clear stuck 20% duckFactor when explicitly starting/resuming playback (e.g. after sleep without GAIN),
            // without prematurely unducking an already-playing stream mid-navigator prompt.
            if (clearStuckDuck && isDucked && !actions.isAssistantActive()) {
                isDucked = false
                actions.duck(false)
            }
            return
        }
        when (actions.request()) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> {
                actions.cancelCallResumeFallback()
                focusRegisteredInSystem = true
                hasFocus = true
                lostForAWhile = false
                transientLossFromSystem = false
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
                // A call is on: the music waits for it to end, when it was the music's sound that the call took
                if (lostForAWhile) resumeOnGain = true
                actions.pause(StopCause.FOCUS_DENIED)
            }
            else -> {
                actions.cancelCallResumeFallback()
                hasFocus = true // no AudioManager: nothing to share with
                lostForAWhile = false
                transientLossFromSystem = false
                isDucked = false
                actions.duck(false)
            }
        }
    }

    /** The listener paused: the end of a call does not bring the music back. */
    @Synchronized
    fun onListenerPause() {
        actions.cancelCallResumeFallback()
        resumeOnGain = false
        pausedByUserDuringInterrupt = true
    }

    @Synchronized
    fun abandon() {
        actions.cancelCallResumeFallback()
        val shouldAbandon = focusRegisteredInSystem
        val wasDucked = isDucked
        val hadFocus = hasFocus
        focusRegisteredInSystem = false
        hasFocus = false
        lostForAWhile = false
        transientLossFromSystem = false
        isDucked = false
        resumeOnGain = false
        pausedByUserDuringInterrupt = false
        lastUserDevicePauseAtMs = 0L
        if (wasDucked || hadFocus || shouldAbandon) actions.duck(false)
        if (shouldAbandon) actions.abandon()
    }

    companion object {
        /** [Actions.request] without an AudioManager. */
        const val UNAVAILABLE = -1
        private const val USER_DEVICE_LINK_WINDOW_MS = 1_500L
        private const val MAX_ASSISTANT_AUTO_RESUME_MS = 30_000L
        /** Grace period after a call ends to let the system/BT dialer deliver AUDIOFOCUS_GAIN before requesting it. */
        internal const val CALL_GAIN_WAIT_MS = 1_500L
    }
}
