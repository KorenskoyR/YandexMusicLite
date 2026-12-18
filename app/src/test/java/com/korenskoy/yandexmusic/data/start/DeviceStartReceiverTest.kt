package com.korenskoy.yandexmusic.data.start

import android.content.Intent
import com.korenskoy.yandexmusic.data.player.StopCause
import com.korenskoy.yandexmusic.data.start.DeviceStartReceiver.Companion.StartDecision
import com.korenskoy.yandexmusic.domain.model.AutoStartMode
import com.korenskoy.yandexmusic.domain.model.StartMusic
import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceStartReceiverTest {

    @Test
    fun coldStartMapsAllFourAutoStartModes() {
        assertEquals(
            StartDecision.IGNORE,
            DeviceStartReceiver.decideStart(AutoStartMode.OFF, StartMusic.CONTINUE, 0, Intent.ACTION_BOOT_COMPLETED, null)
        )
        assertEquals(
            StartDecision.OPEN_FOREGROUND,
            DeviceStartReceiver.decideStart(AutoStartMode.FOREGROUND, StartMusic.OFF, 0, Intent.ACTION_BOOT_COMPLETED, null)
        )
        assertEquals(
            StartDecision.START_BACKGROUND_IDLE,
            DeviceStartReceiver.decideStart(AutoStartMode.BACKGROUND_IDLE, StartMusic.OFF, 0, Intent.ACTION_BOOT_COMPLETED, null)
        )
        assertEquals(
            StartDecision.START_BACKGROUND_PLAY,
            DeviceStartReceiver.decideStart(AutoStartMode.BACKGROUND_PLAY, StartMusic.WAVE, 0, Intent.ACTION_BOOT_COMPLETED, null)
        )
    }

    @Test
    fun visibleActivityOnBootLogsAlreadyShown() {
        assertEquals(
            StartDecision.LOG_ALREADY_SHOWN,
            DeviceStartReceiver.decideStart(AutoStartMode.FOREGROUND, StartMusic.CONTINUE, 1, Intent.ACTION_BOOT_COMPLETED, StopCause.USER_DEVICE)
        )
    }

    @Test
    fun visibleActivityOnWakeTriggersPlayUnlessPausedByUser() {
        for (signal in listOf("SCREEN_ON", "com.fyt.boot.ACCON", Intent.ACTION_USER_PRESENT)) {
            assertEquals(
                signal,
                StartDecision.START_BACKGROUND_PLAY,
                DeviceStartReceiver.decideStart(AutoStartMode.BACKGROUND_PLAY, StartMusic.OFF, 1, signal, StopCause.USER_DEVICE)
            )
            assertEquals(
                signal,
                StartDecision.RELAUNCH_AUTO_LAUNCH_VISIBLE,
                DeviceStartReceiver.decideStart(AutoStartMode.FOREGROUND, StartMusic.CONTINUE, 1, signal, StopCause.USER_DEVICE)
            )
            assertEquals(
                signal,
                StartDecision.RELAUNCH_AUTO_LAUNCH_VISIBLE,
                DeviceStartReceiver.decideStart(AutoStartMode.FOREGROUND, StartMusic.WAVE, 1, signal, null)
            )
            assertEquals(
                signal,
                StartDecision.LOG_ALREADY_SHOWN,
                DeviceStartReceiver.decideStart(AutoStartMode.FOREGROUND, StartMusic.OFF, 1, signal, StopCause.USER_DEVICE)
            )
            assertEquals(
                signal,
                StartDecision.LOG_ALREADY_SHOWN,
                DeviceStartReceiver.decideStart(AutoStartMode.BACKGROUND_IDLE, StartMusic.CONTINUE, 1, signal, StopCause.USER_DEVICE)
            )
            assertEquals(
                "Manual USER_APP pause must not auto-resume on $signal",
                StartDecision.LOG_ALREADY_SHOWN,
                DeviceStartReceiver.decideStart(AutoStartMode.BACKGROUND_PLAY, StartMusic.CONTINUE, 1, signal, StopCause.USER_APP)
            )
            assertEquals(
                "Manual USER_APP pause must not auto-resume on $signal",
                StartDecision.LOG_ALREADY_SHOWN,
                DeviceStartReceiver.decideStart(AutoStartMode.FOREGROUND, StartMusic.WAVE, 1, signal, StopCause.USER_APP)
            )
        }
    }
}
