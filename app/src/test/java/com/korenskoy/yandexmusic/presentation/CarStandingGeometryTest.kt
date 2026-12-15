package com.korenskoy.yandexmusic.presentation

import androidx.compose.ui.unit.dp
import com.korenskoy.yandexmusic.presentation.car.carStandingMaxCoverDp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** TDD verification for large standing/split cover on 1/4 Voyah splits (#6). */
class CarStandingGeometryTest {

    @Test
    fun voyahQuarterSplitsAllowUpTo48PercentHeightCoverWithinWidthMargin() {
        val cover160 = carStandingMaxCoverDp(usableWidth = 480.dp, usableHeight = 720.dp)
        // Old 38% cap was 273.6 dp; new 48% ceiling is 345.6 dp (< 480 - 24 = 456 dp)
        assertEquals(345.6f, cover160.value, 0.2f)
        assertTrue(cover160.value > 340f)
        assertTrue(cover160.value <= 480f - 24f)

        val cover240 = carStandingMaxCoverDp(usableWidth = 320.dp, usableHeight = 480.dp)
        // Old 38% cap was 182.4 dp; new 48% ceiling is 230.4 dp (< 320 - 24 = 296 dp)
        assertEquals(230.4f, cover240.value, 0.2f)
        assertTrue(cover240.value > 225f)
        assertTrue(cover240.value <= 320f - 24f)
    }

    @Test
    fun narrowSplitRespects24DpWidthMargin() {
        val coverNarrow = carStandingMaxCoverDp(usableWidth = 260.dp, usableHeight = 800.dp)
        assertEquals(236f, coverNarrow.value, 0.1f)
    }
}
