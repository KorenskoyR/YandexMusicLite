package com.korenskoy.yandexmusic.data.player

import android.app.Application
import android.media.audiofx.AudioEffect
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Equalizer apps hear about the session when the sound starts and after a real pause, never per track: each
 * announcement makes them re-attach their effects, which cut the sound at almost every track start in 1.13.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class EqualizerAnnounceTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private var clock = 100_000L
    private val equalizer = SystemEqualizer(app, audioSessionId = 77, now = { clock })

    private fun sent(action: String) = shadowOf(app).broadcastIntents.count {
        it.action == action && it.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, 0) == 77
    }

    private val opened get() = sent(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)

    @Test
    fun announcedWhenTheSoundStartsAndAfterARealPauseOnly() = runTest(UnconfinedTestDispatcher()) {
        val playing = MutableStateFlow(false)
        val job = equalizer.keepAnnounced(backgroundScope, playing)

        assertEquals("nothing while paused", 0, opened)
        playing.value = true
        assertEquals("the sound starts", 1, opened)
        // The blink between two tracks (and the players swapping in a crossfade)
        clock += 30_000
        playing.value = false
        clock += 200
        playing.value = true
        assertEquals("a new track is not announced", 1, opened)
        // A real pause: a call, the driver pressing pause
        clock += 10_000
        playing.value = false
        clock += SystemEqualizer.RESUME_GAP_MS
        playing.value = true
        assertEquals("the sound back after a pause", 2, opened)
        job.cancel()
    }

    @Test
    fun theFocusComingBackAndTheSoundResumingAnnounceOnce() {
        equalizer.announce()
        clock += 300
        equalizer.announce()
        assertEquals(1, opened)
        clock += 2_000
        equalizer.announce()
        assertEquals("Non-forced announce on an already-open session stays suppressed to avoid #59 stutter", 1, opened)
        equalizer.announce(force = true)
        assertEquals("Forced announce (e.g. after real pause or focus loss) re-announces the session", 2, opened)
    }

    @Test
    fun theMomentsByThemselves() {
        val m = SystemEqualizer.AnnounceMoments()
        assertFalse("paused at start", m.onPlaying(false, 0))
        assertTrue("first sound", m.onPlaying(true, 1_000))
        assertFalse(m.onPlaying(false, 2_000))
        assertFalse("4.9 s is a blink", m.onPlaying(true, 6_900))
        assertFalse(m.onPlaying(false, 7_000))
        assertTrue("5 s is a pause", m.onPlaying(true, 12_000))
    }

    @Test
    fun announcingByHandAndClosing() {
        equalizer.announce()
        assertEquals(1, opened)
        equalizer.close()
        assertEquals(1, sent(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION))
    }

    @Test
    fun withoutASessionNothingIsSent() {
        val none = SystemEqualizer(app, audioSessionId = 0)
        none.announce()
        none.close()
        assertEquals(0, shadowOf(app).broadcastIntents.size)
    }

    @Test
    fun repeatedNonForcedAnnouncesOnOpenSessionDoNotSpamOrIncrementJournalCounter() {
        val journal = PlaybackJournal(now = { clock })
        val tracked = SystemEqualizer(app, audioSessionId = 88, now = { clock }, onAnnounced = { journal.recordEqAnnounce() })
        tracked.announce(force = false)
        clock += 250L
        // Simulate resume() and AUDIOFOCUS_GAIN both calling announce(force = false) while session stayed open (#59).
        tracked.announce(force = false)
        clock += 250L
        tracked.announce(force = false)
        val opens = shadowOf(app).broadcastIntents.count {
            it.action == AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION &&
                it.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, 0) == 88
        }
        assertEquals("Open session must not emit duplicate ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION broadcasts", 1, opens)
        assertEquals(1, journal.state.value.summary.eqAnnounces)

        // After close(), announce(force = false) must re-open and increment eqAnnounces.
        tracked.close()
        tracked.announce(force = false)
        assertEquals(2, journal.state.value.summary.eqAnnounces)

        // When audioSessionId changes, announce(force = false) must open the new session and increment eqAnnounces.
        tracked.updateSessionId(89)
        tracked.announce(force = false)
        assertEquals(3, journal.state.value.summary.eqAnnounces)

        val encodedHeader = journal.encode().lineSequence().take(3).joinToString("\n")
        assertTrue("Diagnostic header must include eqAnnounces", encodedHeader.contains("eqAnnounces=3"))
        assertTrue("diagnosticHeader() must expose eqAnnounces", journal.diagnosticHeader().contains("eqAnnounces=3"))
    }

    @Test
    fun musicServiceNeverForcesEqualizerAnnounceOnResumeOrFocusGain() {
        val serviceFile = java.io.File("src/main/java/com/korenskoy/yandexmusic/data/player/MusicService.kt")
            .takeIf { it.exists() }
            ?: java.io.File("app/src/main/java/com/korenskoy/yandexmusic/data/player/MusicService.kt")
        val source = serviceFile.readText()
        assertFalse(
            "MusicService must call equalizer.announce(force = false) instead of force = true on resume/GAIN (#59)",
            source.contains("equalizer.announce(force = true)")
        )
    }
}
