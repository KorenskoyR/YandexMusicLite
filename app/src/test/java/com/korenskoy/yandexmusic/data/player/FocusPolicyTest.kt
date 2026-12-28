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

/** 1.14.7: the sound shared with other apps, in every order of events met on phones and head units. */
class FocusPolicyTest {

    /** A player and Android as the rules see them: what they were asked to do is written down. */
    private class World : FocusPolicy.Actions {
        var playing = false
        var pendingEnd = false
        override fun hasPendingStart(): Boolean = pendingEnd
        var answer = AUDIOFOCUS_REQUEST_GRANTED
        val done = mutableListOf<String>()
        override fun request(): Int = answer.also { done += "request" }
        override fun abandon() {
            done += "abandon"
        }
        override fun wantsToPlay(): Boolean = playing
        override fun pause(cause: StopCause) {
            pendingEnd = false
            playing = false
            done += "pause $cause"
        }
        override fun resume() {
            playing = true
            done += "resume"
        }
        override fun duck(on: Boolean) {
            done += "duck $on"
        }
    }

    private val world = World()
    private val focus = FocusPolicy(world)

    /** The music starts, and the rules hear of it as the service does. */
    private fun start() {
        world.playing = true
        focus.onWantsToPlay(true)
    }

    private fun changed(change: Int) {
        focus.onFocusChange(change)
        focus.onWantsToPlay(world.playing)
    }

    @Test
    fun permanentLossBeforeEndDeliveryCancelsTheNextTrackUntilExplicitPlay() {
        start()
        world.playing = false
        world.pendingEnd = true
        focus.onFocusChange(AUDIOFOCUS_LOSS)
        // The outstanding STATE_ENDED offer is accepted only while playWhenReady is true.
        if (world.pendingEnd) start()
        assertFalse(world.playing)
        assertFalse(focus.resumeOnGain)
        assertEquals(1, world.done.count { it == "pause FOCUS_LOST" })
        assertEquals(1, world.done.count { it == "request" })
        start()
        assertTrue(focus.hasFocus)
        assertEquals(2, world.done.count { it == "request" })
    }

    @Test
    fun permanentLossDoesNotReplaceAnAlreadyCompletedListenerPause() {
        start()
        world.playing = false
        focus.onFocusChange(AUDIOFOCUS_LOSS)
        assertFalse(world.done.any { it.startsWith("pause") })
        assertFalse(focus.resumeOnGain)
    }

    @Test
    fun transientBetweenTracksKeepsTheNextStartUntilOneGain() {
        start()
        world.playing = false
        focus.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT)
        start()
        assertFalse(world.playing)
        focus.onWantsToPlay(false)
        changed(AUDIOFOCUS_GAIN)
        changed(AUDIOFOCUS_GAIN)
        assertTrue(world.playing)
        assertEquals(1, world.done.count { it == "resume" })
        assertEquals(1, world.done.count { it == "request" })
    }

    @Test
    fun callBetweenTracksKeepsTheNextStartWithoutAnotherFocusRequest() {
        start()
        world.playing = false
        focus.onCallRouteChanged(true)
        start()
        assertFalse(world.playing)
        focus.onWantsToPlay(false)
        focus.onCallRouteChanged(false)
        assertTrue(world.playing)
        assertEquals(1, world.done.count { it == "resume" })
        assertEquals(1, world.done.count { it == "request" })
    }

    @Test
    fun synchronousStartBeforeFlowEmissionAlsoWaitsForGain() {
        start()
        world.playing = false
        focus.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT)
        world.playing = true
        assertFalse(focus.requestBeforePlay())
        world.playing = false
        changed(AUDIOFOCUS_GAIN)
        assertTrue(world.playing)
    }

    @Test
    fun queueEndIsNotAPendingStart() {
        start()
        world.playing = false
        focus.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT)
        focus.onFocusChange(AUDIOFOCUS_GAIN)
        assertFalse(world.playing)
        assertFalse(focus.hasFocus)
        assertFalse("resume" in world.done)
    }

    @Test
    fun changingTracksCannotEndTheNavigatorsDuck() {
        start()
        changed(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(focus.requestBeforePlay())
        assertTrue(focus.isDucked)
        assertEquals("duck true", world.done.last())
        changed(AUDIOFOCUS_GAIN)
        assertFalse(focus.isDucked)
        assertTrue(world.playing)
    }

    @Test
    fun aCallPausesTheMusicAndItsEndBringsItBack() {
        start()
        changed(AUDIOFOCUS_LOSS_TRANSIENT)
        assertTrue("pause FOCUS_TRANSIENT" in world.done)
        assertFalse("its place in line is kept", "abandon" in world.done)
        changed(AUDIOFOCUS_GAIN)
        assertTrue(world.playing)
        assertEquals(1, world.done.count { it == "resume" })
    }

    @Test
    fun aSecondLossInARowStillBringsTheMusicBack() {
        start()
        changed(AUDIOFOCUS_LOSS_TRANSIENT)
        changed(AUDIOFOCUS_LOSS_TRANSIENT) // a ringtone, then the call itself
        changed(AUDIOFOCUS_GAIN)
        assertTrue(world.playing)
    }

    @Test
    fun aTrackThatCameToStartDuringTheCallWaitsForItsEnd() {
        start()
        changed(AUDIOFOCUS_LOSS_TRANSIENT)
        // A delayed track must not ask Android to interrupt the call in the first place.
        world.done.clear()
        start()
        assertEquals(listOf("pause FOCUS_TRANSIENT"), world.done)
        assertFalse(world.playing)
        changed(AUDIOFOCUS_GAIN)
        assertTrue("after the call", world.playing)
    }

    @Test
    fun anotherAppTakingTheSoundForGoodLeavesTheMusicPaused() {
        start()
        changed(AUDIOFOCUS_LOSS)
        assertTrue("pause FOCUS_LOST" in world.done)
        changed(AUDIOFOCUS_GAIN)
        assertFalse(world.playing)
        assertFalse("resume" in world.done)
    }

    @Test
    fun theListenersPauseDuringACallIsKept() {
        start()
        changed(AUDIOFOCUS_LOSS_TRANSIENT)
        focus.onListenerPause()
        changed(AUDIOFOCUS_GAIN)
        assertFalse(world.playing)
        assertEquals("the sound is not held in silence", "abandon", world.done.last())
    }

    @Test
    fun aNavigatorsVoicePlaysOverTheMusicQuieter() {
        start()
        changed(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(world.playing)
        assertEquals("duck true", world.done.last())
        changed(AUDIOFOCUS_GAIN)
        assertTrue(world.playing)
        assertTrue("duck false" in world.done)
    }

    @Test
    fun repeatedPlayWhileFocusIsDelayedWaitsForOneGrant() {
        world.answer = AUDIOFOCUS_REQUEST_DELAYED
        assertFalse(focus.requestBeforePlay())
        world.answer = AUDIOFOCUS_REQUEST_GRANTED

        assertFalse(focus.requestBeforePlay())
        start() // A queued playback event can arrive before Android grants focus.
        assertFalse(world.playing)
        assertFalse(focus.hasFocus)
        assertTrue(focus.resumeOnGain)
        assertEquals(1, world.done.count { it == "request" })

        changed(AUDIOFOCUS_GAIN)
        changed(AUDIOFOCUS_GAIN)
        assertTrue(world.playing)
        assertEquals(1, world.done.count { it == "resume" })
    }

    @Test
    fun delayedStartEventCannotReclaimFocusDuringACallHandover() {
        world.answer = AUDIOFOCUS_REQUEST_DELAYED
        start()
        world.answer = AUDIOFOCUS_REQUEST_GRANTED
        start()
        assertFalse(world.playing)
        assertEquals(1, world.done.count { it == "request" })

        focus.onCallRouteChanged(true)
        changed(AUDIOFOCUS_GAIN)
        assertFalse(world.playing)
        focus.onCallRouteChanged(false)
        assertTrue(world.playing)
        assertEquals(1, world.done.count { it == "resume" })
    }

    @Test
    fun lateTransientAfterExplicitPauseDoesNotBlockTheNextPlay() {
        start()
        world.playing = false
        focus.onListenerPause()
        changed(AUDIOFOCUS_LOSS_TRANSIENT)

        assertFalse(focus.resumeOnGain)
        assertFalse(focus.lostForAWhile)
        assertTrue(focus.requestBeforePlay())
        assertEquals(2, world.done.count { it == "request" })
        assertFalse("resume" in world.done)
    }

    @Test
    fun cancellationOfDelayedFocusRequiresNewPlayEvenIfGrantArrivesLate() {
        world.answer = AUDIOFOCUS_REQUEST_DELAYED
        start()
        focus.onListenerPause()
        changed(AUDIOFOCUS_GAIN)
        assertFalse(world.playing)
        assertFalse(focus.hasFocus)
        assertFalse(focus.resumeOnGain)

        world.answer = AUDIOFOCUS_REQUEST_GRANTED
        assertTrue(focus.requestBeforePlay())
        assertEquals(2, world.done.count { it == "request" })
    }

    @Test
    fun permanentLossCancelsADelayedRequestEvenWhenTheCallEnds() {
        world.answer = AUDIOFOCUS_REQUEST_DELAYED
        start()
        focus.onWantsToPlay(false)
        assertFalse("abandon" in world.done)
        focus.onCallRouteChanged(true)
        changed(AUDIOFOCUS_LOSS)
        assertFalse(focus.resumeOnGain)
        assertFalse("abandon" in world.done)

        focus.onCallRouteChanged(false)
        changed(AUDIOFOCUS_GAIN)
        assertFalse(world.playing)
        assertFalse("resume" in world.done)
        world.answer = AUDIOFOCUS_REQUEST_GRANTED
        assertTrue(focus.requestBeforePlay())
        assertEquals(2, world.done.count { it == "request" })
    }

    @Test
    fun aCallWithoutAnOutstandingRequestRequiresPlayAfterTheCall() {
        focus.onCallRouteChanged(true)
        assertFalse(focus.requestBeforePlay())
        start()
        assertFalse(world.playing)
        focus.onCallRouteChanged(false)
        assertFalse("request" in world.done)
        assertFalse("resume" in world.done)
        assertTrue(focus.requestBeforePlay())
        assertEquals(1, world.done.count { it == "request" })
    }

    @Test
    fun aLateAnswerPausesTheMusicUntilTheSoundComes() {
        world.answer = AUDIOFOCUS_REQUEST_DELAYED
        start()
        assertFalse(world.playing)
        changed(AUDIOFOCUS_GAIN)
        assertTrue(world.playing)
    }

    @Test
    fun theSoundIsAskedForOnceAndGivenBackWhenTheMusicStops() {
        start()
        start()
        assertEquals(1, world.done.count { it == "request" })
        world.playing = false
        focus.onWantsToPlay(false)
        assertEquals("abandon", world.done.last())
        assertFalse(focus.hasFocus)
    }

    @Test
    fun aLossWhileNothingPlaysPausesNothing() {
        changed(AUDIOFOCUS_LOSS_TRANSIENT)
        changed(AUDIOFOCUS_LOSS)
        assertFalse(world.done.any { it.startsWith("pause") })
        changed(AUDIOFOCUS_GAIN)
        assertFalse(world.playing)
    }

    @Test
    fun aPlayDuringAnAssistantWaitsForGainWithoutRequestingFocusAgain() {
        start()
        changed(AUDIOFOCUS_LOSS_TRANSIENT)
        world.done.clear()
        start()
        assertFalse(world.playing)
        assertFalse(focus.hasFocus)
        assertTrue(focus.lostForAWhile)
        assertFalse("request" in world.done)
        changed(AUDIOFOCUS_GAIN)
        assertTrue(world.playing)
        assertTrue(focus.hasFocus)
        assertFalse(focus.lostForAWhile)
    }

    @Test
    fun listenerPauseImmediatelyAbandonsFocusAndClearsTransientState() {
        start()
        world.done.clear()
        world.playing = false
        focus.onListenerPause()
        assertEquals("Listener pause must abandon focus immediately", listOf("duck false", "abandon"), world.done)
        assertFalse(focus.hasFocus)
        assertFalse(focus.resumeOnGain)
        assertFalse(focus.lostForAWhile)

        // Subsequent delayed onWantsToPlay(false) must be an idempotent no-op
        world.done.clear()
        focus.onWantsToPlay(false)
        assertTrue("Already abandoned focus must not double-abandon", world.done.isEmpty())

        // Listener pause while waiting on a transient interrupt also abandons focus immediately
        start()
        changed(AUDIOFOCUS_LOSS_TRANSIENT)
        assertTrue(focus.lostForAWhile)
        assertTrue(focus.resumeOnGain)
        world.done.clear()
        focus.onListenerPause()
        assertTrue("Listener pause during transient loss must abandon immediately", "abandon" in world.done)
        assertFalse(focus.resumeOnGain)
        assertFalse(focus.lostForAWhile)
    }

    @Test
    fun permanentLossClearsAllStateWithoutCallingAbandonAndNeverAutoResumes() {
        start()
        focus.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(focus.isDucked)
        world.done.clear()

        changed(AUDIOFOCUS_LOSS)

        assertFalse(world.playing)
        assertFalse(focus.hasFocus)
        assertFalse(focus.resumeOnGain)
        assertFalse(focus.lostForAWhile)
        assertFalse(focus.isDucked)
        assertTrue("pause FOCUS_LOST" in world.done)
        assertTrue("duck false" in world.done)
        assertFalse("OS already revoked focus on LOSS; must not call abandon()", "abandon" in world.done)

        // Later stray GAIN must not resume playback
        world.done.clear()
        changed(AUDIOFOCUS_GAIN)
        assertFalse(world.playing)
        assertFalse("resume" in world.done)
    }

    @Test
    fun transientLossWhileDuckedClearsDuckAndResumesCleanlyOnGain() {
        start()
        focus.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(focus.isDucked)
        world.done.clear()

        changed(AUDIOFOCUS_LOSS_TRANSIENT)

        assertFalse(world.playing)
        assertFalse(focus.isDucked)
        assertTrue(focus.resumeOnGain)
        assertTrue("duck false" in world.done)
        assertTrue("pause FOCUS_TRANSIENT" in world.done)

        changed(AUDIOFOCUS_GAIN)
        assertTrue(world.playing)
        assertFalse(focus.isDucked)
        assertFalse(focus.lastGainWasFromDuckOnly)
    }
}
