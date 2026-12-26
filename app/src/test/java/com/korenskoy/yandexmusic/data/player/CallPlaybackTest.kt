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
        bridge.attach(focus::requestBeforePlay, {}, {}, watch::isScoConnected)
        focus.onWantsToPlay(true)
    }

    private fun finishCall() {
        watch.onAudioModeForTest(AudioManager.MODE_NORMAL)
        watch.onScoConnectedForTest(false)
        scope.advanceTimeBy(CallAndAssistantWatch.END_DEBOUNCE_MS)
        scope.runCurrent()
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
}
