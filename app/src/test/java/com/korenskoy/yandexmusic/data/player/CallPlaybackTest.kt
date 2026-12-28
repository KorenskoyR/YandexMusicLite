package com.korenskoy.yandexmusic.data.player

import android.app.Application
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioManager.AUDIOFOCUS_GAIN
import android.media.AudioManager.AUDIOFOCUS_LOSS
import android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
import android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
import android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED
import android.media.MediaRecorder
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CallPlaybackTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val scope = TestScope()
    private val bridge = AudioFocusBridge(app)
    private var playing = true
    private var requests = 0
    private var resumes = 0
    private var pauses = 0
    private val focus = FocusPolicy(object : FocusPolicy.Actions {
        override fun request(): Int {
            requests++
            return AUDIOFOCUS_REQUEST_GRANTED
        }
        override fun abandon() = Unit
        override fun wantsToPlay() = playing
        override fun pause(cause: StopCause) {
            pauses++
            playing = false
        }
        override fun resume() {
            resumes++
            playing = bridge.ensureFocusBeforePlay()
        }
        override fun duck(on: Boolean) = Unit
    })
    private val watch = CallAndAssistantWatch(
        context = app,
        audioManager = null,
        scope = scope,
        ownSessionIdProvider = { 12 },
        isOwnVoiceListening = { false },
        shouldWatch = { playing },
        onInterruptStarted = { assistant -> if (!assistant) focus.onCallRouteChanged(true) },
        onInterruptEnded = { assistant, _ -> if (!assistant) focus.onCallRouteChanged(false) }
    )

    init {
        bridge.attach(focus::requestBeforePlay, {}, {}, watch::isScoConnected) {
            if (watch.isCallActive()) focus.onCallRouteChanged(true)
        }
        focus.onWantsToPlay(true)
    }

    private fun withRegisteredWatch(block: (CallAndAssistantWatch) -> Unit) {
        val audio = app.getSystemService(AudioManager::class.java)
        val registered = CallAndAssistantWatch(
            context = app,
            audioManager = audio,
            scope = scope,
            ownSessionIdProvider = { 12 },
            isOwnVoiceListening = { false },
            shouldWatch = { playing },
            onInterruptStarted = { assistant -> if (!assistant) focus.onCallRouteChanged(true) },
            onInterruptEnded = { assistant, _ -> if (!assistant) focus.onCallRouteChanged(false) }
        )
        registered.start()
        registered.onPlaybackActivity(playing)
        try {
            scope.runCurrent()
            assertEquals(AudioManager.MODE_NORMAL, audio.mode)
            block(registered)
        } finally {
            registered.stop()
        }
    }

    @Test
    @Config(sdk = [28, 35])
    fun focusLogUsesTheDeliveredModeUntilAnExplicitRefresh() = withRegisteredWatch { monitor ->
        // The delivered mode and the system service can diverge while Android reroutes a call.
        monitor.onAudioModeForTest(AudioManager.MODE_RINGTONE)
        assertTrue(monitor.diagnosticSnapshot().contains("observedMode=RINGTONE"))
        assertTrue(monitor.isCallActive())
        assertEquals(1, pauses)
        assertEquals(0, resumes)
        monitor.refreshAudioMode()
        assertTrue(monitor.diagnosticSnapshot().contains("observedMode=NORMAL"))
        assertFalse(monitor.isCallActive())
        assertEquals(0, resumes)
    }

    @Test
    fun focusLogDoesNotReportAnUnobservedModeAsNormal() {
        assertTrue(watch.diagnosticSnapshot().contains("observedMode=UNKNOWN"))
    }

    @Test
    @Config(sdk = [28, 35])
    fun aSecondCallWithNoPlaybackOrModeCallbackStillPauses() = withRegisteredWatch { monitor ->
        val audio = app.getSystemService(AudioManager::class.java)
        // Advance the watchdog only. No main-looper delivery, SCO, focus or visible voice stream.
        repeat(2) { index ->
            audio.mode = AudioManager.MODE_IN_CALL
            scope.advanceTimeBy(1_500)
            assertFalse("Call ${index + 1} was missed", playing)
            assertEquals(index + 1, pauses)
            monitor.onPlaybackActivity(false)
            scope.advanceTimeBy(3_000)
            assertFalse(playing)
            audio.mode = AudioManager.MODE_NORMAL
            scope.advanceTimeBy(4_000)
            assertTrue("Call ${index + 1} left playback paused", playing)
            assertEquals(index + 1, resumes)
            monitor.onPlaybackActivity(true)
        }
        assertEquals(1, requests)
    }

    @Test
    fun silentModeChecksStopWhenPlaybackStopsAndCanBeRearmed() = withRegisteredWatch { monitor ->
        val audio = app.getSystemService(AudioManager::class.java)
        monitor.onPlaybackActivity(false)
        audio.mode = AudioManager.MODE_IN_CALL
        scope.advanceTimeBy(3_000)
        assertFalse(monitor.isCallActive())
        monitor.onPlaybackActivity(true)
        monitor.onPlaybackActivity(true)
        scope.advanceTimeBy(1_500)
        assertTrue(monitor.isCallActive())
        assertEquals(1, pauses)
        monitor.stop()
        scope.advanceTimeBy(5_000)
        assertFalse(monitor.isCallActive())
        assertEquals(0, resumes)
    }

    @Test
    fun recoveringAnUnannouncedCallCannotManufactureGain() = withRegisteredWatch {
        val audio = app.getSystemService(AudioManager::class.java)
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        scope.advanceTimeBy(1_500)
        assertFalse(playing)
        focus.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT)
        audio.mode = AudioManager.MODE_NORMAL
        scope.advanceTimeBy(5_000)
        assertFalse(playing)
        assertEquals(0, resumes)
        focus.onFocusChange(AUDIOFOCUS_GAIN)
        assertTrue(playing)
        assertEquals(1, resumes)
    }

    @Test
    fun missedNormalModeEventCannotLeaveTheNextCallBlocked() = withRegisteredWatch { monitor ->
        repeat(2) { index ->
            monitor.onAudioModeForTest(AudioManager.MODE_IN_CALL)
            assertFalse(playing)
            focus.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT)
            focus.onFocusChange(AUDIOFOCUS_GAIN)
            // Android already returned to NORMAL but the last mode callback did not arrive.
            scope.advanceTimeBy(4_000)
            assertTrue("A missing mode callback left call ${index + 1} paused", playing)
            assertEquals(index + 1, resumes)
        }
    }

    @Test
    @Config(sdk = [28, 35])
    fun missingLastPlaybackCallbackCannotHoldAFinishedCallForever() = withRegisteredWatch { monitor ->
        monitor.onAudioModeForTest(AudioManager.MODE_IN_COMMUNICATION)
        monitor.onPlaybackUsagesForTest(listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING))
        monitor.onAudioModeForTest(AudioManager.MODE_NORMAL)
        // The last callback still shows ringback. Android's current list is empty.
        scope.advanceTimeBy(CallAndAssistantWatch.END_DEBOUNCE_MS)
        assertFalse(playing)
        scope.advanceTimeBy(4_000)
        assertTrue("Stale ringback blocked the next track", playing)
        assertEquals(1, resumes)
    }

    @Test
    fun aDelayedModeListenerDoesNotHideTheSecondCallWhenVoiceAudioStarts() = withRegisteredWatch { monitor ->
        val audio = app.getSystemService(AudioManager::class.java)
        repeat(2) { index ->
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            // Deliver the playback change before the mode callback on the main looper.
            monitor.onPlaybackUsagesForTest(listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION))
            assertFalse(playing)
            scope.advanceTimeBy(4_000)
            assertFalse(playing)
            audio.mode = AudioManager.MODE_NORMAL
            monitor.onPlaybackUsagesForTest(emptyList())
            monitor.refreshAudioMode()
            scope.advanceTimeBy(3_000)
            assertTrue(playing)
            assertEquals(index + 1, resumes)
        }
    }

    @Test
    fun recheckMustRespectLiveRingbackScoAndMissingGain() = withRegisteredWatch { monitor ->
        val audio = shadowOf(app.getSystemService(AudioManager::class.java))
        val signal = AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING
        val attrs = AudioAttributes.Builder().setUsage(signal).build()
        monitor.onScoConnectedForTest(true)
        focus.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT)
        scope.advanceTimeBy(4_000)
        assertFalse(playing)
        audio.setActivePlaybackConfigurationsFor(listOf(attrs), false)
        monitor.onPlaybackUsagesForTest(listOf(signal))
        monitor.onScoConnectedForTest(false)
        scope.advanceTimeBy(5_000)
        assertFalse(playing)
        assertEquals(0, resumes)
        audio.setActivePlaybackConfigurationsFor(emptyList(), false)
        scope.advanceTimeBy(5_000)
        assertFalse(playing)
        focus.onFocusChange(AUDIOFOCUS_GAIN)
        assertTrue(playing)
        assertEquals(1, resumes)
    }

    @Test
    fun staleCallRecoveryNeverOverridesUserPauseOrPermanentLoss() = withRegisteredWatch { monitor ->
        monitor.onAudioModeForTest(AudioManager.MODE_IN_CALL)
        focus.onListenerPause()
        scope.advanceTimeBy(4_000)
        assertFalse(playing)
        playing = true
        assertTrue(focus.requestBeforePlay())
        monitor.onAudioModeForTest(AudioManager.MODE_IN_CALL)
        focus.onFocusChange(AUDIOFOCUS_LOSS)
        scope.advanceTimeBy(4_000)
        assertFalse(playing)
        assertEquals(0, resumes)
    }

    @Test
    fun liveSignallingAppearingDuringDisconnectDebounceStillHoldsPlayback() = withRegisteredWatch { monitor ->
        val audio = shadowOf(app.getSystemService(AudioManager::class.java))
        val signal = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING).build()
        monitor.onScoConnectedForTest(true)
        monitor.onScoConnectedForTest(false)
        scope.advanceTimeBy(1_200)
        // The system can start a new ringback before the playback callback reaches us.
        audio.setActivePlaybackConfigurationsFor(listOf(signal), false)
        scope.advanceTimeBy(4_000)
        assertFalse("Do not restart into the next call", playing)
        audio.setActivePlaybackConfigurationsFor(emptyList(), false)
        scope.advanceTimeBy(4_000)
        assertTrue(playing)
        assertEquals(1, resumes)
    }

    @Test
    fun stopWhileWaitingForAMissedCallbackCancelsRecovery() = withRegisteredWatch { monitor ->
        monitor.onAudioModeForTest(AudioManager.MODE_IN_CALL)
        monitor.stop()
        scope.advanceTimeBy(10_000)
        assertFalse(playing)
        assertEquals(0, resumes)
    }

    @Test
    fun bluetoothAutoplayIsBlockedWhileConfirmedRingbackOutlivesTheMode() {
        watch.onScoConnectedForTest(true)
        watch.onPlaybackUsagesForTest(listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING))
        watch.onScoConnectedForTest(false)
        scope.advanceTimeBy(8_000)
        assertTrue(watch.isCallActiveOrCooldown())
        assertFalse(playing)
    }

    private fun finishCall() {
        watch.onAudioModeForTest(AudioManager.MODE_NORMAL)
        watch.onScoConnectedForTest(false)
        scope.advanceTimeBy(CallAndAssistantWatch.END_DEBOUNCE_MS)
        scope.runCurrent()
    }

    @Test fun synchronousNextTrackDuringScoWaitsEvenIfThereWasAGap() {
        playing = false
        watch.onScoConnectedForTest(true)
        playing = true
        assertFalse(bridge.ensureFocusBeforePlay())
        assertFalse(playing)
        focus.onWantsToPlay(false)
        finishCall()
        assertTrue(playing)
        assertEquals(1, resumes)
        assertEquals(1, requests)
    }

    @Test fun delayedPlayCannotRestartMusicAfterHeadUnitRest() {
        bridge.releaseFocusAndSessionNow()
        assertFalse(bridge.ensureFocusBeforePlay())
        bridge.onHeadUnitAwake()
        assertTrue(bridge.ensureFocusBeforePlay())
    }

    @Test fun delayedStartCannotTakeBackTransientFocusFromAssistant() {
        focus.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT)
        focus.onWantsToPlay(true)
        assertFalse(bridge.ensureFocusBeforePlay())
        assertFalse(playing)
        assertEquals(1, requests)
        focus.onFocusChange(AUDIOFOCUS_GAIN)
        assertTrue(playing)
        assertEquals(1, resumes)
    }

    @Test fun navigationCannotEndConfirmedCallDuringScoHandover() {
        watch.onScoConnectedForTest(true)
        watch.onPlaybackUsagesForTest(listOf(
            AudioAttributes.USAGE_VOICE_COMMUNICATION, AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
        ))
        watch.onScoConnectedForTest(false)
        scope.advanceTimeBy(3_000)
        assertFalse(playing)
        watch.onPlaybackUsagesForTest(listOf(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE))
        scope.advanceTimeBy(CallAndAssistantWatch.END_DEBOUNCE_MS)
        scope.runCurrent()
        assertTrue(playing)
        assertEquals(1, resumes)
    }

    @Test
    fun gainBeforeScoDisconnectDoesNotConsumeResumeWhileBridgeStillBlocksIt() {
        focus.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT)
        watch.onScoConnectedForTest(true)
        focus.onFocusChange(AUDIOFOCUS_GAIN)
        assertFalse(playing)
        focus.onWantsToPlay(false) // service checks idle playback after 600 ms
        finishCall()
        assertTrue("Resume once the old call route is gone", playing)
        assertEquals(1, resumes)
        assertEquals(1, requests)
    }

    @Test
    fun confirmedCallPausesEvenWhenHeadUnitOnlyDucksAndFlickers() {
        focus.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(playing)
        watch.onAudioModeForTest(AudioManager.MODE_RINGTONE)
        assertFalse("Call mode must pause a ducked player", playing)
        watch.onAudioModeForTest(AudioManager.MODE_NORMAL)
        focus.onFocusChange(AUDIOFOCUS_GAIN)
        scope.advanceTimeBy(1_000)
        watch.onScoConnectedForTest(true)
        scope.advanceTimeBy(2_000)
        assertFalse(playing)
        assertEquals(0, resumes)
        finishCall()
        assertTrue(playing)
        assertEquals(1, pauses)
        assertEquals(1, resumes)
        assertEquals(1, requests)
    }

    @Test
    fun callModeWithoutFocusCallbacksWaitsForRingbackAndBlocksRacingPlay() {
        watch.onAudioModeForTest(AudioManager.MODE_IN_COMMUNICATION)
        watch.onPlaybackUsagesForTest(listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING))
        watch.onAudioModeForTest(AudioManager.MODE_NORMAL)
        scope.advanceTimeBy(3_000)
        assertFalse(playing)
        assertFalse(bridge.ensureFocusBeforePlay())
        focus.onWantsToPlay(false)
        watch.onPlaybackUsagesForTest(emptyList())
        scope.advanceTimeBy(CallAndAssistantWatch.END_DEBOUNCE_MS - 1)
        assertFalse(playing)
        scope.advanceTimeBy(1)
        scope.runCurrent()
        assertTrue(playing)
        assertEquals(1, resumes)
        assertEquals(1, requests)
    }

    @Test
    fun micAndPlaybackHintsAloneDoNotBecomePhoneCalls() {
        watch.onPlaybackUsagesForTest(listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION))
        watch.onRecordingsForTest(listOf(RecordingSnapshot(21, MediaRecorder.AudioSource.VOICE_RECOGNITION)))
        focus.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(focus.isDucked)
        watch.onRecordingsForTest(emptyList())
        focus.onFocusChange(AUDIOFOCUS_GAIN)
        assertTrue(playing)
        assertEquals(0, pauses)
        assertEquals(0, resumes)
    }

    @Test
    fun aCallDoesNotStartPreviouslyPausedPlayback() {
        playing = false
        focus.onListenerPause()
        watch.onScoConnectedForTest(true)
        finishCall()
        assertFalse(playing)
        assertEquals(0, resumes)
        assertEquals(1, requests)
    }

    @Test
    fun transientLossStillNeedsRealGainEvenAfterCallEnds() {
        watch.onScoConnectedForTest(true)
        focus.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT)
        finishCall()
        assertFalse(playing)
        focus.onFocusChange(AUDIOFOCUS_GAIN)
        assertTrue(playing)
        assertEquals(1, requests)
    }

    @Test
    fun explicitPauseCancelsAnEarlyGain() {
        focus.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT)
        watch.onScoConnectedForTest(true)
        focus.onFocusChange(AUDIOFOCUS_GAIN)
        focus.onListenerPause()
        finishCall()
        assertFalse(playing)
        assertEquals(0, resumes)
    }

    @Test
    fun permanentLossDuringCallDoesNotReturnToMusic() {
        watch.onScoConnectedForTest(true)
        focus.onFocusChange(AUDIOFOCUS_LOSS)
        finishCall()
        focus.onFocusChange(AUDIOFOCUS_GAIN)
        assertFalse(playing)
        assertEquals(0, resumes)
    }

    @Test
    fun promptAudioWithoutMedia3CommandsIsReportedOnceAndDoesNotPause() {
        val events = mutableListOf<FocusEvent>()
        watch.onPromptChanged = { events += it }
        val prompts = listOf(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE, AudioAttributes.USAGE_ASSISTANT)
        watch.onPlaybackUsagesForTest(prompts)
        watch.onPlaybackUsagesForTest(prompts)
        watch.onPlaybackUsagesForTest(emptyList())
        assertEquals(
            listOf(FocusEvent.NAV_AUDIO, FocusEvent.ASSISTANT_AUDIO, FocusEvent.NAV_END, FocusEvent.AUDIO_END),
            events
        )
        assertTrue(playing)
        assertFalse(focus.resumeOnGain)
    }
}
