package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.runtime.*
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.korenskoy.yandexmusic.data.podcast.PodcastEpisode
import com.korenskoy.yandexmusic.data.podcast.PodcastFeed
import com.korenskoy.yandexmusic.data.podcast.PodcastHistoryEntry
import com.korenskoy.yandexmusic.presentation.podcast.PodcastAction
import com.korenskoy.yandexmusic.presentation.podcast.PodcastFullPlayer
import com.korenskoy.yandexmusic.presentation.podcast.PodcastNow
import com.korenskoy.yandexmusic.presentation.podcast.PodcastScreen
import com.korenskoy.yandexmusic.presentation.podcast.PodcastUiState
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Successful retry after a long rebuffer, separate from publisher rejection. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "ru-rRU-w412dp-h900dp-xhdpi")
class PodcastStallRecoveryUiTest {
    @get:Rule val ui = createComposeRule()

    @Test fun rebufferFailureClearsOnRetryAndRestoresTransportInTheSamePlayer() {
        val ep = PodcastEpisode("Электричество в природе", "https://publisher.example/scitech.mp3", "audio/mpeg")
        val feed = PodcastFeed("Лаборатория", "https://publisher.example/scitech.xml", listOf(ep))
        val entry = PodcastHistoryEntry(ep, feed.url, feed.title)
        val bufferingText = "Подключаем поток подкаста…"
        val initializing = PodcastNow(ep, entry = entry, feedTitle = feed.title,
            playing = true, positionMs = 42_000L, durationMs = 240_000L, playerStatus = bufferingText)
        val player = mutableStateOf<PodcastNow?>(null)
        val actions = mutableListOf<PodcastAction>()
        ui.setContent {
            YandexMusicTheme {
                var expanded by remember { mutableStateOf(false) }
                val dispatch: (PodcastAction) -> Unit = { action ->
                    actions.add(action)
                    when (action) {
                        is PodcastAction.Play -> player.value = initializing
                        PodcastAction.Toggle -> player.value = initializing
                        is PodcastAction.Seek -> player.value = requireNotNull(player.value).copy(positionMs = action.ms)
                        else -> Unit
                    }
                }
                PodcastScreen(PodcastUiState(catalogStarted = true, selectedUrl = feed.url, feed = feed, now = player.value),
                    dispatch, openPlayer = { expanded = true }, playerOpen = expanded)
                if (expanded) player.value?.let { PodcastFullPlayer(it, dispatch) { expanded = false } }
            }
        }

        val retry = "Повторить воспроизведение"
        ui.onNodeWithText(ep.title).performClick()
        ui.onNodeWithText(bufferingText).assertIsDisplayed()
        ui.onNodeWithText(retry).assertDoesNotExist()
        ui.runOnIdle {
            player.value = initializing.copy(playing = false, canRetry = true,
                playerStatus = "Аудио не возобновилось вовремя. Повторите попытку.")
        }
        ui.onNodeWithText("Аудио не возобновилось вовремя", substring = true).assertIsDisplayed()
        ui.onNodeWithText(retry).assertIsDisplayed().performClick()
        ui.onNodeWithText(bufferingText).assertIsDisplayed()
        ui.onNodeWithText(retry).assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(1, actions.count { it == PodcastAction.Toggle })
            player.value = initializing.copy(playerStatus = null, quality = "MP3 · 192 кбит/с")
        }

        ui.onNodeWithText(bufferingText).assertDoesNotExist()
        ui.onNodeWithContentDescription("Пауза").assertIsDisplayed()
        ui.onNodeWithContentDescription("Вперёд на 30 секунд").performClick()
        ui.runOnIdle { assertEquals(72_000L, actions.filterIsInstance<PodcastAction.Seek>().single().ms) }
        ui.onNodeWithContentDescription("Свернуть плеер").performClick()
        ui.onNodeWithContentDescription("Свернуть плеер").assertDoesNotExist()
        ui.onNodeWithText(ep.title).assertIsDisplayed()
        ui.runOnIdle { assertEquals(listOf(ep), actions.filterIsInstance<PodcastAction.Play>().map { it.episode }) }
    }
}
