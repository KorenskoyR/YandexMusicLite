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
 * TDD reproduction for audio focus, calls, Alice in Yandex Navigator & Issue #57 (Voyah/Twix):
 * - CAN_DUCK while an assistant/mic session is active pauses instead of ducking and resumes on gain;
 * - AUDIOFOCUS_LOSS during active call/assistant is treated as transient pause, without abandon();
 * - AVRCP/USER_DEVICE pause within 1.5s before TRANSIENT/call links into resumeOnGain = true;
 * - AssistantMicDetector ignores background baseline mics and own VoiceListening session,
 *   detects new external voice assistant mic and triggers auto-resume after < 30s end.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AudioFocusAndCallTest {

    private class FakeWorld : FocusPolicy.Actions {
        var playing = false
        var assistantActive = false
        var callOrAssistantActive = false
        var answer = AUDIOFOCUS_REQUEST_GRANTED
        val done = mutableListOf<String>()

        override fun request(): Int = answer.also { done += "request" }
        override fun abandon() { done += "abandon" }
        override fun wantsToPlay(): Boolean = playing
        override fun isAssistantActive(): Boolean = assistantActive
        override fun isCallOrAssistantActive(): Boolean = callOrAssistantActive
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
    fun canDuckWithActiveAssistantPausesInsteadOfDuckingAndResumesOnGain() {
        val world = FakeWorld()
        val policy = FocusPolicy(world)
        world.playing = true
        policy.onWantsToPlay(true)

        world.assistantActive = true
        world.callOrAssistantActive = true
        policy.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)

        assertFalse("Must pause instead of ducking when assistant is active", world.playing)
        assertTrue(policy.resumeOnGain)
        assertFalse("Must not duck when assistant mic is active", "duck:true" in world.done)

        world.assistantActive = false
        world.callOrAssistantActive = false
        policy.onFocusChange(AUDIOFOCUS_GAIN)

        assertTrue("Music must resume after assistant finishes", world.playing)
    }

    @Test
    fun permanentLossDuringCallOrAssistantIsTreatedAsTransientWithoutAbandon() {
        val world = FakeWorld()
        val policy = FocusPolicy(world)
        world.playing = true
        policy.onWantsToPlay(true)

        world.callOrAssistantActive = true
        policy.onFocusChange(AUDIOFOCUS_LOSS)

        assertFalse(world.playing)
        assertTrue("Must keep resumeOnGain during active call/assistant", policy.resumeOnGain)
        assertFalse("Must not abandon focus during Voyah/Twix call/assistant LOSS", "abandon" in world.done)

        world.callOrAssistantActive = false
        policy.onFocusChange(AUDIOFOCUS_GAIN)
        assertTrue("Music resumes after call/assistant", world.playing)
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
