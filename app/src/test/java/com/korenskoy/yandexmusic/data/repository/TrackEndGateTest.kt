package com.korenskoy.yandexmusic.data.repository

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackEndGateTest {
    @Test
    fun onlyOneTransitionEvenWhenBothEventsArePending() {
        for (naturalFirst in listOf(false, true)) {
            val gate = TrackEndGate()
            var playing = true
            val early = gate.offer("same", 1700) { playing }
            val end = gate.offer("same", 0) { true }
            if (naturalFirst) playing = false
            assertTrue(early.accept() != naturalFirst)
            assertTrue(end.accept() == naturalFirst)
            assertFalse(end.accept())
        }
    }

    @Test
    fun seekOrReplayInvalidatesQueuedCallbacksEvenForSameId() {
        val gate = TrackEndGate()
        val previous = gate.offer("same", 0) { true }
        gate.reset()
        assertFalse(previous.accept())
        assertFalse(gate.offer("same", 900) { false }.accept())
        assertTrue(gate.offer("same", 0) { true }.accept())
    }
}
