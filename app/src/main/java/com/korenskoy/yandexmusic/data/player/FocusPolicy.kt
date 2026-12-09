package com.korenskoy.yandexmusic.data.player

import android.media.AudioManager

/**
 * The sound shared with other apps (Android's audio focus), as rules apart from the service, so each order of
 * events can be checked:
 *  - another app takes the sound for good (a video, another player): the music pauses and stays paused;
 *  - for a while (a call, an assistant): it pauses and comes back after, also when it was only starting, or a
 *    track came to start meanwhile;
 *  - with a quieter voice on top (a navigator, a notification): it plays on, quieter;
 *  - while the sound is away, nothing starts over it without asking again: during a call Android says no, and
 *    the music waits for the call to end;
 *  - a pause by the listener is kept: the end of a call does not start the music again.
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

    @Synchronized
    fun onFocusChange(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasFocus = false
                lostForAWhile = false
                resumeOnGain = false
                isDucked = false
                lastGainWasFromDuckOnly = false
                actions.duck(false)
                if (actions.wantsToPlay()) actions.pause(StopCause.FOCUS_LOST)
                actions.abandon()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                hasFocus = false
                lostForAWhile = true
                isDucked = false
                lastGainWasFromDuckOnly = false
                // Already waiting to come back (a second loss in a row) or output-blip handover stays waiting
                if (actions.wantsToPlay() || actions.wasRecentlyInterruptedByOutput()) {
                    resumeOnGain = true
                    actions.pause(StopCause.FOCUS_TRANSIENT)
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                isDucked = true
                lastGainWasFromDuckOnly = false
                actions.duck(true)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                val cameFromDuckOnly = isDucked && !resumeOnGain && !lostForAWhile
                hasFocus = true
                lostForAWhile = false
                isDucked = false
                lastGainWasFromDuckOnly = cameFromDuckOnly
                actions.duck(false)
                if (resumeOnGain) {
                    resumeOnGain = false
                    actions.resume()
                } else if (!actions.wantsToPlay()) {
                    // Paused by the listener meanwhile: the sound is not held in silence
                    abandon()
                }
            }
        }
    }

    /** Asks for focus synchronously before starting playback; returns true when sound may play now. */
    @Synchronized
    fun requestBeforePlay(): Boolean {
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
        if (hasFocus) return
        when (actions.request()) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> {
                hasFocus = true
                lostForAWhile = false
                isDucked = false
                // Playing already: nothing to bring back later
                resumeOnGain = false
            }
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                resumeOnGain = true
                actions.pause(StopCause.FOCUS_DENIED)
            }
            AudioManager.AUDIOFOCUS_REQUEST_FAILED -> {
                // A call is on: the music waits for it to end, when it was the music's sound that the call took
                if (lostForAWhile) resumeOnGain = true
                actions.pause(StopCause.FOCUS_DENIED)
            }
            else -> hasFocus = true // no AudioManager: nothing to share with
        }
    }

    /** The listener paused: the end of a call does not bring the music back. */
    @Synchronized
    fun onListenerPause() {
        resumeOnGain = false
    }

    @Synchronized
    fun abandon() {
        hasFocus = false
        lostForAWhile = false
        isDucked = false
        actions.abandon()
    }

    companion object {
        /** [Actions.request] without an AudioManager. */
        const val UNAVAILABLE = -1
    }
}
