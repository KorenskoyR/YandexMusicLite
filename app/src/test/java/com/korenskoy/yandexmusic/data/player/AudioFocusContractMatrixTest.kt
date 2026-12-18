package com.korenskoy.yandexmusic.data.player

import android.app.Application
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioManager.AUDIOFOCUS_GAIN
import android.media.AudioManager.AUDIOFOCUS_LOSS
import android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
import android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
import android.media.AudioManager.AUDIOFOCUS_REQUEST_DELAYED
import android.media.AudioManager.AUDIOFOCUS_REQUEST_FAILED
import android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED
import android.media.MediaRecorder
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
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
import java.io.File

/**
 * Cartesian audio-focus contract matrix (PLAN 1.17.5 §1.2.3) covering:
 * - Sources: Navigator, HUD Speed Pro (USAGE_ASSISTANT without mic), Alice (VOICE_RECOGNITION),
 *   Incoming call, Outgoing call with SCO flicker, Other player.
 * - Head-unit architectures: Standard Android, Voyah/Twix LOSS, FYT/Teyes MCU, Geely/Flyme CarAudioService.
 * - Signals: CAN_DUCK, LOSS_TRANSIENT, LOSS, modeInCall, SCO.
 *
 * Also pins the single unified `setWillPauseWhenDucked(false)` decision in [MusicService]:
 * - On Android 8+ (and Geely/Flyme CarAudioService in #66), `setWillPauseWhenDucked(false)` keeps
 *   navigation/radar alerts (`GAIN_TRANSIENT_MAY_DUCK`) in the standard ducking contract instead of
 *   promising the OEM that this player will pause on duck (which risks CarAudioService converting
 *   MAY_DUCK into a pause or suppressing simultaneous playback).
 * - For Alice (#57), `AudioRecordingCallback` detects fresh unmuted external `VOICE_RECOGNITION`
 *   independently of whether the OS sends `CAN_DUCK` or `LOSS` and triggers `pauseForFocus(silent = true)`
 *   plus auto-resume; on OEM stacks (and Android 7.1) that still deliver `CAN_DUCK`, `FocusPolicy`
 *   checks `isAssistantActive()` (fresh unmuted `VOICE_RECOGNITION`) and pauses for Alice while strictly
 *   ducking for Navigator/HUD Speed Pro (`USAGE_ASSISTANT` without mic).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AudioFocusContractMatrixTest {

    enum class Source {
        NAVIGATOR,
        HUD_SPEED_PRO,
        ALICE,
        INCOMING_CALL,
        OUTGOING_CALL_SCO_FLICKER,
        OTHER_PLAYER
    }

    enum class Architecture {
        STANDARD_ANDROID,
        VOYAH_TWIX_LOSS,
        FYT_TEYES_MCU,
        GEELY_FLYME_CAR_AUDIO
    }

    enum class Signal {
        CAN_DUCK,
        LOSS_TRANSIENT,
        LOSS,
        MODE_IN_CALL,
        SCO
    }

    enum class ExpectedOutcome {
        DUCK_AND_KEEP_PLAYING,
        PAUSE_AND_AUTO_RESUME,
        PAUSE_AND_STAY_PAUSED
    }

    private class FakeWorld(
        private val watch: CallAndAssistantWatch,
        private val nowProvider: () -> Long
    ) : FocusPolicy.Actions {
        var playing = false
        var requestAnswer = AUDIOFOCUS_REQUEST_GRANTED
        var requestCount = 0
        var abandonCount = 0
        var resumeCount = 0
        var ducked = false
        val events = mutableListOf<String>()
        private val pendingCallbacks = mutableListOf<Pair<Long, () -> Unit>>()

        override fun request(): Int {
            requestCount++
            events += "request"
            return requestAnswer
        }

        override fun abandon() {
            abandonCount++
            events += "abandon"
        }

        override fun wantsToPlay(): Boolean = playing
        override fun isAssistantActive(): Boolean = watch.isAssistantActive()
        override fun isCallOrAssistantActive(): Boolean = watch.isCallOrAssistantActive()

        override fun pause(cause: StopCause) {
            playing = false
            events += "pause:$cause"
        }

        override fun resume() {
            playing = true
            resumeCount++
            events += "resume"
        }

        override fun duck(on: Boolean) {
            ducked = on
            events += "duck:$on"
        }

        override fun scheduleCallResumeFallback(delayMs: Long, action: () -> Unit) {
            pendingCallbacks += (nowProvider() + delayMs) to action
            events += "schedule_fallback:$delayMs"
        }

        override fun cancelCallResumeFallback() {
            if (pendingCallbacks.isNotEmpty()) {
                pendingCallbacks.clear()
                events += "cancel_fallback"
            }
        }

        fun runDueFallbacks() {
            while (true) {
                val now = nowProvider()
                val idx = pendingCallbacks.indexOfFirst { it.first <= now }
                if (idx < 0) break
                val (_, cb) = pendingCallbacks.removeAt(idx)
                cb()
            }
        }
    }

    private fun newHarness(autoWireWatchCallbacks: Boolean = true): Harness {
        val app: Application = ApplicationProvider.getApplicationContext()
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)
        var nowMs = 10_000L
        lateinit var policy: FocusPolicy
        lateinit var world: FakeWorld
        val watch = CallAndAssistantWatch(
            context = app,
            audioManager = null,
            scope = scope,
            ownSessionIdProvider = { 42 },
            isOwnVoiceListening = { false },
            shouldWatch = { world.playing || policy.isDucked },
            onInterruptStarted = {
                if (autoWireWatchCallbacks) policy.onExternalCallOrAssistantStarted(nowMs)
            },
            onInterruptEnded = { isAssistantOnly, durationMs ->
                if (autoWireWatchCallbacks) {
                    policy.onExternalCallOrAssistantEnded(isAssistantOnly = isAssistantOnly, durationMs = durationMs)
                }
            },
            nowProvider = { nowMs }
        )
        world = FakeWorld(watch) { nowMs }
        policy = FocusPolicy(world)
        world.playing = true
        policy.onWantsToPlay(true)
        world.events.clear()
        world.requestCount = 0
        return Harness(watch, world, policy, scope) { delta ->
            val target = nowMs + delta
            while (nowMs < target) {
                val step = minOf(50L, target - nowMs)
                nowMs += step
                scope.advanceTimeBy(step)
                scope.runCurrent()
                world.runDueFallbacks()
            }
        }
    }

    private class Harness(
        val watch: CallAndAssistantWatch,
        val world: FakeWorld,
        val policy: FocusPolicy,
        val scope: TestScope,
        val advance: (Long) -> Unit
    ) {
        fun setState(
            usages: List<Int> = emptyList(),
            recordings: List<RecordingSnapshot> = emptyList(),
            mode: Int = AudioManager.MODE_NORMAL,
            scoConnected: Boolean = false
        ) {
            watch.onPlaybackUsagesForTest(usages)
            watch.onRecordingsForTest(recordings)
            watch.onAudioModeForTest(mode)
            watch.onScoConnectedForTest(scoConnected)
        }
    }

    private fun expectedOutcome(source: Source, signal: Signal): ExpectedOutcome = when (signal) {
        Signal.MODE_IN_CALL, Signal.SCO, Signal.LOSS_TRANSIENT -> ExpectedOutcome.PAUSE_AND_AUTO_RESUME
        Signal.CAN_DUCK -> when (source) {
            Source.ALICE -> ExpectedOutcome.PAUSE_AND_AUTO_RESUME
            Source.NAVIGATOR,
            Source.HUD_SPEED_PRO,
            Source.INCOMING_CALL,
            Source.OUTGOING_CALL_SCO_FLICKER,
            Source.OTHER_PLAYER -> ExpectedOutcome.DUCK_AND_KEEP_PLAYING
        }
        Signal.LOSS -> when (source) {
            Source.ALICE,
            Source.INCOMING_CALL,
            Source.OUTGOING_CALL_SCO_FLICKER -> ExpectedOutcome.PAUSE_AND_AUTO_RESUME
            Source.NAVIGATOR,
            Source.HUD_SPEED_PRO,
            Source.OTHER_PLAYER -> ExpectedOutcome.PAUSE_AND_STAY_PAUSED
        }
    }

    @Test
    fun fullCartesianMatrixMatchesContract() {
        var executed = 0
        for (source in Source.entries) {
            for (arch in Architecture.entries) {
                for (signal in Signal.entries) {
                    executed++
                    val label = "$source x $arch x $signal"
                    // When testing Alice + CAN_DUCK/LOSS directly, keep the OS focus signal as the trigger
                    // (while CallAndAssistantWatch still provides real isAssistantActive/isCallOrAssistantActive).
                    val directFocusTrigger = source == Source.ALICE && (signal == Signal.CAN_DUCK || signal == Signal.LOSS)
                    val h = newHarness(autoWireWatchCallbacks = !directFocusTrigger)

                    when (source) {
                        Source.NAVIGATOR -> h.setState(
                            usages = listOf(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        )
                        Source.HUD_SPEED_PRO -> h.setState(
                            usages = listOf(CallAndAssistantWatch.USAGE_ASSISTANT)
                        )
                        Source.ALICE -> h.setState(
                            usages = listOf(CallAndAssistantWatch.USAGE_ASSISTANT),
                            recordings = listOf(
                                RecordingSnapshot(91, MediaRecorder.AudioSource.VOICE_RECOGNITION, isSilenced = false)
                            )
                        )
                        Source.INCOMING_CALL -> if (signal == Signal.LOSS) {
                            h.setState(
                                usages = listOf(AudioAttributes.USAGE_NOTIFICATION_RINGTONE),
                                mode = AudioManager.MODE_RINGTONE
                            )
                        }
                        Source.OUTGOING_CALL_SCO_FLICKER -> if (signal == Signal.LOSS) {
                            h.setState(
                                usages = listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING),
                                mode = AudioManager.MODE_IN_COMMUNICATION,
                                scoConnected = true
                            )
                        }
                        Source.OTHER_PLAYER -> h.setState(
                            usages = listOf(AudioAttributes.USAGE_MEDIA)
                        )
                    }

                    if (arch == Architecture.FYT_TEYES_MCU && signal == Signal.LOSS_TRANSIENT &&
                        (source == Source.INCOMING_CALL || source == Source.OUTGOING_CALL_SCO_FLICKER)
                    ) {
                        h.policy.recordUserDevicePause(10_000L)
                    }

                    when (signal) {
                        Signal.CAN_DUCK -> h.policy.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, nowMs = 10_000L)
                        Signal.LOSS_TRANSIENT -> h.policy.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT, nowMs = 10_000L)
                        Signal.LOSS -> h.policy.onFocusChange(AUDIOFOCUS_LOSS, nowMs = 10_000L)
                        Signal.MODE_IN_CALL -> h.setState(
                            usages = listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION),
                            mode = AudioManager.MODE_IN_CALL
                        )
                        Signal.SCO -> h.setState(
                            usages = listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION),
                            scoConnected = true
                        )
                    }

                    if (source == Source.OUTGOING_CALL_SCO_FLICKER && (signal == Signal.MODE_IN_CALL || signal == Signal.SCO)) {
                        val reqBeforeFlicker = h.world.requestCount
                        h.setState(
                            usages = listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING),
                            mode = AudioManager.MODE_NORMAL,
                            scoConnected = false
                        )
                        h.advance(900L)
                        assertFalse("$label: must stay paused across 900ms SCO flicker", h.world.playing)
                        assertEquals("$label: must not call request() during 900ms SCO flicker", reqBeforeFlicker, h.world.requestCount)
                        h.setState(
                            usages = listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION),
                            mode = if (signal == Signal.MODE_IN_CALL) AudioManager.MODE_IN_CALL else AudioManager.MODE_NORMAL,
                            scoConnected = signal == Signal.SCO
                        )
                    }

                    when (expectedOutcome(source, signal)) {
                        ExpectedOutcome.DUCK_AND_KEEP_PLAYING -> {
                            assertTrue("$label: must keep playing", h.world.playing)
                            assertTrue("$label: must duck", h.world.ducked && h.policy.isDucked)
                            assertFalse("$label: must not pause", h.world.events.any { it.startsWith("pause:") })
                            h.setState()
                            h.policy.onFocusChange(AUDIOFOCUS_GAIN, nowMs = 15_000L)
                            assertTrue("$label: stays playing after GAIN", h.world.playing)
                            assertFalse("$label: unducks after GAIN", h.world.ducked)
                        }
                        ExpectedOutcome.PAUSE_AND_AUTO_RESUME -> {
                            assertFalse("$label: must pause", h.world.playing)
                            assertTrue("$label: must arm resumeOnGain", h.policy.resumeOnGain)
                            assertEquals("$label: must never abandon during transient/call LOSS", 0, h.world.abandonCount)
                            h.setState()
                            if (arch == Architecture.VOYAH_TWIX_LOSS && !directFocusTrigger || signal == Signal.MODE_IN_CALL || signal == Signal.SCO) {
                                h.advance(CallAndAssistantWatch.END_DEBOUNCE_MS + FocusPolicy.CALL_GAIN_WAIT_MS + 100L)
                                if (!h.world.playing) {
                                    h.policy.onFocusChange(AUDIOFOCUS_GAIN, nowMs = 20_000L)
                                }
                            } else {
                                h.advance(CallAndAssistantWatch.END_DEBOUNCE_MS + 100L)
                                h.policy.onFocusChange(AUDIOFOCUS_GAIN, nowMs = 20_000L)
                            }
                            assertTrue("$label: must auto-resume after interruption ends", h.world.playing)
                        }
                        ExpectedOutcome.PAUSE_AND_STAY_PAUSED -> {
                            assertFalse("$label: must pause", h.world.playing)
                            assertFalse("$label: must not arm resumeOnGain", h.policy.resumeOnGain)
                            assertEquals("$label: must not call abandon on permanent LOSS", 0, h.world.abandonCount)
                            h.setState()
                            h.policy.onFocusChange(AUDIOFOCUS_GAIN, nowMs = 20_000L)
                            assertFalse("$label: must stay paused when another player took focus", h.world.playing)
                        }
                    }
                }
            }
        }
        assertEquals(6 * 4 * 5, executed)
    }

    @Test
    fun hudSpeedProUsageAssistantWithoutMicNeverCountsAsAssistantOrCall() {
        val h = newHarness()
        h.setState(usages = listOf(CallAndAssistantWatch.USAGE_ASSISTANT))
        assertFalse("USAGE_ASSISTANT without mic must NOT count as assistant (#66)", h.watch.isAssistantActive())
        assertFalse("USAGE_ASSISTANT without mic must NOT count as call/assistant (#66)", h.watch.isCallOrAssistantActive())

        h.policy.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(h.world.playing)
        assertTrue(h.world.ducked)
        assertFalse(h.world.events.any { it.startsWith("pause:") })

        h.world.events.clear()
        h.policy.onWantsToPlay(true)
        assertFalse(h.world.events.any { it.startsWith("pause:") })
    }

    @Test
    fun usageAssistantWithSilencedMicDoesNotCountAsAssistant() {
        val h = newHarness()
        h.setState(
            usages = listOf(CallAndAssistantWatch.USAGE_ASSISTANT),
            recordings = listOf(RecordingSnapshot(55, MediaRecorder.AudioSource.VOICE_RECOGNITION, isSilenced = true))
        )
        assertFalse(h.watch.isAssistantActive())
        assertFalse(h.watch.isCallOrAssistantActive())
        h.policy.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(h.world.playing)
        assertTrue(h.world.ducked)
    }

    @Test
    fun aliceFreshVoiceRecognitionTriggersSilentPauseAndAutoResumeWithoutFocusSignal() {
        val h = newHarness()
        h.setState(
            usages = listOf(CallAndAssistantWatch.USAGE_ASSISTANT),
            recordings = listOf(RecordingSnapshot(99, MediaRecorder.AudioSource.VOICE_RECOGNITION, isSilenced = false))
        )
        assertFalse("Alice fresh unmuted mic must pause playback (#57)", h.world.playing)
        assertTrue(h.policy.resumeOnGain)
        assertFalse("Alice must not duck", "duck:true" in h.world.events)

        h.setState(usages = emptyList(), recordings = emptyList())
        assertTrue("Alice end must auto-resume playback (#57)", h.world.playing)
    }

    @Test
    fun voiceCommunicationSignallingHoldsCallStateOnlyWithoutNavigationPlayback() {
        assertTrue(
            CallAndAssistantWatch.hasActiveCallPlayback(
                listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING),
                hasNavigationPlayback = false
            )
        )
        assertTrue(
            CallAndAssistantWatch.hasActiveCallPlayback(
                listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION),
                hasNavigationPlayback = false
            )
        )
        assertFalse(
            CallAndAssistantWatch.hasActiveCallPlayback(
                listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION, AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE),
                hasNavigationPlayback = true
            )
        )

        val h = newHarness()
        h.setState(usages = listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION))
        assertTrue("Playback usage alone must not pause music autonomously in MODE_NORMAL", h.world.playing)
        assertFalse(h.watch.isCallActive())

        // While an outgoing call is active and mode flickers back to NORMAL during ringback,
        // VOICE_COMMUNICATION_SIGNALLING keeps the call pause held.
        h.setState(
            usages = listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING),
            mode = AudioManager.MODE_IN_COMMUNICATION
        )
        assertFalse(h.world.playing)
        assertTrue(h.watch.isCallActive())
        h.setState(
            usages = listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING),
            mode = AudioManager.MODE_NORMAL
        )
        assertTrue("Call signalling playback must keep call pause held after call started", h.watch.isCallOrAssistantActive())
        h.advance(2_500L)
        assertFalse("Must stay paused while signalling playback is still active", h.world.playing)

        h.setState(usages = emptyList(), mode = AudioManager.MODE_NORMAL)
        h.advance(1_700L)
        assertFalse("Must not resume before 1800ms call debounce", h.world.playing)
        h.advance(200L)
        assertTrue("Must resume after 1800ms call debounce", h.world.playing)
    }

    @Test
    fun outgoingCallEndWaitsForSystemGainUpTo1500MsBeforeStealingFocus() {
        val h = newHarness()
        assertEquals(1_800L, CallAndAssistantWatch.END_DEBOUNCE_MS)
        assertEquals(1_500L, FocusPolicy.CALL_GAIN_WAIT_MS)

        h.policy.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT, nowMs = 10_000L)
        h.setState(scoConnected = true)
        assertFalse(h.world.playing)
        assertTrue(h.policy.lostForAWhile)

        h.setState(scoConnected = false)
        h.world.requestCount = 0
        h.advance(CallAndAssistantWatch.END_DEBOUNCE_MS)
        assertEquals(
            "Must wait for system AUDIOFOCUS_GAIN instead of immediately stealing focus from BT dialer",
            0,
            h.world.requestCount
        )
        assertFalse(h.world.playing)

        h.advance(600L)
        h.policy.onFocusChange(AUDIOFOCUS_GAIN, nowMs = 12_400L)
        assertTrue(h.world.playing)
        assertEquals("Should not steal focus when system returns GAIN within 1500ms", 0, h.world.requestCount)
        assertTrue("cancel_fallback" in h.world.events)

        // Second call where OEM dialer NEVER sends AUDIOFOCUS_GAIN: fallback fires at 1500ms.
        h.world.events.clear()
        h.policy.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT, nowMs = 20_000L)
        h.setState(scoConnected = true)
        h.setState(scoConnected = false)
        h.world.requestCount = 0
        h.advance(CallAndAssistantWatch.END_DEBOUNCE_MS + 1_400L)
        assertEquals(0, h.world.requestCount)
        h.advance(100L)
        assertEquals(1, h.world.requestCount)
        assertTrue(h.world.playing)
    }

    @Test
    fun outgoingCallEndFallbackDoesNotStealFocusIfUserPaused() {
        val h = newHarness()
        h.policy.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT, nowMs = 10_000L)
        h.setState(scoConnected = true)
        h.setState(scoConnected = false)
        h.advance(CallAndAssistantWatch.END_DEBOUNCE_MS + 500L)
        assertEquals(0, h.world.requestCount)

        h.policy.onListenerPause()
        h.advance(2_000L)
        assertEquals(0, h.world.requestCount)
        assertFalse(h.world.playing)
    }

    @Test
    fun musicServiceUsesSetWillPauseWhenDuckedFalseForUnifiedContract() {
        val serviceFile = File("src/main/java/com/korenskoy/yandexmusic/data/player/MusicService.kt")
            .takeIf { it.exists() }
            ?: File("app/src/main/java/com/korenskoy/yandexmusic/data/player/MusicService.kt")
        val source = serviceFile.readText()
        assertTrue(
            "MusicService must set .setWillPauseWhenDucked(false) so Geely/Flyme CarAudioService does not pause radar/nav alerts (#66)",
            source.contains(".setWillPauseWhenDucked(false)")
        )
        assertFalse(
            "MusicService must not call .setWillPauseWhenDucked(true)",
            source.contains(".setWillPauseWhenDucked(true)")
        )
    }

    @Test
    fun assistantEndWithDelayedOrFailedFocusRequestKeepsResumeArmed() {
        val h = newHarness()
        h.world.requestAnswer = AUDIOFOCUS_REQUEST_DELAYED
        h.setState(recordings = listOf(RecordingSnapshot(10, MediaRecorder.AudioSource.VOICE_RECOGNITION)))
        assertFalse(h.world.playing)
        h.setState(recordings = emptyList())
        assertTrue(h.policy.resumeOnGain)
        assertFalse(h.world.playing)
        h.world.requestAnswer = AUDIOFOCUS_REQUEST_FAILED
        h.policy.onFocusChange(AUDIOFOCUS_GAIN)
        assertTrue(h.world.playing)
    }
}
