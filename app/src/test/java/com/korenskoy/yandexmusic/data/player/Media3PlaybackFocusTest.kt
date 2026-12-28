package com.korenskoy.yandexmusic.data.player

import android.app.Application
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioManager.AUDIOFOCUS_GAIN
import android.media.AudioManager.AUDIOFOCUS_LOSS
import android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
import android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
import android.os.Build
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Drive the actual Media3 manager and the playback policy through the platform listener. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25, 35], application = Application::class)
class Media3PlaybackFocusTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val audio = shadowOf(app.getSystemService(AudioManager::class.java))
    private val source: Media3PlaybackFocus = Media3PlaybackFocus(app, ::deliver)
    private var playing = true
    private var ducked = false
    private var resumes = 0
    private var valid = true
    private val stops = mutableListOf<StopCause>()
    private val focus: FocusPolicy = FocusPolicy(object : FocusPolicy.Actions {
        override fun request() = source.request()
        override fun abandon() = source.abandon()
        override fun wantsToPlay() = playing
        override fun canResume() = valid
        override fun pause(cause: StopCause) {
            stops.add(cause)
            playing = false
        }
        override fun resume() {
            resumes++
            playing = true
        }
        override fun duck(on: Boolean) { ducked = on }
    })

    private fun deliver(signal: Int) = focus.onFocusChange(signal)
    private fun signal(change: Int) {
        audio.lastAudioFocusRequest.listener.onAudioFocusChange(change)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun duckAndTwoCallsInOneSession() {
        assertTrue(focus.requestBeforePlay())
        val first = audio.lastAudioFocusRequest
        if (Build.VERSION.SDK_INT >= 26) {
            assertFalse(first.audioFocusRequest.willPauseWhenDucked())
            assertEquals(AudioAttributes.CONTENT_TYPE_MUSIC, first.audioFocusRequest.audioAttributes.contentType)
        }
        signal(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(playing && ducked)
        assertTrue(focus.requestBeforePlay())
        assertTrue(ducked)
        signal(AUDIOFOCUS_GAIN)
        assertFalse(ducked)
        focus.onCallRouteChanged(true)
        signal(AUDIOFOCUS_LOSS_TRANSIENT)
        signal(AUDIOFOCUS_GAIN)
        assertFalse(playing)
        focus.onCallRouteChanged(false)
        assertTrue(playing)
        signal(AUDIOFOCUS_LOSS_TRANSIENT)
        focus.onCallRouteChanged(true)
        focus.onCallRouteChanged(false)
        assertFalse(playing)
        signal(AUDIOFOCUS_GAIN)
        assertTrue(playing)
        assertEquals(2, resumes)
        assertEquals(listOf(StopCause.FOCUS_TRANSIENT, StopCause.FOCUS_TRANSIENT), stops)
        assertSame(first, audio.lastAudioFocusRequest)
        focus.abandon()
    }

    @Test fun permanentLossDuringCallReleasesFocusAndInvalidatesLateGain() {
        assertTrue(focus.requestBeforePlay())
        val old = audio.lastAudioFocusRequest.listener
        focus.onCallRouteChanged(true)
        signal(AUDIOFOCUS_LOSS)
        assertSame(old, audio.lastAbandonedAudioFocusListener)
        focus.onCallRouteChanged(false)
        signal(AUDIOFOCUS_GAIN)
        assertFalse(playing || focus.hasFocus)
        assertEquals(StopCause.FOCUS_LOST, stops.last())
        assertEquals(0, resumes)
    }

    @Test fun manualPauseReleasesFocusAndOldCallbackCannotAffectNextSession() {
        assertTrue(focus.requestBeforePlay())
        val old = audio.lastAudioFocusRequest.listener
        signal(AUDIOFOCUS_LOSS_TRANSIENT)
        focus.onListenerPause()
        assertSame(old, audio.lastAbandonedAudioFocusListener)
        assertTrue(focus.requestBeforePlay())
        playing = true
        assertNotSame(old, audio.lastAudioFocusRequest.listener)
        old.onAudioFocusChange(AUDIOFOCUS_LOSS)
        old.onAudioFocusChange(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(playing && focus.hasFocus && !ducked)
        focus.abandon()
    }

    @Test fun repeatedInterruptionWhileDuckedOnlyResumesOnceAndAtFullLevel() {
        assertTrue(focus.requestBeforePlay())
        val original = audio.lastAudioFocusRequest
        signal(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(ducked && playing)
        repeat(2) { signal(AUDIOFOCUS_LOSS_TRANSIENT) }
        assertFalse(playing || ducked)
        assertTrue(focus.resumeOnGain)
        assertEquals(listOf(StopCause.FOCUS_TRANSIENT), stops)
        repeat(2) { signal(AUDIOFOCUS_GAIN) }
        assertTrue(playing && focus.hasFocus)
        assertFalse(ducked || focus.resumeOnGain)
        assertEquals(1, resumes)
        assertSame(original, audio.lastAudioFocusRequest)
        focus.abandon()
    }

    @Test fun permanentLossDuringTransientPauseRejectsQueuedGainAfterManualRestart() {
        assertTrue(focus.requestBeforePlay())
        val original = audio.lastAudioFocusRequest.listener
        signal(AUDIOFOCUS_LOSS_TRANSIENT)
        focus.onCallRouteChanged(true)
        signal(AUDIOFOCUS_LOSS)
        focus.onCallRouteChanged(false)
        assertFalse(playing || focus.resumeOnGain || focus.hasFocus)
        assertEquals(StopCause.FOCUS_LOST, stops.last())
        assertSame(original, audio.lastAbandonedAudioFocusListener)
        original.onAudioFocusChange(AUDIOFOCUS_GAIN)
        playing = true
        assertTrue(focus.requestBeforePlay())
        assertNotSame(original, audio.lastAudioFocusRequest.listener)
        original.onAudioFocusChange(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        original.onAudioFocusChange(AUDIOFOCUS_LOSS)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(playing && focus.hasFocus)
        assertFalse(ducked)
        assertEquals(0, resumes)
        focus.abandon()
    }

    @Test fun invalidatedQueueCannotRestartOnGain() {
        assertTrue(focus.requestBeforePlay())
        signal(AUDIOFOCUS_LOSS_TRANSIENT)
        valid = false
        signal(AUDIOFOCUS_GAIN)
        assertFalse(playing || focus.hasFocus)
        assertEquals(0, resumes)
    }

    @Test fun deniedRequestDoesNotStartUnfocusedPlayback() {
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        assertFalse(focus.requestBeforePlay())
        assertFalse(playing || focus.hasFocus || focus.resumeOnGain)
        assertEquals(listOf(StopCause.FOCUS_DENIED), stops)
    }
}
