package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.dp
import com.korenskoy.yandexmusic.domain.model.RadioCategory
import com.korenskoy.yandexmusic.domain.model.RadioStation
import com.korenskoy.yandexmusic.presentation.car.CarRadio
import com.korenskoy.yandexmusic.presentation.car.CarStationsList
import com.korenskoy.yandexmusic.presentation.car.Scale
import com.korenskoy.yandexmusic.presentation.car.carScaleOf
import com.korenskoy.yandexmusic.presentation.hifi.remoteFocus
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CarStationTargetsTest {
    @get:Rule val compose = createComposeRule()

    private val actions = mutableListOf<String>()

    private fun show(dark: Boolean) {
        val station = RadioStation("1", "Альфа", "100.1 FM", "", "", RadioCategory.POPULAR)
        val radio = CarRadio(
            listOf(station), emptySet(), onAir = null,
            onPlay = { actions += "play" }, onToggleFavourite = { actions += "heart" }
        )
        val scale = Scale(carScaleOf(1564.dp, 516.dp, isLandscape = true))
        compose.setContent {
            YandexMusicTheme(darkTheme = dark) {
                CarStationsList(scale, radio, Modifier.width(492.dp).fillMaxHeight().remoteFocus())
            }
        }
    }

    @Test
    @Config(qualifiers = "w1564dp-h516dp-land-180dpi")
    fun heartOwnsItsLeftEdgeAndRowOwnsItsRightEdge() {
        show(dark = true)
        val play = compose.onNodeWithContentDescription("Включить Альфа")
        val heart = compose.onNodeWithContentDescription("В избранное: Альфа")
        val button = heart.fetchSemanticsNode().boundsInRoot
        val minimum = with(compose.density) { 48.dp.roundToPx() }
        assertTrue(button.width >= minimum && button.height >= minimum)
        assertTrue(play.fetchSemanticsNode().boundsInRoot.right <= button.left)

        // A semantics click bypasses hit testing. The original overlap covered the first few pixels.
        for (x in 1..3) heart.performTouchInput { click(Offset(x.toFloat(), center.y)) }
        play.performTouchInput { click(Offset(width - 1f, center.y)) }
        heart.performTouchInput { click(center) }
        play.performTouchInput { click(center) }
        compose.runOnIdle { assertEquals(listOf("heart", "heart", "heart", "play", "heart", "play"), actions) }
    }

    @Test
    @Config(qualifiers = "w1564dp-h516dp-land-mdpi")
    fun remoteMovesBetweenStationAndHeartWithoutStartingBoth() {
        show(dark = false)
        val play = compose.onNodeWithContentDescription("Включить Альфа")
        val heart = compose.onNodeWithContentDescription("В избранное: Альфа")
        play.requestFocus().performKeyInput { pressKey(Key.DirectionRight) }
        heart.assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        heart.performKeyInput { pressKey(Key.DirectionLeft) }
        play.assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        compose.runOnIdle { assertEquals(listOf("heart", "play"), actions) }
    }
}
