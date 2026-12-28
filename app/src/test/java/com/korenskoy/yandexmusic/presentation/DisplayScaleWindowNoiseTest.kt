package com.korenskoy.yandexmusic.presentation

import com.korenskoy.yandexmusic.utils.DisplayScale
import com.korenskoy.yandexmusic.utils.WindowScaleHistory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayScaleWindowNoiseTest {
    private val panel = DisplayScale.decide(1920, 720, reportedDpi = 160, physicalDpi = 240)

    @Test
    fun fullHeightAndAdjacentPixelKeepTheSameDensity() {
        val heights = listOf(720, 719, 720)
        val scales = heights.map { DisplayScale.inWindow(panel, 1920, it).autoScale }
        assertEquals("height rounding must not resize all controls: $scales", 1, scales.distinct().size)
        assertTrue(scales.first() >= 1.45f)
        assertTrue(719 / scales.first() >= 480f)
    }

    @Test
    fun tinyFluctuationAtSplitBoundaryDoesNotSwitchBetweenTwoScaleBudgets() {
        val scales = listOf(613, 612, 611, 612, 613).map { DisplayScale.inWindow(panel, 1920, it).autoScale }
        assertEquals("do not switch to a larger scale for a one pixel loss: $scales", setOf(1.25f), scales.toSet())
        val split = DisplayScale.inWindow(panel, 960, 540)
        assertEquals(1.5f, split.autoScale, 0.0001f)
        val strip = DisplayScale.inWindow(panel, 960, 300)
        assertEquals(1f, strip.autoScale, 0.0001f)
        assertEquals(1f, DisplayScale.effectiveScale(false, 1f, panel), 0.0001f)
    }

    @Test
    fun roundedWindowBelowThePhysicalEdgeDoesNotToggleTheDensityBetweenFrames() {
        val heights = listOf(695, 696, 695, 696, 697, 698, 671, 672, 671, 720)
        val history = WindowScaleHistory()
        val windows = heights.map { h ->
            val measured = DisplayScale.inWindow(panel, 1920, h)
            history.choose(measured).also { history.displayed(measured, it) }
        }
        val scales = windows.map { it.autoScale }
        assertEquals(
            "One-pixel redraw must not repeatedly grow the UI. A real resize must adjust it: $scales",
            listOf(1.40f, 1.40f, 1.40f, 1.40f, 1.45f, 1.45f, 1.35f, 1.35f, 1.35f, 1.45f),
            scales
        )
        assertEquals(heights, windows.map { it.windowHeightPx })
        windows.forEach { assertTrue(it.windowHeightPx / it.autoScale >= 480f) }
    }

    @Test
    fun realDpiChangesAndUncommittedMeasurementsNeverLockThePreviousScale() {
        val history = WindowScaleHistory()
        val smaller = DisplayScale.inWindow(panel, 1920, 695)
        val larger = DisplayScale.inWindow(panel, 1920, 696)
        history.choose(smaller)
        assertEquals(larger, history.choose(larger))
        history.displayed(smaller, smaller)
        val held = history.choose(larger)
        assertEquals(smaller.autoScale, held.autoScale, 0.0001f)
        assertEquals(1.50f, DisplayScale.effectiveScale(false, 1.50f, held), 0.0001f)
        val newScreen = larger.copy(physicalDpi = 250)
        assertEquals(newScreen, history.choose(newScreen))
        val split = DisplayScale.inWindow(panel, 960, 540)
        assertEquals(split, history.choose(split))
    }

    @Test
    fun thresholdAppliesOnWidthTooAndManualScaleIsUntouched() {
        val widthNoise = listOf(1633, 1632, 1631, 1632)
        val windows = widthNoise.map { DisplayScale.inWindow(panel, it, 624) }
        assertEquals(setOf(1.30f), windows.map { it.autoScale }.toSet())
        windows.forEach { assertEquals(1.35f, DisplayScale.effectiveScale(false, 1.35f, it), 0.0001f) }
    }
}
