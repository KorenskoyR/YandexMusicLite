package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.presentation.car.CarScreen
import com.korenskoy.yandexmusic.presentation.main.CarModalOverlay
import com.korenskoy.yandexmusic.presentation.main.ObserveSimplifiedCarMode
import com.korenskoy.yandexmusic.presentation.main.components.MainTab
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp-land-mdpi", application = Application::class)
class CarModeNavigationTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun opensSearchFromSimplifiedModeAndReturnsOnBack() {
        showPlayer()

        compose.onNodeWithContentDescription("Источники").performClick()
        compose.onNodeWithText("Поиск").performClick()

        compose.onNodeWithText("Окно поиска").assertIsDisplayed()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("Окно поиска").assertDoesNotExist()
        compose.onNodeWithContentDescription("Источники").assertIsDisplayed()
    }

    @Test
    fun opensLibraryFromSimplifiedModeAndReturnsOnClose() {
        showPlayer()

        compose.onNodeWithContentDescription("Источники").performClick()
        compose.onNodeWithText("Музыка").performClick()

        compose.onNodeWithText("Окно медиатеки").assertIsDisplayed()
        compose.onNodeWithContentDescription("Закрыть").performClick()
        compose.onNodeWithText("Окно медиатеки").assertDoesNotExist()
        compose.onNodeWithContentDescription("Источники").assertIsDisplayed()
    }

    @Test
    fun simplifiedSourcesSelectMyWaveWhilePlayingATrackWave() {
        val seed = TrackDetailsDto(id = JsonPrimitive("3"), title = "Трек для волны")
        var selections = 0
        showPlayer(source = PlaylistSource.VIBE, waveSeed = seed, onSelectMyWave = { selections++ })

        compose.onNodeWithContentDescription("Источники").performClick()
        compose.onNodeWithText("Моя волна").performClick()

        compose.runOnIdle { assertEquals(1, selections) }
    }

    @Test
    fun simplifiedSourcesSelectMyWaveWithoutATrackSeed() {
        var selections = 0
        showPlayer(onSelectMyWave = { selections++ })

        compose.onNodeWithContentDescription("Источники").performClick()
        compose.onNodeWithText("Моя волна").performClick()

        compose.runOnIdle { assertEquals(1, selections) }
    }

    @Test
    fun queueShowsTheActivePlaylistName() {
        showPlayer(queueName = "По дороге домой")

        compose.onNodeWithContentDescription("Очередь").performClick()

        compose.onNodeWithText("По дороге домой · дальше 1 трек").assertIsDisplayed()
    }

    @Test
    fun switchingToStandardModeNotifiesPlaybackThatSimplifiedModeWasLeft() {
        val simplified = mutableStateOf(true)
        var departures = 0
        showPlayer(simplified = { simplified.value }, onLeave = { departures++ })

        compose.runOnIdle { simplified.value = false }

        compose.runOnIdle { assertEquals(1, departures) }
    }

    @Test
    fun exitingCarModeNotifiesPlaybackThatSimplifiedModeWasLeft() {
        val inCar = mutableStateOf(true)
        var departures = 0
        showPlayer(inCar = { inCar.value }, onExit = { inCar.value = false }, onLeave = { departures++ })

        compose.onNodeWithContentDescription("Выйти из режима В авто").performClick()

        compose.runOnIdle { assertEquals(1, departures) }
    }

    @Test
    fun returningFromCatalogKeepsSimplifiedCarModeActive() {
        val catalogOpen = mutableStateOf(false)
        var departures = 0
        showPlayer(catalogOpen = { catalogOpen.value }, onLeave = { departures++ })

        compose.runOnIdle { catalogOpen.value = true }
        compose.onNodeWithText("Альбом").assertIsDisplayed()
        compose.onNodeWithContentDescription("Источники").assertDoesNotExist()
        compose.runOnIdle { catalogOpen.value = false }

        compose.onNodeWithContentDescription("Источники").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, departures) }
    }

    private fun showPlayer(
        queueName: String? = null,
        source: PlaylistSource = PlaylistSource.LIBRARY,
        waveSeed: TrackDetailsDto? = null,
        onSelectMyWave: () -> Unit = {},
        simplified: () -> Boolean = { true },
        inCar: () -> Boolean = { true },
        catalogOpen: () -> Boolean = { false },
        onExit: () -> Unit = { error("Back should close the overlay before leaving car mode") },
        onLeave: () -> Unit = {}
    ) {
        val track = TrackDetailsDto(id = JsonPrimitive("1"), title = "Текущий трек", durationMs = 180_000)
        val next = TrackDetailsDto(id = JsonPrimitive("2"), title = "Следующий трек", durationMs = 180_000)
        compose.setContent {
            var overlayTitle by remember { mutableStateOf<String?>(null) }
            YandexMusicTheme(darkTheme = true) {
                ObserveSimplifiedCarMode(if (inCar()) MainTab.CAR else MainTab.HOME, simplified(), onLeave)
                if (!inCar()) return@YandexMusicTheme
                if (catalogOpen()) {
                    Text("Альбом")
                    return@YandexMusicTheme
                }
                Box {
                    CarScreen(
                        currentTrack = track,
                        isPlaying = false,
                        likedTrackIds = emptySet(),
                        onPlayPauseClick = {},
                        onNextClick = {},
                        onPrevClick = {},
                        onToggleLike = {},
                        onDislikeClick = {},
                        onPlayMyVibe = { error("Choosing My Wave must select the station explicitly") },
                        onSelectMyWave = onSelectMyWave,
                        onPlayFavorites = {},
                        onPlayHits = {},
                        onPlayDownloaded = {},
                        onPlayRadio = {},
                        onExit = onExit,
                        isLandscape = true,
                        upcoming = listOf(next),
                        source = source,
                        trackWaveSeed = waveSeed,
                        queueName = queueName,
                        autoplayer = simplified(),
                        onOpenSearch = { overlayTitle = "Окно поиска" },
                        onOpenLibrary = { overlayTitle = "Окно медиатеки" }
                    )
                    overlayTitle?.let { title ->
                        CarModalOverlay(onClose = { overlayTitle = null }) { Text(title) }
                    }
                }
            }
        }
    }
}
