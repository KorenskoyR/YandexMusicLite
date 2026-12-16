package com.korenskoy.yandexmusic.presentation

import android.app.Application
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.presentation.car.CarScreen
import com.korenskoy.yandexmusic.presentation.main.components.SettingsActions
import com.korenskoy.yandexmusic.presentation.main.components.SettingsPage
import com.korenskoy.yandexmusic.presentation.main.components.SettingsSheet
import com.korenskoy.yandexmusic.presentation.main.components.SettingsUiState
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h1800dp-port-mdpi", application = Application::class)
class CarKeepScreenOnTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var screen: View

    @Test
    fun turningOffCarSettingReleasesScreenAwakeFlag() {
        showCar(withSettings = true)
        compose.runOnIdle { assertTrue(screen.keepScreenOn) }

        compose.onNodeWithText("Не выключать экран").performClick()

        compose.runOnIdle { assertFalse(screen.keepScreenOn) }
    }

    @Test
    fun leavingCarModeReleasesScreenAwakeFlag() {
        showCar(withSettings = false)
        compose.runOnIdle { assertTrue(screen.keepScreenOn) }

        compose.onNodeWithContentDescription("Выйти из режима В авто").performClick()

        compose.runOnIdle { assertFalse(screen.keepScreenOn) }
    }

    private fun showCar(withSettings: Boolean) {
        var carOpen by mutableStateOf(true)
        var settings by mutableStateOf(SettingsUiState())
        val track = TrackDetailsDto(id = JsonPrimitive("1"), title = "Текущий трек", durationMs = 180_000L)
        compose.setContent {
            val view = LocalView.current
            SideEffect { screen = view }
            YandexMusicTheme(darkTheme = true) {
                Box(Modifier.fillMaxSize()) {
                    if (carOpen) {
                        CarScreen(
                            currentTrack = track,
                            isPlaying = false,
                            likedTrackIds = emptySet(),
                            onPlayPauseClick = {},
                            onNextClick = {},
                            onPrevClick = {},
                            onToggleLike = {},
                            onDislikeClick = {},
                            onPlayMyVibe = {},
                            onPlayFavorites = {},
                            onPlayHits = {},
                            onPlayDownloaded = {},
                            onPlayRadio = {},
                            onExit = { carOpen = false },
                            autoplayer = true,
                            keepScreenOn = settings.carKeepScreenOn
                        )
                    }
                    if (withSettings) {
                        SettingsSheet(
                            state = settings,
                            actions = SettingsActions(onCarKeepScreenOnChange = { settings = settings.copy(carKeepScreenOn = it) }),
                            onDismiss = {},
                            initialPage = SettingsPage.INTERFACE
                        )
                    }
                }
            }
        }
    }
}
