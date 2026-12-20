package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.korenskoy.yandexmusic.data.podcast.PodcastEpisode
import com.korenskoy.yandexmusic.data.podcast.PodcastFeed
import com.korenskoy.yandexmusic.data.podcast.PodcastHistoryEntry
import com.korenskoy.yandexmusic.presentation.podcast.PodcastAction
import com.korenskoy.yandexmusic.presentation.podcast.PodcastNow
import com.korenskoy.yandexmusic.presentation.podcast.PodcastScreen
import com.korenskoy.yandexmusic.presentation.podcast.PodcastUiState
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "ru-rRU-w412dp-h950dp")
class PodcastFavoritesUiTest {
    @get:Rule val ui = createComposeRule()

    @Test fun playerHeartChangesStateAndLibraryHasIndependentFavorites() {
        val ep = PodcastEpisode("Орбиты спутников", "https://publisher.example/satellites.mp3", "audio/mpeg", guid = "episode-57")
        val feed = PodcastFeed("Научный эфир", "https://publisher.example/show.rss", listOf(ep))
        val h = PodcastHistoryEntry(ep, feed.url, feed.title)
        val toggled = mutableListOf<PodcastHistoryEntry>()
        ui.setContent {
            var state by remember { mutableStateOf(PodcastUiState(catalogStarted = true, feed = feed, selectedUrl = feed.url)) }
            YandexMusicTheme {
                PodcastScreen(state, { a ->
                    state = when (a) {
                        is PodcastAction.Play -> state.copy(now = PodcastNow(a.episode, durationMs = 180_000L, entry = h))
                        is PodcastAction.ToggleFavorite -> {
                            toggled.add(a.entry)
                            val nowFavorite = state.favorites.isEmpty()
                            state.copy(now = state.now?.copy(favorite = nowFavorite), favorites = if (nowFavorite) listOf(h) else emptyList())
                        }
                        PodcastAction.Back -> state.copy(feed = null, selectedUrl = null, now = null)
                        else -> state
                    }
                })
            }
        }
        ui.onNodeWithText(ep.title).performClick()
        ui.onNodeWithContentDescription("Добавить выпуск в избранное").performClick()
        ui.onNodeWithContentDescription("Убрать выпуск из избранного").assertExists()
        ui.onNodeWithContentDescription("Свернуть плеер").performClick()
        ui.onNodeWithContentDescription("Назад").performClick()
        ui.onNodeWithText("Медиатека").performClick()
        ui.onNodeWithText("Избранное").assertExists()
        ui.onNodeWithText(ep.title).assertExists()
        ui.onNodeWithText("Подкасты скачанное").assertExists()
        ui.onNodeWithContentDescription("Убрать выпуск из избранного").performClick()
        ui.onNodeWithText(ep.title).assertDoesNotExist()
        ui.runOnIdle { assertEquals(listOf(h, h), toggled) }
    }
}
