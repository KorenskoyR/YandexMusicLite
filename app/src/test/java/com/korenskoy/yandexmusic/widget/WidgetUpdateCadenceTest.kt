package com.korenskoy.yandexmusic.widget

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The progress indicator follows playback without waking a sleeping device. */
class WidgetUpdateCadenceTest {

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun followsTheTrackClockAcrossBufferingSeeksSpeedAndReplay() = runTest {
        val position = MutableStateFlow(950L)
        val updates = mutableListOf<Long>()
        position.widgetSeconds().onEach { updates += it }.launchIn(backgroundScope)
        runCurrent()
        for (ms in listOf(980L, 1_003L, 1_708L, 1_708L, 2_258L, 43_298L, 1_500L, 0L)) {
            position.value = ms
            runCurrent()
        }
        assertEquals(listOf(0L, 1L, 2L, 43L, 1L, 0L), updates)
    }

    @Test
    fun labelsAlwaysAddUpToTheDisplayedDuration() {
        for (position in listOf(0L, 141L, 1_064L, 31_999L, 32_000L, 33_800L)) {
            val remaining = remainingWidgetTime(32_000L, position)
            assertEquals(32L, position.coerceAtMost(32_000L) / 1_000L + remaining / 1_000L)
        }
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
