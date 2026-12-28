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
 * Cartesian stock Media3 audio-focus contract matrix (Owner Decision A1):
 * - Both ExoPlayers keep `handleAudioFocus = false` so 3 s equal-power crossfade and 400 ms
 *   `switchSource` never send `AUDIOFOCUS_LOSS` to each other.
 * - `FocusPolicy` and `MusicService` follow the exact stock Media3 `AudioFocusManager` contract:
 *   - `AUDIOFOCUS_LOSS` (permanent): always pause (`StopCause.FOCUS_LOST`), drop standby, close EQ,
 *     clear `resumeOnGain` & `lostForAWhile`, never call `abandonAudioFocusRequest()`, never auto-resume.
 *   - `AUDIOFOCUS_LOSS_TRANSIENT`: pause (`StopCause.FOCUS_TRANSIENT`), arm `resumeOnGain`, and
 *     resume strictly when Android delivers `AUDIOFOCUS_GAIN` (zero proactive `requestAudioFocus()`).
 *   - `AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK`: always `duck(true)` (never converted into a pause).
 *   - `AUDIOFOCUS_GAIN`: unduck; resume if `resumeOnGain`, else abandon if `!wantsToPlay()`.
 *   - `onListenerPause()`: immediately abandon system focus and clear `resumeOnGain`/`lostForAWhile`.
 * - `CallAndAssistantWatch` is strictly passive (diagnostics + `isCallActiveOrCooldown()` + SCO state)
 *   and never hijacks focus, remaps `LOSS`/`CAN_DUCK`, or calls `request()`/`resume()`.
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
        LOSS
    }

    enum class ExpectedOutcome {
        DUCK_AND_KEEP_PLAYING,
        PAUSE_AND_RESUME_ON_GAIN,
        PAUSE_AND_STAY_PAUSED
    }

    private class FakeWorld : FocusPolicy.Actions {
        var playing = false
        var requestAnswer = AUDIOFOCUS_REQUEST_GRANTED
        var requestCount = 0
        var abandonCount = 0
        var resumeCount = 0
        var ducked = false
        val events = mutableListOf<String>()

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
    }

    private fun newHarness(): Harness {
        val app: Application = ApplicationProvider.getApplicationContext()
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)
        var nowMs = 10_000L
        val world = FakeWorld()
        val policy = FocusPolicy(world)
        val observed = mutableListOf<String>()
        val watch = CallAndAssistantWatch(
            context = app,
            audioManager = null,
            scope = scope,
            ownSessionIdProvider = { 42 },
            isOwnVoiceListening = { false },
            shouldWatch = { world.playing || policy.isDucked },
            onInterruptStarted = { isAssistantOnly -> observed += "start:$isAssistantOnly" },
            onInterruptEnded = { isAssistantOnly, _ -> observed += "end:$isAssistantOnly" },
            nowProvider = { nowMs }
        )
        world.playing = true
        policy.onWantsToPlay(true)
        world.events.clear()
        world.requestCount = 0
        return Harness(watch, world, policy, observed) { delta ->
            val target = nowMs + delta
            while (nowMs < target) {
                val step = minOf(50L, target - nowMs)
                nowMs += step
                scope.advanceTimeBy(step)
                scope.runCurrent()
            }
        }
    }

    private class Harness(
        val watch: CallAndAssistantWatch,
        val world: FakeWorld,
        val policy: FocusPolicy,
        val observed: MutableList<String>,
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

    private fun expectedOutcome(signal: Signal): ExpectedOutcome = when (signal) {
        Signal.CAN_DUCK -> ExpectedOutcome.DUCK_AND_KEEP_PLAYING
        Signal.LOSS_TRANSIENT -> ExpectedOutcome.PAUSE_AND_RESUME_ON_GAIN
        Signal.LOSS -> ExpectedOutcome.PAUSE_AND_STAY_PAUSED
    }

    @Test
    fun fullCartesianMatrixMatchesStockMedia3Contract() {
        var executed = 0
        for (source in Source.entries) {
            for (arch in Architecture.entries) {
                for (signal in Signal.entries) {
                    executed++
                    val label = "$source x $arch x $signal"
                    val h = newHarness()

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
                        Source.INCOMING_CALL -> h.setState(
                            usages = listOf(AudioAttributes.USAGE_NOTIFICATION_RINGTONE),
                            mode = AudioManager.MODE_RINGTONE
                        )
                        Source.OUTGOING_CALL_SCO_FLICKER -> h.setState(
                            usages = listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING),
                            mode = AudioManager.MODE_IN_COMMUNICATION,
                            scoConnected = true
                        )
                        Source.OTHER_PLAYER -> h.setState(
                            usages = listOf(AudioAttributes.USAGE_MEDIA)
                        )
                    }

                    // Passive CallAndAssistantWatch alone must never pause playback or steal focus
                    assertTrue("$label: passive watch must never pause music", h.world.playing)
                    assertEquals("$label: passive watch must never request focus", 0, h.world.requestCount)

                    when (signal) {
                        Signal.CAN_DUCK -> h.policy.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, nowMs = 10_000L)
                        Signal.LOSS_TRANSIENT -> h.policy.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT, nowMs = 10_000L)
                        Signal.LOSS -> h.policy.onFocusChange(AUDIOFOCUS_LOSS, nowMs = 10_000L)
                    }

                    when (expectedOutcome(signal)) {
                        ExpectedOutcome.DUCK_AND_KEEP_PLAYING -> {
                            assertTrue("$label: must keep playing on CAN_DUCK", h.world.playing)
                            assertTrue("$label: must duck on CAN_DUCK", h.world.ducked && h.policy.isDucked)
                            assertFalse("$label: must never pause on CAN_DUCK", h.world.events.any { it.startsWith("pause:") })
                            h.setState()
                            h.policy.onFocusChange(AUDIOFOCUS_GAIN, nowMs = 15_000L)
                            assertTrue("$label: stays playing after GAIN", h.world.playing)
                            assertFalse("$label: unducks after GAIN", h.world.ducked)
                            assertTrue("$label: marks duck-only GAIN", h.policy.lastGainWasFromDuckOnly)
                        }
                        ExpectedOutcome.PAUSE_AND_RESUME_ON_GAIN -> {
                            assertFalse("$label: must pause on LOSS_TRANSIENT", h.world.playing)
                            assertTrue("$label: must arm resumeOnGain", h.policy.resumeOnGain)
                            assertTrue("$label: must set lostForAWhile", h.policy.lostForAWhile)
                            assertEquals("$label: must not abandon during transient loss", 0, h.world.abandonCount)
                            // Even after call/mic ends and debounce elapses, must NOT proactively request/resume
                            h.setState()
                            h.advance(CallAndAssistantWatch.END_DEBOUNCE_MS + 2_000L)
                            assertFalse("$label: must wait for OS GAIN, never resume proactively", h.world.playing)
                            assertEquals("$label: must never steal focus proactively", 0, h.world.requestCount)
                            h.policy.onFocusChange(AUDIOFOCUS_GAIN, nowMs = 20_000L)
                            assertTrue("$label: must resume on OS GAIN", h.world.playing)
                            assertEquals("$label: still zero proactive request() calls", 0, h.world.requestCount)
                        }
                        ExpectedOutcome.PAUSE_AND_STAY_PAUSED -> {
                            assertFalse("$label: must pause on permanent LOSS", h.world.playing)
                            assertFalse("$label: must never arm resumeOnGain on LOSS", h.policy.resumeOnGain)
                            assertFalse("$label: must clear lostForAWhile on LOSS", h.policy.lostForAWhile)
                            assertTrue("$label: must record FOCUS_LOST", "pause:FOCUS_LOST" in h.world.events)
                            assertEquals("$label: must not call abandon() on permanent LOSS", 0, h.world.abandonCount)
                            h.setState()
                            h.advance(CallAndAssistantWatch.END_DEBOUNCE_MS + 2_000L)
                            assertFalse("$label: must never resume when call/mic ends after LOSS", h.world.playing)
                            assertEquals("$label: must never call request() after LOSS", 0, h.world.requestCount)
                            h.policy.onFocusChange(AUDIOFOCUS_GAIN, nowMs = 20_000L)
                            assertFalse("$label: must stay paused even if stray GAIN arrives after LOSS", h.world.playing)
                        }
                    }
                }
            }
        }
        assertEquals(6 * 4 * 3, executed)
    }

    @Test
    fun hudSpeedProUsageAssistantWithoutMicDucksAndNeverPauses() {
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
    fun passiveCallWatchProvidesDiagnosticsAndCooldownWithoutTouchingFocus() {
        val h = newHarness()
        assertTrue(
            CallAndAssistantWatch.hasActiveCallPlayback(
                listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING),
                hasNavigationPlayback = false
            )
        )
        assertFalse(
            CallAndAssistantWatch.hasActiveCallPlayback(
                listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION, AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE),
                hasNavigationPlayback = true
            )
        )

        h.setState(
            usages = listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION),
            mode = AudioManager.MODE_IN_CALL,
            scoConnected = true
        )
        assertTrue(h.watch.isCallActive())
        assertTrue(h.watch.isScoConnected())
        assertTrue(h.watch.isCallActiveOrCooldown())
        assertTrue(h.watch.diagnosticSnapshot().contains("sco=true"))
        assertTrue("Passive watch must not pause playback on its own", h.world.playing)

        h.setState(usages = emptyList(), mode = AudioManager.MODE_NORMAL, scoConnected = false)
        assertTrue("Call cooldown must remain active right after call ends", h.watch.isCallActiveOrCooldown())
        h.advance(CallAndAssistantWatch.END_DEBOUNCE_MS + 100L)
        assertEquals(0, h.world.requestCount)
        assertEquals(0, h.world.resumeCount)
    }

    @Test
    fun delayedAndFailedFocusRequestsFollowStockContract() {
        val h = newHarness()
        h.policy.onListenerPause()
        assertEquals("Listener pause must abandon immediately", 1, h.world.abandonCount)

        h.world.requestAnswer = AUDIOFOCUS_REQUEST_DELAYED
        h.world.playing = true
        h.policy.onWantsToPlay(true)
        assertFalse(h.world.playing)
        assertTrue(h.policy.resumeOnGain)
        assertTrue("pause:FOCUS_DENIED" in h.world.events)

        h.world.requestAnswer = AUDIOFOCUS_REQUEST_FAILED
        h.policy.onFocusChange(AUDIOFOCUS_GAIN)
        assertTrue(h.world.playing)
        assertFalse(h.policy.resumeOnGain)
    }

    @Test
    fun ownerDecisionA1ArchitectureContractIsPinnedInSources() {
        fun readSrc(rel: String): String =
            (File("src/main/java/com/korenskoy/yandexmusic/$rel").takeIf { it.exists() }
                ?: File("app/src/main/java/com/korenskoy/yandexmusic/$rel")).readText()

        val playerModule = readSrc("di/PlayerModule.kt")
        assertTrue(
            "PlayerModule must keep handleAudioFocus = false on both ExoPlayers so 3s crossfade/switchSource never conflict",
            playerModule.contains("/* handleAudioFocus= */ false")
        )
        assertFalse(
            "PlayerModule must never enable handleAudioFocus = true on dual ExoPlayers",
            playerModule.contains("/* handleAudioFocus= */ true")
        )

        val musicService = readSrc("data/player/MusicService.kt")
        val sharedFocus = readSrc("data/player/Media3PlaybackFocus.kt")
        assertFalse("No parallel Android request", musicService.contains("requestAudioFocus("))
        assertFalse("No parallel Android callback", musicService.contains("OnAudioFocusChangeListener"))
        assertTrue("The shared output uses the Media3 manager", sharedFocus.contains("AudioFocusManager("))
        assertTrue("Media3 must use music attributes for ducking", sharedFocus.contains("C.AUDIO_CONTENT_TYPE_MUSIC"))
        assertTrue("Both players must use the same attributes", playerModule.contains("Media3PlaybackFocus.musicAttributes"))
        assertFalse(
            "MusicService must never let CallAndAssistantWatch drive focus via onExternalCallOrAssistantStarted",
            musicService.contains("onExternalCallOrAssistantStarted")
        )
        assertFalse(
            "MusicService must never let CallAndAssistantWatch steal focus via onExternalCallOrAssistantEnded",
            musicService.contains("onExternalCallOrAssistantEnded")
        )
        assertFalse(
            "MusicService must never use equalizer.announce(force = true) (#59)",
            musicService.contains("equalizer.announce(force = true)")
        )
        val focusLostBranch = musicService.substringAfter("if (cause == StopCause.FOCUS_LOST)").substringBefore("} else {")
        assertTrue("Permanent FOCUS_LOST must close equalizer immediately", focusLostBranch.contains("equalizer.close()"))
        assertTrue("Permanent FOCUS_LOST must drop standby immediately", focusLostBranch.contains("playerRepository.dropStandby()"))
        val listenerPauseBlock = musicService.substringAfter("playbackController.listenerPauses.collect").substringBefore("if (Build.VERSION.SDK_INT")
        assertTrue("listenerPauses must cancel focusAbandonJob before immediate abandon", listenerPauseBlock.contains("focusAbandonJob?.cancel()"))
        assertTrue("listenerPauses must call focus.onListenerPause()", listenerPauseBlock.contains("focus.onListenerPause()"))

        val focusPolicy = readSrc("data/player/FocusPolicy.kt")
        assertFalse("FocusPolicy must not contain isAssistantActive heuristic", focusPolicy.contains("isAssistantActive"))
        assertFalse("FocusPolicy must not contain isCallOrAssistantActive heuristic", focusPolicy.contains("isCallOrAssistantActive"))
        assertFalse("FocusPolicy must not contain onExternalCallOrAssistantStarted", focusPolicy.contains("onExternalCallOrAssistantStarted"))
        assertFalse("FocusPolicy must not contain onExternalCallOrAssistantEnded", focusPolicy.contains("onExternalCallOrAssistantEnded"))
        assertFalse("FocusPolicy must not contain scheduleCallResumeFallback", focusPolicy.contains("scheduleCallResumeFallback"))
    }
}
