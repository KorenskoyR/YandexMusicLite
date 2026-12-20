package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.korenskoy.yandexmusic.presentation.main.components.PodcastMiniPlayer
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "ru-rRU-w412dp-h850dp")
class PodcastMiniPlayerUiTest {
    @get:Rule val ui = createComposeRule()

    @Test fun pauseKeepsEpisodeAccessibleAndTapOpensItsPlayer() {
        var toggles = 0
        var opened = 0
        val title = "Связь с орбитой"
        val feed = "Письма в космос"
        ui.setContent {
            YandexMusicTheme {
                var playing by remember { mutableStateOf(true) }
                PodcastMiniPlayer("episode-5", title, feed, null, playing, 95_000L, { 8_000L },
                    onToggle = { playing = !playing; toggles++ },
                    onOpen = { opened++ })
            }
        }
        ui.onNodeWithContentDescription("Воспроизведение или пауза").performClick()
        ui.onNodeWithText(feed).assertExists()
        ui.onNode(hasText(title) and hasClickAction()).performClick()
        ui.runOnIdle {
            assertEquals(1, toggles)
            assertEquals(1, opened)
        }
    }

    @Test fun miniPlayerUsesNeighborsAndOmitsTimeJumps() {
        var previous = 0
        var next = 0
        ui.setContent {
            YandexMusicTheme {
                PodcastMiniPlayer("qa", "Выпуск", "Программа", null, true, 60000, { 1000 },
                    onToggle = {}, onOpen = {}, onPrevious = { previous++ }, onNext = { next++ })
            }
        }
        ui.onNodeWithContentDescription("Предыдущий выпуск").performClick()
        ui.onNodeWithContentDescription("Следующий выпуск").performClick()
        ui.onNodeWithContentDescription("Назад на 15 секунд").assertDoesNotExist()
        ui.onNodeWithContentDescription("Вперёд на 30 секунд").assertDoesNotExist()
        ui.runOnIdle { assertEquals(1, previous); assertEquals(1, next) }
    }
}
