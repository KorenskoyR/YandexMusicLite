package com.korenskoy.yandexmusic.data.player

import android.media.AudioManager.AUDIOFOCUS_GAIN
import android.media.AudioManager.AUDIOFOCUS_LOSS
import android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
import android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
import android.media.AudioManager.AUDIOFOCUS_REQUEST_DELAYED
import android.media.AudioManager.AUDIOFOCUS_REQUEST_FAILED
import android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusDecisionTest {
    private class Player : FocusPolicy.Actions {
        var requestResult = AUDIOFOCUS_REQUEST_GRANTED
        var playing = true
        var outputGone = false
        var allowed = true
        var observerFails = false
        var requests = 0
        var releases = 0
        var resumes = 0
        val pauses = mutableListOf<StopCause>()
        val ducks = mutableListOf<Boolean>()
        val decisions = mutableListOf<FocusDecision>()

        override fun request(): Int {
            requests++
            return requestResult
        }

        override fun abandon() {
            releases++
        }

        override fun wantsToPlay() = playing
        override fun wasRecentlyInterruptedByOutput() = outputGone
        override fun canResume() = allowed

        override fun pause(cause: StopCause) {
            playing = false
            pauses += cause
        }

        override fun resume() {
            playing = true
            resumes++
        }

        override fun duck(on: Boolean) {
            ducks += on
        }

        override fun onDecision(decision: FocusDecision) {
            check(!observerFails)
            decisions += decision
        }
    }

    private val player = Player()
    private val focus = FocusPolicy(player)

    private fun start() {
        assertTrue(focus.requestBeforePlay())
    }

    private fun change(event: Int) = focus.onFocusChange(event, nowMs = 2_000L)

    private fun expect(vararg decisions: FocusDecision) =
        assertEquals(decisions.toList(), player.decisions)

    @Test
    fun twoCallsWaitForDifferentSignalsAndResumeOnceEach() {
        start()
        change(AUDIOFOCUS_LOSS_TRANSIENT)
        focus.onCallRouteChanged(true)
        change(AUDIOFOCUS_GAIN)
        expect(FocusDecision.TRANSIENT_PAUSE, FocusDecision.WAIT_CALL_END)
        assertFalse(player.playing)
        focus.onCallRouteChanged(false)
        assertTrue(player.playing)

        change(AUDIOFOCUS_LOSS_TRANSIENT)
        focus.onCallRouteChanged(true)
        focus.onCallRouteChanged(false)
        assertFalse(player.playing)
        change(AUDIOFOCUS_GAIN)
        expect(
            FocusDecision.TRANSIENT_PAUSE, FocusDecision.WAIT_CALL_END, FocusDecision.RESUME,
            FocusDecision.TRANSIENT_PAUSE, FocusDecision.WAIT_FOCUS, FocusDecision.RESUME
        )
        assertEquals(2, player.resumes)
        assertEquals(1, player.requests)
        assertEquals(0, player.releases)
    }

    @Test
    fun callWithFocusRetainedPausesOnceDespiteRepeatedRouteNotifications() {
        start()
        repeat(30) { focus.onCallRouteChanged(true) }
        expect(FocusDecision.WAIT_CALL_END)
        repeat(30) { focus.onCallRouteChanged(false) }
        expect(FocusDecision.WAIT_CALL_END, FocusDecision.RESUME)
        assertEquals(listOf(StopCause.FOCUS_TRANSIENT), player.pauses)
        assertEquals(1, player.resumes)
        assertEquals(1, player.requests)
    }

    @Test
    fun firstPlayDuringCallIsBlockedWithoutPromisingAutomaticReturn() {
        player.playing = false
        focus.onCallRouteChanged(true)
        expect()
        assertFalse(focus.requestBeforePlay())
        focus.onCallRouteChanged(false)
        expect(FocusDecision.CALL_START_BLOCKED)
        assertFalse(focus.resumeOnGain)
        assertEquals(0, player.resumes)
        assertEquals(0, player.requests)
    }

    @Test
    fun delayedStartHoldsItsPlaceUntilGain() {
        player.requestResult = AUDIOFOCUS_REQUEST_DELAYED
        assertFalse(focus.requestBeforePlay())
        focus.onWantsToPlay(false)
        assertFalse(focus.requestBeforePlay())
        assertEquals(1, player.requests)
        assertEquals(listOf(StopCause.FOCUS_DENIED), player.pauses)
        change(AUDIOFOCUS_GAIN)
        expect(FocusDecision.REQUEST_DELAYED, FocusDecision.WAIT_FOCUS, FocusDecision.RESUME)
        assertEquals(1, player.resumes)
        assertEquals(0, player.releases)
    }

    @Test
    fun denialAndMissingAudioManagerHaveDifferentOutcomes() {
        player.requestResult = AUDIOFOCUS_REQUEST_FAILED
        assertFalse(focus.requestBeforePlay())
        assertFalse(focus.resumeOnGain)
        assertEquals(listOf(StopCause.FOCUS_DENIED), player.pauses)
        player.requestResult = FocusPolicy.UNAVAILABLE
        player.playing = true
        start()
        expect(FocusDecision.REQUEST_DENIED, FocusDecision.NO_FOCUS_MANAGER)
        assertEquals(2, player.requests)
        assertEquals(0, player.resumes)
    }

    @Test
    fun listenerCancellationIsNotAnAutomaticReleaseAndLateEventsDoNotRearm() {
        start()
        change(AUDIOFOCUS_LOSS_TRANSIENT)
        focus.onListenerPause()
        focus.onWantsToPlay(false)
        change(AUDIOFOCUS_LOSS_TRANSIENT)
        assertFalse(focus.resumeOnGain)
        change(AUDIOFOCUS_GAIN)
        expect(
            FocusDecision.TRANSIENT_PAUSE, FocusDecision.LISTENER_CANCELLED,
            FocusDecision.STALE_TRANSIENT, FocusDecision.IDLE_GAIN
        )
        assertEquals(0, player.resumes)
        assertEquals(2, player.releases)
    }

    @Test
    fun explicitReleaseCancelsDelayedStartOnlyOnce() {
        player.requestResult = AUDIOFOCUS_REQUEST_DELAYED
        assertFalse(focus.requestBeforePlay())
        repeat(2) { focus.abandon() }
        expect(FocusDecision.REQUEST_DELAYED, FocusDecision.ABANDON_CANCELLED)
        assertEquals(1, player.releases)
        assertFalse(focus.resumeOnGain)
    }

    @Test
    fun serviceVetoReleasesWithoutDuplicateCancellationOrResume() {
        start()
        change(AUDIOFOCUS_LOSS_TRANSIENT)
        player.allowed = false
        change(AUDIOFOCUS_GAIN)
        expect(FocusDecision.TRANSIENT_PAUSE, FocusDecision.RESUME_BLOCKED)
        assertEquals(1, player.releases)
        assertEquals(0, player.resumes)
        assertFalse(focus.hasFocus)
    }

    @Test
    fun permanentLossTerminatesPendingResumeWithoutAbandoningRevokedFocus() {
        start()
        change(AUDIOFOCUS_LOSS_TRANSIENT)
        change(AUDIOFOCUS_LOSS)
        focus.onWantsToPlay(false)
        expect(FocusDecision.TRANSIENT_PAUSE, FocusDecision.PERMANENT_LOSS)
        assertEquals(listOf(StopCause.FOCUS_TRANSIENT, StopCause.FOCUS_LOST), player.pauses)
        assertFalse(focus.resumeOnGain)
        assertEquals(0, player.releases)
    }

    @Test
    fun recentOutputLossAndDevicePauseExplainRecoveryWithoutASecondPause() {
        start()
        player.playing = false
        player.outputGone = true
        change(AUDIOFOCUS_LOSS_TRANSIENT)
        player.outputGone = false
        change(AUDIOFOCUS_GAIN)

        player.playing = false
        focus.recordUserDevicePause(nowMs = 500L)
        change(AUDIOFOCUS_LOSS_TRANSIENT)
        change(AUDIOFOCUS_GAIN)
        expect(
            FocusDecision.WAIT_AFTER_OUTPUT_LOSS, FocusDecision.RESUME,
            FocusDecision.WAIT_AFTER_DEVICE_PAUSE, FocusDecision.RESUME
        )
        assertTrue(player.pauses.isEmpty())
        assertEquals(2, player.resumes)
    }

    @Test
    fun trackEndingBetweenIntentChecksDoesNotReportAnUnsentPause() {
        val endingTrack = FocusPolicy(object : FocusPolicy.Actions by player {
            override fun wantsToPlay(): Boolean = player.playing.also { player.playing = false }
        })
        assertTrue(endingTrack.requestBeforePlay())
        endingTrack.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT, nowMs = 2_000L)
        expect(FocusDecision.WAIT_FOCUS)
        assertTrue(endingTrack.resumeOnGain)
        assertTrue(player.pauses.isEmpty())
    }

    @Test
    fun normalTrackChangesAndRepeatedDuckDoNotFloodDecisionsOrChangeCommands() {
        start()
        repeat(100) { focus.onWantsToPlay(true) }
        repeat(2) { change(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) }
        repeat(2) { change(AUDIOFOCUS_GAIN) }
        expect(FocusDecision.DUCK, FocusDecision.UNDUCK)
        assertEquals(listOf(false, true, true, false, false), player.ducks)
        assertEquals(1, player.requests)
        assertEquals(0, player.resumes)
        assertTrue(player.pauses.isEmpty())
    }

    @Test
    fun failedDiagnosticsCannotPreventPlaybackActions() {
        player.observerFails = true
        start()
        change(AUDIOFOCUS_LOSS_TRANSIENT)
        assertFalse(player.playing)
        change(AUDIOFOCUS_GAIN)
        assertTrue(player.playing)
        change(AUDIOFOCUS_LOSS_TRANSIENT)
        focus.onListenerPause()
        assertEquals(2, player.pauses.size)
        assertEquals(1, player.resumes)
        assertEquals(1, player.releases)
        assertFalse(focus.resumeOnGain)
    }
}
