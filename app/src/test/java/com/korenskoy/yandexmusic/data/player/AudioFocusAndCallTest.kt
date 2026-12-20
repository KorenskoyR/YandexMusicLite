package com.korenskoy.yandexmusic.data.player

import android.app.Application
import android.media.AudioManager.AUDIOFOCUS_GAIN
import android.media.AudioManager.AUDIOFOCUS_LOSS
import android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
import android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
import android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED
import android.media.MediaRecorder
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Stock Media3-aligned audio-focus contract tests:
 * - CAN_DUCK always ducks (never remaps to pause via assistant/mic heuristics);
 * - AUDIOFOCUS_LOSS always pauses permanently without calling abandon() and never auto-resumes;
 * - AUDIOFOCUS_LOSS_TRANSIENT pauses and resumes strictly on AUDIOFOCUS_GAIN;
 * - AVRCP/USER_DEVICE pause within 1.5s before TRANSIENT can arm resumeOnGain when still holding focus;
 * - AssistantMicDetector remains accurate for diagnostic snapshots without hijacking audio focus.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AudioFocusAndCallTest {

    private class FakeWorld : FocusPolicy.Actions {
        var playing = false
        var answer = AUDIOFOCUS_REQUEST_GRANTED
        val done = mutableListOf<String>()

        override fun request(): Int = answer.also { done += "request" }
        override fun abandon() { done += "abandon" }
        override fun wantsToPlay(): Boolean = playing
        override fun pause(cause: StopCause) {
            playing = false
            done += "pause:$cause"
        }
        override fun resume() {
            playing = true
            done += "resume"
        }
        override fun duck(on: Boolean) {
            done += "duck:$on"
        }
    }

    @Test
    fun canDuckAlwaysDucksAndUnducksWithoutPausing() {
        val world = FakeWorld()
        val policy = FocusPolicy(world)
        world.playing = true
        policy.onWantsToPlay(true)

        policy.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)

        assertTrue("Stock contract always ducks on CAN_DUCK", world.playing)
        assertTrue(policy.isDucked)
        assertFalse(policy.resumeOnGain)
        assertTrue("duck:true" in world.done)
        assertFalse("CAN_DUCK must never pause", world.done.any { it.startsWith("pause:") })

        policy.onFocusChange(AUDIOFOCUS_GAIN)

        assertTrue(world.playing)
        assertFalse(policy.isDucked)
        assertTrue(policy.lastGainWasFromDuckOnly)
        assertTrue("duck:false" in world.done)
    }

    @Test
    fun permanentLossAlwaysPausesWithoutAbandonAndNeverAutoResumes() {
        val world = FakeWorld()
        val policy = FocusPolicy(world)
        world.playing = true
        policy.onWantsToPlay(true)
        world.done.clear()

        policy.onFocusChange(AUDIOFOCUS_LOSS)

        assertFalse(world.playing)
        assertFalse("Permanent LOSS must clear resumeOnGain", policy.resumeOnGain)
        assertFalse("Permanent LOSS must clear lostForAWhile", policy.lostForAWhile)
        assertFalse("Permanent LOSS must clear hasFocus", policy.hasFocus)
        assertTrue("pause:FOCUS_LOST" in world.done)
        assertFalse("OS already revoked focus on LOSS; must not call abandon()", "abandon" in world.done)

        policy.onFocusChange(AUDIOFOCUS_GAIN)
        assertFalse("Must not auto-resume after permanent LOSS", world.playing)
        assertFalse("resume" in world.done)
    }

    @Test
    fun transientCallLossResumesOnlyOnSystemAudioFocusGain() {
        val world = FakeWorld()
        val policy = FocusPolicy(world)
        world.playing = true
        policy.onWantsToPlay(true)
        world.done.clear()

        policy.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT)
        assertFalse(world.playing)
        assertTrue(policy.resumeOnGain)
        assertTrue(policy.lostForAWhile)
        assertTrue("pause:FOCUS_TRANSIENT" in world.done)
        assertFalse("Must keep place in focus stack during transient loss", "abandon" in world.done)

        policy.onFocusChange(AUDIOFOCUS_GAIN)
        assertTrue(world.playing)
        assertFalse(policy.resumeOnGain)
        assertFalse(policy.lostForAWhile)
        assertEquals("Must not proactively call request() on transient GAIN", 0, world.done.count { it == "request" })
    }

    @Test
    fun avrcpUserDevicePauseShortlyBeforeCallLinksIntoResumeOnGain() {
        val world = FakeWorld()
        val policy = FocusPolicy(world)
        world.playing = true
        policy.onWantsToPlay(true)

        // Car unit sends AVRCP pause right before SCO/focus loss
        world.playing = false
        policy.recordUserDevicePause(nowMs = 10_000L)
        policy.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT, nowMs = 10_800L)

        assertTrue("Transient loss within 1.5s of AVRCP pause must arm resumeOnGain", policy.resumeOnGain)
        policy.onFocusChange(AUDIOFOCUS_GAIN, nowMs = 20_000L)
        assertTrue(world.playing)
    }

    @Test
    fun assistantMicDetectorIgnoresBaselineAndOwnSessionAndDetectsExternalAssistant() {
        val detector = AssistantMicDetector()
        // Baseline background service mic active since startup
        detector.captureBaseline(setOf(5))

        val baselineOnly = listOf(RecordingSnapshot(sessionId = 5, audioSource = MediaRecorder.AudioSource.MIC))
        assertNull("Existing baseline mic must not pause music", detector.onRecordingsChanged(baselineOnly, ownVoiceSessionActive = false, nowMs = 1_000L))

        val ownVoice = baselineOnly + RecordingSnapshot(sessionId = 12, audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION)
        assertNull("App's own VoiceListeningWindow mic must not trigger assistant detection", detector.onRecordingsChanged(ownVoice, ownVoiceSessionActive = true, nowMs = 2_000L))

        val aliceMic = baselineOnly + RecordingSnapshot(sessionId = 33, audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION)
        val started = detector.onRecordingsChanged(aliceMic, ownVoiceSessionActive = false, nowMs = 3_000L)
        assertEquals(AssistantMicDetector.Event.AssistantStarted, started)

        val ended = detector.onRecordingsChanged(baselineOnly, ownVoiceSessionActive = false, nowMs = 8_500L)
        assertTrue(ended is AssistantMicDetector.Event.AssistantEnded && ended.durationMs == 5_500L)
    }

    @Test
    fun playbackWakeLockTracksActivePlayback() {
        val app: Application = ApplicationProvider.getApplicationContext()
        val helper = PlaybackWakeLockHelper(app)
        assertFalse(helper.isPlaybackWakeLockHeld())
        helper.setPlaying(true)
        assertTrue(helper.isPlaybackWakeLockHeld())
        helper.setPlaying(false)
        assertFalse(helper.isPlaybackWakeLockHeld())
    }
}
