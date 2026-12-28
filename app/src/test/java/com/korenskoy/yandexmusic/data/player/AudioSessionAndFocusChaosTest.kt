package com.korenskoy.yandexmusic.data.player

import android.app.Application
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioManager.AUDIOFOCUS_GAIN
import android.media.AudioManager.AUDIOFOCUS_LOSS
import android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
import android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
import android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED
import android.os.BatteryManager
import android.media.audiofx.AudioEffect
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.start.WakeRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AudioSessionAndFocusChaosTest {

    private class FakeWorld : FocusPolicy.Actions {
        var playing = false
        var outputInterruptedRecently = false
        var answer = AUDIOFOCUS_REQUEST_GRANTED
        val actions = mutableListOf<String>()

        override fun request(): Int = answer.also { actions += "request" }
        override fun abandon() {
            actions += "abandon"
        }
        override fun wantsToPlay(): Boolean = playing
        override fun wasRecentlyInterruptedByOutput(): Boolean = outputInterruptedRecently
        override fun pause(cause: StopCause) {
            playing = false
            actions += "pause:$cause"
        }
        override fun resume() {
            playing = true
            actions += "resume"
        }
        override fun duck(on: Boolean) {
            actions += "duck:$on"
        }
    }

    @Test
    fun permanentLossDuringOutputChangeCancelsBluetoothRecovery() {
        val world = FakeWorld()
        val policy = FocusPolicy(world)
        world.playing = true
        policy.onWantsToPlay(true)
        world.playing = false
        world.outputInterruptedRecently = true
        policy.onFocusChange(AUDIOFOCUS_LOSS)
        assertTrue("A disconnected output must not resume after LOSS", "pause:FOCUS_LOST" in world.actions)
    }

    @Test
    fun reconnectMustNotTakeSoundFromAnotherPlayer() {
        assertFalse(BluetoothAutoplayRules.canResumeBlip(
            AudioManager.MODE_NORMAL, canStartPlayback = true, externalMusicActive = true
        ))
    }

    @Test
    fun sleepTimerCannotBeUndoneByBluetoothReconnect() {
        assertFalse(BluetoothAutoplayRules.canAutoPlay(
            isBluetooth = true, autoplayEnabled = true, canStartPlayback = true,
            audioMode = AudioManager.MODE_NORMAL, externalMusicActive = false,
            lastStopCause = StopCause.SLEEP_TIMER
        ))
    }

    @Test
    fun permanentFocusLossAbandonsSessionImmediatelyForOtherPlayer() {
        val world = FakeWorld()
        val policy = FocusPolicy(world)
        world.playing = true
        policy.onWantsToPlay(true)
        assertTrue(policy.hasFocus)

        policy.onFocusChange(AUDIOFOCUS_LOSS)

        assertFalse(policy.hasFocus)
        assertFalse(world.playing)
        assertFalse("AUDIOFOCUS_LOSS was already revoked by Android; must not call abandon()", "abandon" in world.actions)
    }

    @Test
    fun transientDuckDoesNotLookLikePauseLossAndMarksGainAsDuckOnly() {
        val world = FakeWorld()
        val policy = FocusPolicy(world)
        world.playing = true
        policy.onWantsToPlay(true)

        policy.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(policy.isDucked)
        assertTrue("duck:true" in world.actions)
        assertTrue(world.playing)

        policy.onFocusChange(AUDIOFOCUS_GAIN)
        assertFalse(policy.isDucked)
        assertTrue(policy.lastGainWasFromDuckOnly)
        assertTrue("duck:false" in world.actions)
        assertFalse("Duck end must not emit resume()", "resume" in world.actions)
    }

    @Test
    fun outputGoneBeforeCallStillResumesMusicAfterCallEnds() {
        val world = FakeWorld()
        val policy = FocusPolicy(world)
        world.playing = true
        policy.onWantsToPlay(true)

        // Race: A2DP switches to HFP causing OUTPUT_GONE pause milliseconds before AUDIOFOCUS_LOSS_TRANSIENT
        world.playing = false
        world.outputInterruptedRecently = true

        policy.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT)
        assertTrue("resumeOnGain must be armed when output dropped right before focus loss", policy.resumeOnGain)

        policy.onFocusChange(AUDIOFOCUS_GAIN)
        assertTrue("Music must resume after call ends", world.playing)
    }

    @Test
    fun equalizerCloseResetsRepeatWindowAndLateSessionIdIsAdopted() {
        val app: Application = ApplicationProvider.getApplicationContext()
        var clock = 10_000L
        val equalizer = SystemEqualizer(app, audioSessionId = 0, now = { clock })

        // Session ID 0 is ignored initially; when ExoPlayer allocates real ID it announces cleanly
        equalizer.announce()
        equalizer.updateSessionId(42)
        equalizer.announce()
        clock += 200L
        equalizer.close()
        clock += 200L
        equalizer.announce()

        val opened = shadowOf(app).broadcastIntents.count {
            it.action == AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION &&
                it.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, 0) == 42
        }
        val closed = shadowOf(app).broadcastIntents.count {
            it.action == AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION &&
                it.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, 0) == 42
        }
        assertEquals(1, closed)
        assertEquals("Re-announce right after close() must not be dropped by REPEAT_WINDOW_MS", 2, opened)
    }

    @Test
    fun bluetoothOutputsExcludeScoAndBlockAutoplayDuringCallsOrOtherPlayers() {
        assertFalse(
            "HFP SCO call channel must not trigger BluetoothAutoplay or blip resume",
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO in BluetoothAutoplay.BLUETOOTH_OUTPUTS
        )
        assertFalse(
            "HFP SCO must not be in PERSONAL_OUTPUTS",
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO in BluetoothAutoplay.PERSONAL_OUTPUTS
        )
        assertTrue(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP in BluetoothAutoplay.BLUETOOTH_OUTPUTS)

        assertFalse(BluetoothAutoplayRules.canResumeBlip(AudioManager.MODE_IN_CALL, canStartPlayback = true, externalMusicActive = false))
        assertFalse(BluetoothAutoplayRules.canResumeBlip(AudioManager.MODE_RINGTONE, canStartPlayback = true, externalMusicActive = false))
        assertTrue(BluetoothAutoplayRules.canResumeBlip(AudioManager.MODE_NORMAL, canStartPlayback = true, externalMusicActive = false))

        assertFalse(
            BluetoothAutoplayRules.canAutoPlay(
                isBluetooth = true,
                autoplayEnabled = true,
                canStartPlayback = true,
                audioMode = AudioManager.MODE_IN_COMMUNICATION,
                externalMusicActive = false,
                lastStopCause = null
            )
        )
        assertFalse(
            BluetoothAutoplayRules.canAutoPlay(
                isBluetooth = true,
                autoplayEnabled = true,
                canStartPlayback = true,
                audioMode = AudioManager.MODE_NORMAL,
                externalMusicActive = true,
                lastStopCause = null
            )
        )
        assertFalse(
            BluetoothAutoplayRules.canAutoPlay(
                isBluetooth = true,
                autoplayEnabled = true,
                canStartPlayback = true,
                audioMode = AudioManager.MODE_NORMAL,
                externalMusicActive = false,
                lastStopCause = StopCause.FOCUS_LOST
            )
        )
        assertFalse(
            BluetoothAutoplayRules.canAutoPlay(
                isBluetooth = true,
                autoplayEnabled = true,
                canStartPlayback = true,
                audioMode = AudioManager.MODE_NORMAL,
                externalMusicActive = false,
                lastStopCause = StopCause.USER_DEVICE
            )
        )
        assertFalse(
            BluetoothAutoplayRules.canAutoPlay(
                isBluetooth = true,
                autoplayEnabled = true,
                canStartPlayback = true,
                audioMode = AudioManager.MODE_NORMAL,
                externalMusicActive = false,
                lastStopCause = StopCause.USER_APP
            )
        )
    }

    @Test
    fun headUnitSleepIntentsAndDummyBatteryDetection() {
        assertTrue(WakeRules.isSleep("com.fyt.boot.ACCOFF"))
        assertTrue(WakeRules.isSleep("com.xyauto.broadcast.ACC_OFF"))
        assertTrue(WakeRules.isStart("com.xyauto.broadcast.ACC_ON"))
        assertTrue(WakeRules.isSleep("com.ts.MainUI.ACC_OFF"))
        assertTrue(WakeRules.isStart("com.ts.MainUI.ACC_ON"))
        assertTrue(WakeRules.isSleep("com.qf.action.ACC_OFF"))
        assertTrue(WakeRules.isStart("com.qf.action.ACC_ON"))

        // Real phone/tablet battery must NOT look like head unit on screen-off
        assertFalse(
            WakeRules.isLikelyHeadUnit(
                batteryPresent = true,
                voltageMv = 4120,
                batteryTechnology = "Li-ion",
                batteryStatus = BatteryManager.BATTERY_STATUS_DISCHARGING,
                isAutomotive = false,
                isCarUiMode = false
            )
        )
        // Dummy Battery HAL on Chinese HU (present=true, 0 mV, blank tech, UNKNOWN)
        assertTrue(
            WakeRules.isLikelyHeadUnit(
                batteryPresent = true,
                voltageMv = 0,
                batteryTechnology = "",
                batteryStatus = BatteryManager.BATTERY_STATUS_UNKNOWN,
                isAutomotive = false,
                isCarUiMode = false
            )
        )
    }

    @Test
    fun hardwarePlayAfterSeparateSessionPauseIsANewCommand() {
        val history = MediaKeyHistory()
        assertTrue(history.accept(KeyEvent.KEYCODE_MEDIA_PLAY, 1000))
        assertFalse(history.accept(KeyEvent.KEYCODE_MEDIA_PLAY, 1050))
        history.onSessionPause()
        assertTrue(history.accept(KeyEvent.KEYCODE_MEDIA_PLAY, 1150))
    }

    @Test
    fun mediaButtonRulesRoutePauseStopAndDebounceDuplicates() {
        assertEquals(MediaButtonAction.PAUSE, MediaButtonRules.routeAction(KeyEvent.KEYCODE_MEDIA_PAUSE))
        assertEquals(MediaButtonAction.STOP, MediaButtonRules.routeAction(KeyEvent.KEYCODE_MEDIA_STOP))
        assertEquals(MediaButtonAction.PLAY_PAUSE, MediaButtonRules.routeAction(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        assertFalse(MediaButtonRules.shouldWakeStoppedService(KeyEvent.KEYCODE_MEDIA_PAUSE))
        assertTrue(MediaButtonRules.shouldWakeStoppedService(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        assertTrue(MediaButtonRules.shouldToggleToPause(isPlaying = false, isStarting = true))
        assertTrue(
            MediaButtonRules.isDuplicatePress(
                keyCode = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                lastKeyCode = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                nowMs = 1_100L,
                lastHandledAtMs = 1_000L
            )
        )
        assertFalse(
            MediaButtonRules.isDuplicatePress(
                keyCode = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                lastKeyCode = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                nowMs = 1_250L,
                lastHandledAtMs = 1_000L
            )
        )
    }
}
