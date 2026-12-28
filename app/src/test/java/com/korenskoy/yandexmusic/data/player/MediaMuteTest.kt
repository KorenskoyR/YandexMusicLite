package com.korenskoy.yandexmusic.data.player

import org.junit.Assert.assertEquals
import org.junit.Test

class MediaMuteTest {
    private val mute = MediaMute()
    private var playing = true
    private var revision = 5L
    private var pauses = 0
    private var resumes = 0

    private fun send(value: Boolean, call: Boolean = false) =
        mute.changed(value, playing, call, { revision }, {
            pauses++
            playing = false
            revision++
        }, {
            playing = true
            resumes++
        })

    @Test fun repeatedSignalsHaveOneOwner() {
        send(true)
        send(true)
        send(false)
        send(false)
        assertEquals(1, pauses)
        assertEquals(1, resumes)
    }

    @Test fun manualPauseOrSourceChangeCancelsResume() {
        send(true)
        revision++
        send(false)
        send(true)
        send(false)
        assertEquals(1, pauses)
        assertEquals(0, resumes)
    }

    @Test fun callDuringOrBeforeUnmuteCancelsOwnership() {
        send(true)
        mute.cancelResume()
        send(false)
        playing = true
        send(true)
        send(false, call = true)
        send(false)
        assertEquals(2, pauses)
        assertEquals(0, resumes)
    }

    @Test fun alreadyPausedStaysPaused() {
        playing = false
        send(true)
        send(false)
        assertEquals(0, pauses)
        assertEquals(0, resumes)
    }
}
