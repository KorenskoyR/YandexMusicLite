package com.korenskoy.yandexmusic.data.player

import android.app.Application
import android.media.audiofx.AudioEffect
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * TDD reproduction for system equalizer reliability (#3):
 * - announce(force = true) must bypass REPEAT_WINDOW_MS on AudioTrack ready and after call/assistant focus return;
 * - OEM automotive equalizer packages (DUDU, Teyes, Topway, FYT, Syu, Zeekr, Voyah, HiCar) are recognized.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SystemEqualizerV1173Test {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun forcedAnnounceBypassesRepeatWindowAndTracksSessionId() {
        var clock = 50_000L
        val eq = SystemEqualizer(app, audioSessionId = 101, now = { clock })

        eq.announce()
        clock += 150L
        eq.announce(force = false)
        clock += 150L
        eq.announce(force = true)

        val opens = shadowOf(app).broadcastIntents.filter {
            it.action == AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION &&
                it.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, 0) == 101
        }
        assertEquals("Forced announce must bypass 1s repeat guard", 2, opens.size)
        assertEquals(101, eq.lastAnnouncedSessionId)
    }


}
