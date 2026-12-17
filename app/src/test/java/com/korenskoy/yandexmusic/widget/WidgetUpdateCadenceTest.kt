package com.korenskoy.yandexmusic.widget

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** TDD verification for 3–5s active widget progress ticker and screen-off pause (#10, #16, #23). */
class WidgetUpdateCadenceTest {

    @Test
    fun activeTickIntervalIsBetween3And5Seconds() {
        assertTrue("Expected 3–5s active widget tick, got $WIDGET_ACTIVE_TICK_MS", WIDGET_ACTIVE_TICK_MS in 3_000L..5_000L)
    }

    @Test
    fun tickerRunsOnlyWhenPlayingScreenOnAndPlusActive() {
        assertTrue(shouldRunProgressTicker(isPlaying = true, isScreenInteractive = true, isPlusBlocked = false))
        assertFalse(shouldRunProgressTicker(isPlaying = true, isScreenInteractive = false, isPlusBlocked = false))
        assertFalse(shouldRunProgressTicker(isPlaying = false, isScreenInteractive = true, isPlusBlocked = false))
        assertFalse(shouldRunProgressTicker(isPlaying = true, isScreenInteractive = true, isPlusBlocked = true))
        assertFalse(shouldRunProgressTicker(isPlaying = true, isScreenInteractive = true, isPlusBlocked = false, isRadio = true))
        assertFalse(shouldRunProgressTicker(isPlaying = true, isScreenInteractive = true, isPlusBlocked = false, hasProgressWidget = false))
    }
}
