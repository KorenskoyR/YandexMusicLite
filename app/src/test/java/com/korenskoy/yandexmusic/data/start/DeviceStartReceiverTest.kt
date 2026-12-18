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
}
