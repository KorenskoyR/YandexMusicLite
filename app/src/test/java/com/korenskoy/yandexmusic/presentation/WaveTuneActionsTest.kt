package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.domain.model.WaveStyle
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import com.korenskoy.yandexmusic.presentation.main.components.WaveTuneSheet
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h720dp-port-xhdpi", application = Application::class)
class WaveTuneActionsTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun shakeAndFavoriteSwitchAreReachableAndOrdinaryStyleIsRetained() {
        var dismissed = false
        var requests = 0
        val initial = WaveTuning(style = WaveStyle.CHANSON)
        var current = initial
        compose.setContent {
            YandexMusicTheme(darkTheme = false) {
                var tuning by remember { mutableStateOf(initial) }
                WaveTuneSheet(
                    tuning = tuning, onChange = { tuning = it; current = it }, onDismiss = { dismissed = true },
                    onShake = { requests++ }, waveActive = false,
                    preview = listOf(TrackDetailsDto(id = JsonPrimitive("3"), title = "Следующая песня"))
                )
            }
        }
        compose.onNodeWithTag("wave_shake").assertIsDisplayed().performTouchInput { click() }
        compose.onNodeWithText("Обновим подборку к следующему запуску волны.").assertIsDisplayed()
        compose.onNodeWithTag("wave_favorites").assertIsDisplayed().assertIsOff().performTouchInput { click() }
        compose.onNodeWithText("Следующая песня").assertIsDisplayed()
        compose.onNodeWithText("Шансон").assertDoesNotExist()
        assertEquals(1, requests)
        assertEquals(initial.copy(favoriteArtistsOnly = true), current)
        compose.onNodeWithTag("wave_favorites").assertIsOn().performTouchInput { click() }
        compose.onNodeWithText("Шансон").assertExists()
        compose.onNodeWithText("Готово").assertDoesNotExist()
        compose.onNodeWithContentDescription("Закрыть").assertIsDisplayed().performTouchInput { click() }
        compose.waitForIdle()
        assertEquals(true, dismissed)
        assertEquals(initial, current)
    }
}
