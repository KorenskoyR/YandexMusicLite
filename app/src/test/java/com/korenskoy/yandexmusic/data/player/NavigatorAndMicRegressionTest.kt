package com.korenskoy.yandexmusic.data.player

import android.app.Application
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioManager.AUDIOFOCUS_GAIN
import android.media.AudioManager.AUDIOFOCUS_LOSS
import android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
import android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED
import android.media.MediaRecorder
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Regression suite for stock Media3 focus contract, Yandex Navigator / Maps guidance, background mics (DVR/hotword),
 * and Bluetooth SCO diagnostic observation. Heuristic CAN_DUCK/LOSS remapping is intentionally removed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NavigatorAndMicRegressionTest {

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
    fun navigatorPlaybackGuidanceNeverTriggersAssistantOrPause() {
        val usages = listOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        assertFalse(
            "Navigation guidance (including headrest channel on Teyes CC3L) must never count as assistant",
            CallAndAssistantWatch.shouldTreatPlaybackAsAssistant(usages, ownSessionId = 42)
        )
        assertTrue(
            "Active USAGE_ASSISTANT playback alongside a fresh assistant mic must trigger assistant pause even if navigation config exists (#57)",
            CallAndAssistantWatch.evaluateStrictAssistant(
                hasNavigationPlayback = true,
                hasAssistantPlayback = true,
                isFreshAssistantMic = true
            )
        )
        assertFalse(
            "Navigation guidance without USAGE_ASSISTANT playback must not trigger assistant pause",
            CallAndAssistantWatch.evaluateStrictAssistant(
                hasNavigationPlayback = true,
                hasAssistantPlayback = false,
                isFreshAssistantMic = true
            )
        )
    }

    @Test
    fun navigatorCanDuckWithGuidancePlaybackAlwaysDucksNeverPauses() {
        val world = FakeWorld()
        val policy = FocusPolicy(world)
        world.playing = true
        policy.onWantsToPlay(true)

        policy.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)

        assertTrue("Music must continue playing quietly while navigator speaks", world.playing)
        assertTrue("duck:true" in world.done)
        assertFalse("Must not pause on navigator CAN_DUCK", world.done.any { it.startsWith("pause:") })

        policy.onFocusChange(AUDIOFOCUS_GAIN)
        assertTrue(world.playing)
        assertTrue("duck:false" in world.done)
    }

    @Test
    fun navigatorWithAssistantTtsUsageOnCanDuckAlwaysDucksNeverPauses() {
        val world = FakeWorld()
        val policy = FocusPolicy(world)
        world.playing = true
        policy.onWantsToPlay(true)

        val isStrictAssistant = CallAndAssistantWatch.evaluateStrictAssistant(
            hasNavigationPlayback = false,
            hasAssistantPlayback = true,
            isFreshAssistantMic = false
        )
        assertFalse("Passive USAGE_ASSISTANT playback without fresh mic must not count as strict assistant", isStrictAssistant)

        policy.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)

        assertTrue("Music must duck and keep playing when navigator speaks with Alice TTS", world.playing)
        assertTrue("duck:true" in world.done)
        assertFalse(world.done.any { it.startsWith("pause:") })
    }

    @Test
    fun backgroundDvrMicAndVoiceCommunicationNeverTriggerAssistant() {
        val detector = AssistantMicDetector()
        detector.captureBaseline(emptySet())

        val dvrMic = listOf(RecordingSnapshot(sessionId = 101, audioSource = MediaRecorder.AudioSource.MIC))
        assertNull("Background DVR MIC must not trigger assistant detection", detector.onRecordingsChanged(dvrMic, ownVoiceSessionActive = false, nowMs = 1_000L))
        assertFalse(detector.isAssistantMicActive)

        val dvrRotatedSession = listOf(RecordingSnapshot(sessionId = 102, audioSource = MediaRecorder.AudioSource.MIC))
        assertNull("New DVR file segment sessionId must not pause music", detector.onRecordingsChanged(dvrRotatedSession, ownVoiceSessionActive = false, nowMs = 61_000L))

        val voiceCommMic = listOf(RecordingSnapshot(sessionId = 103, audioSource = MediaRecorder.AudioSource.VOICE_COMMUNICATION))
        assertNull("Background VOICE_COMMUNICATION recording must not trigger autonomous assistant pause", detector.onRecordingsChanged(voiceCommMic, ownVoiceSessionActive = false, nowMs = 62_000L))
        assertFalse(detector.isAssistantMicActive)
    }

    @Test
    fun staleVoiceRecognitionHotwordDoesNotPauseOnCanDuck() {
        val detector = AssistantMicDetector()
        detector.captureBaseline(emptySet())

        val hotword = listOf(RecordingSnapshot(sessionId = 200, audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION))
        val started = detector.onRecordingsChanged(hotword, ownVoiceSessionActive = false, nowMs = 1_000L)
        assertEquals(AssistantMicDetector.Event.AssistantStarted, started)

        // Fresh window (<= 3000ms) -> counts as fresh assistant mic
        assertTrue(detector.isFreshAssistantMic(nowMs = 2_500L, maxAgeMs = CallAndAssistantWatch.FRESH_MIC_WINDOW_MS))

        // Hotword lingering > 3000ms -> does NOT hijack CAN_DUCK into a pause
        assertFalse(detector.isFreshAssistantMic(nowMs = 4_500L, maxAgeMs = CallAndAssistantWatch.FRESH_MIC_WINDOW_MS))
    }

    @Test
    fun freshVoiceRecognitionMicDoesNotHijackCanDuckIntoPause() {
        val detector = AssistantMicDetector()
        detector.captureBaseline(emptySet())
        val alice = listOf(RecordingSnapshot(sessionId = 301, audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION))
        detector.onRecordingsChanged(alice, ownVoiceSessionActive = false, nowMs = 10_000L)
        assertTrue(detector.isFreshAssistantMic(nowMs = 11_000L, maxAgeMs = CallAndAssistantWatch.FRESH_MIC_WINDOW_MS))

        val world = FakeWorld()
        val policy = FocusPolicy(world)
        world.playing = true
        policy.onWantsToPlay(true)

        policy.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue("Stock contract must always duck on CAN_DUCK even with fresh mic", world.playing)
        assertTrue(policy.isDucked)
        assertTrue("duck:true" in world.done)
        assertFalse(world.done.any { it.startsWith("pause:") })

        policy.onFocusChange(AUDIOFOCUS_GAIN)
        assertTrue(world.playing)
        assertFalse(policy.isDucked)
        assertTrue("duck:false" in world.done)
    }

    @Test
    fun scoConnectingAloneDoesNotPauseOnlyConnectedDoes() {
        assertFalse(CallAndAssistantWatch.isScoCallConnected(AudioManager.SCO_AUDIO_STATE_CONNECTING))
        assertFalse(CallAndAssistantWatch.isScoCallConnected(AudioManager.SCO_AUDIO_STATE_DISCONNECTED))
        assertTrue(CallAndAssistantWatch.isScoCallConnected(AudioManager.SCO_AUDIO_STATE_CONNECTED))

        val app: Application = ApplicationProvider.getApplicationContext()
        val audioManager = app.getSystemService(AudioManager::class.java)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val events = mutableListOf<String>()
        val watch = CallAndAssistantWatch(
            context = app,
            audioManager = audioManager,
            scope = scope,
            ownSessionIdProvider = { 1 },
            isOwnVoiceListening = { false },
            shouldWatch = { true },
            onInterruptStarted = { isAssistantOnly -> events += "start:$isAssistantOnly" },
            onInterruptEnded = { isAssistantOnly, _ -> events += "end:$isAssistantOnly" }
        )
        watch.start()
        try {
            app.sendBroadcast(
                Intent(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED).putExtra(
                    AudioManager.EXTRA_SCO_AUDIO_STATE,
                    AudioManager.SCO_AUDIO_STATE_CONNECTING
                )
            )
            shadowOf(app.mainLooper).idle()
            assertTrue("SCO_CONNECTING alone must not pause music", events.isEmpty())

            app.sendBroadcast(
                Intent(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED).putExtra(
                    AudioManager.EXTRA_SCO_AUDIO_STATE,
                    AudioManager.SCO_AUDIO_STATE_CONNECTED
                )
            )
            shadowOf(app.mainLooper).idle()
            assertEquals(listOf("start:false"), events)
            assertTrue(watch.isCallActive())
        } finally {
            watch.stop()
            scope.cancel()
        }
    }

    @Test
    fun voiceCommunicationPlaybackConfigInNormalModeDoesNotFakeCall() {
        assertFalse(
            "USAGE_VOICE_COMMUNICATION playback alone in MODE_NORMAL must not count as assistant/call",
            CallAndAssistantWatch.shouldTreatPlaybackAsAssistant(
                listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION, AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING),
                ownSessionId = 42
            )
        )
        assertFalse(AudioFocusBridge.isCallAudioMode(AudioManager.MODE_NORMAL))
        assertTrue(AudioFocusBridge.isCallAudioMode(AudioManager.MODE_IN_CALL))
        assertTrue(AudioFocusBridge.isCallAudioMode(AudioManager.MODE_IN_COMMUNICATION))
    }

    @Test
    fun permanentLossAlwaysYieldsNeverRemappedToTransient() {
        val world = FakeWorld()
        val policy = FocusPolicy(world)
        world.playing = true
        policy.onWantsToPlay(true)
        world.done.clear()

        policy.onFocusChange(AUDIOFOCUS_LOSS)
        assertFalse(world.playing)
        assertFalse("Permanent LOSS must never arm resumeOnGain", policy.resumeOnGain)
        assertFalse("Permanent LOSS must clear lostForAWhile", policy.lostForAWhile)
        assertTrue("pause:FOCUS_LOST" in world.done)
        assertFalse("OS already revoked focus on LOSS; must not call abandon()", "abandon" in world.done)

        policy.onFocusChange(AUDIOFOCUS_GAIN)
        assertFalse("Must never auto-resume after permanent LOSS", world.playing)
    }

    @Test
    fun focusPolicyKeepsFocusWhileStartingNextTrack() {
        assertTrue(
            "Slow network track resolution (>600ms) while isStarting=true must keep audio focus",
            MusicServiceFocusRules.shouldHoldFocus(isPlaying = false, isStarting = true)
        )
        assertTrue(MusicServiceFocusRules.shouldHoldFocus(isPlaying = true, isStarting = false))
        assertFalse(MusicServiceFocusRules.shouldHoldFocus(isPlaying = false, isStarting = false))
    }
}
