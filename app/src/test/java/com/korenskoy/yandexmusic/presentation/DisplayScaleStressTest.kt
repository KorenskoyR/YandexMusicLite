package com.korenskoy.yandexmusic.presentation

import androidx.compose.ui.unit.dp
import com.korenskoy.yandexmusic.presentation.car.carLyingShape
import com.korenskoy.yandexmusic.presentation.car.carStripOf
import com.korenskoy.yandexmusic.presentation.hifi.Adaptive
import com.korenskoy.yandexmusic.utils.DisplayScale
import com.korenskoy.yandexmusic.utils.ExtraSafeInsetsPx
import com.korenskoy.yandexmusic.utils.clampExtraSafeInsetsPx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Deterministic geometry checks independent of Android rendering and the SDK screenshot matrix. */
class DisplayScaleStressTest {
    private data class Panel(val w: Int, val h: Int, val dpi: Int)

    @Test
    fun windowAndScaleSweep() {
        val panels = listOf(
            Panel(1080, 2400, 420), Panel(1080, 2400, 440), Panel(1760, 720, 198), Panel(1760, 720, 321),
            Panel(1280, 720, 160), Panel(1024, 600, 160), Panel(2268, 2440, 480), Panel(1600, 2560, 360)
        )
        // Synthetic window shares and OEM margins. These are not measurements of physical panels.
        val windows = listOf(100 to 100, 85 to 100, 70 to 100, 50 to 100, 35 to 100, 100 to 50, 100 to 33, 60 to 60)
        val margins = listOf(
            ExtraSafeInsetsPx(),
            ExtraSafeInsetsPx(left = 96, bottom = 64),
            ExtraSafeInsetsPx(top = 48, right = 120),
            ExtraSafeInsetsPx(left = 480, top = 120, right = 480, bottom = 240)
        )
        var cases = 0
        for (panel in panels) for ((width, height) in windows) for (margin in margins) {
            val w = panel.w * width / 100
            val h = panel.h * height / 100
            val density = panel.dpi / 160f
            val minimum = (240 * density).toInt()
            val safe = clampExtraSafeInsetsPx(w, h, margin.left, margin.top, margin.right, margin.bottom, minimum)
            val usableW = w - safe.left - safe.right
            val usableH = h - safe.top - safe.bottom
            val window = "$panel window=$w x $h margin=$margin"
            assertTrue(window, usableW in minOf(minimum, w)..w && usableH in minOf(minimum, h)..h)
            val physicalDpis = listOf(0, 100, 160, 250, 321, 640)
            for (physical in physicalDpis) {
                val label = "$window physicalDpi=$physical"
                val full = DisplayScale.decide(panel.w, panel.h, panel.dpi, physical)
                val info = DisplayScale.inWindow(full, usableW, usableH)
                val auto = DisplayScale.effectiveScale(true, 1f, info)
                val manual = DisplayScale.effectiveScale(false, 2f, info)
                assertTrue(label, auto in 0.5f..full.autoScale && full.autoScale <= 2f)
                assertTrue(label, manual in 1f..2f)
                val shortDp = minOf(usableW, usableH) / density
                if (manual > 1f) assertTrue(label, shortDp / manual >= 289.99f)
                if (auto > 1f) {
                    val sub = DisplayScale.isSubWindow(panel.w, panel.h, usableW, usableH)
                    val floor = if (sub || usableW < usableH) 360 else 480
                    assertTrue(label, shortDp / auto >= floor - 0.01f)
                }
                for (scale in listOf(auto, manual)) {
                    val widthDp = (usableW / (density * scale)).toInt()
                    val heightDp = (usableH / (density * scale)).toInt()
                    val columns = Adaptive.gridColumns(widthDp)
                    assertTrue(label, columns in 2..8)
                    if (columns > 2) assertTrue(label, columns * 170 + (columns - 1) * 14 <= widthDp)
                    val lying = carLyingShape(widthDp > heightDp, widthDp.dp, heightDp.dp)
                    if (lying) {
                        assertTrue(label, carLyingShape(true, widthDp.dp, heightDp.dp, wasLying = true))
                        if (carStripOf(widthDp.dp, heightDp.dp, wasStrip = false)) {
                            assertTrue(label, carStripOf(widthDp.dp, heightDp.dp, wasStrip = true))
                        }
                    }
                }
                cases++
            }
        }
        assertEquals(1536, cases)
    }

    @Test
    fun onePixelAroundTheSubWindowBoundaryChangesTheAutoScaleBudget() {
        val panel = DisplayScale.decide(1600, 600, 160, 240)
        // 85% exactly still uses the 480 dp minimum. One pixel less activates the 360 dp split rule.
        for (width in 1359..1361) {
            val sub = width == 1359
            assertEquals(sub, DisplayScale.isSubWindow(1600, 600, width, 600))
            assertEquals(if (sub) 1.65f else 1.25f, DisplayScale.largestFitting(width, 600, 160, sub), 0.0001f)
            assertTrue(DisplayScale.inWindow(panel, width, 600).autoScale <= panel.autoScale)
        }
    }

    @Test
    fun resizeAcrossThresholdsInBothDirections() {
        var lying = false
        for ((width, expected) in listOf(
            689 to false, 690 to true, 691 to true, 689 to true,
            649 to true, 648 to true, 647 to false, 648 to false, 689 to false, 690 to true
        )) {
            lying = carLyingShape(true, width.dp, 600.dp, wasLying = lying)
            assertEquals("width=$width", expected, lying)
        }
        for (height in 479..481) {
            assertEquals(if (height < 480) 84f else 112f, Adaptive.lyingShelfCard(height).value, 0.001f)
        }
        for (count in 3..8) {
            val threshold = count * 170 + (count - 1) * 14
            assertEquals(count - 1, Adaptive.gridColumns(threshold - 1))
            assertEquals(count, Adaptive.gridColumns(threshold))
            assertEquals(count, Adaptive.gridColumns(threshold + 1))
        }
    }
}
