package com.korenskoy.yandexmusic.presentation

import androidx.compose.ui.graphics.Color
import com.korenskoy.yandexmusic.presentation.hifi.HiFiPalette
import com.korenskoy.yandexmusic.ui.theme.DarkSurface
import com.korenskoy.yandexmusic.ui.theme.HiFiGround
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AmoledPaletteTest {
    @Test fun darkCanvasAndFixedSurfacesAreOpaqueTrueBlack() {
        val dark = HiFiPalette.Dark
        listOf(dark.ground, dark.barFill, dark.sheetFill, dark.cardFill, DarkSurface, HiFiGround)
            .forEach { assertEquals(Color.Black, it) }
        assertTrue(dark.textPrimary != dark.ground)
        assertTrue(HiFiPalette.Light.ground != Color.Black)
    }
}
