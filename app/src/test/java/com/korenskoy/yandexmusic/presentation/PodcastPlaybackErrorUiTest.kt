package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.korenskoy.yandexmusic.data.podcast.PodcastEpisode
import com.korenskoy.yandexmusic.data.podcast.EpisodeHttpError
import com.korenskoy.yandexmusic.data.player.podcastPlaybackFailure
import com.korenskoy.yandexmusic.data.podcast.PodcastFeed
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

/** The real screens with an injected player failure; no audio engine, network, or account. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "ru-rRU-w412dp-h900dp-xhdpi")
class PodcastPlaybackErrorUiTest {
    @get:Rule val ui = createComposeRule()

    @Test fun rejectedStreamCanRetryAndReturnToFeedThenCatalogue() {
        val ep = PodcastEpisode("Электричество в природе", "https://publisher.example/scitech.mp3", "audio/mpeg")
        val feed = PodcastFeed("Лаборатория", "https://publisher.example/scitech.xml", listOf(ep))
        val playback = mutableStateOf<PodcastNow?>(null)
        val denial = podcastPlaybackFailure(EpisodeHttpError(403), "ERROR_IO_UNSPECIFIED")
        var attempts = 0
        var backedOut = 0
        ui.setContent {
            YandexMusicTheme {
                var inFeed by remember { mutableStateOf(true) }
                var expanded by remember { mutableStateOf(false) }
                val dispatch: (PodcastAction) -> Unit = { event ->
                    when (event) {
                        is PodcastAction.Play -> {
                            assertEquals(ep, event.episode)
                            playback.value = PodcastNow(ep, feedTitle = feed.title,
                                playing = true, playerStatus = "Подключаем поток подкаста…")
                        }
                        PodcastAction.Toggle -> {
                            attempts += 1
                            playback.value = requireNotNull(playback.value).copy(
                                playing = true, canRetry = false, playerStatus = "Подключаем поток подкаста…")
                        }
                        PodcastAction.Back -> { backedOut += 1; inFeed = false }
                        else -> Unit
                    }
                }
                // Same external-player wiring as MainScreen, without its authenticated music dependencies.
                PodcastScreen(PodcastUiState(catalogStarted = true,
                    selectedUrl = feed.url.takeIf { inFeed }, feed = feed.takeIf { inFeed }, now = playback.value),
                    dispatch, openPlayer = { expanded = true }, playerOpen = expanded)
                if (expanded) playback.value?.let { PodcastFullPlayer(it, dispatch) { expanded = false } }
            }
        }

        ui.onNodeWithText(ep.title).performClick()
        ui.onNodeWithText("Подключаем поток подкаста…").assertIsDisplayed()
        fun deny() = ui.runOnIdle {
            playback.value = requireNotNull(playback.value).copy(playing = false, playerStatus = denial, canRetry = true)
        }

        deny()
        ui.onNodeWithText("HTTP 403", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Повторить воспроизведение").performClick()
        ui.onNodeWithText("Подключаем поток подкаста…").assertIsDisplayed()
        ui.runOnIdle { assertEquals(1, attempts) }
        deny()
        ui.onNodeWithText("HTTP 403", substring = true).assertIsDisplayed()
        ui.onNodeWithContentDescription("Свернуть плеер").performClick()
        ui.onNodeWithContentDescription("Свернуть плеер").assertDoesNotExist()
        ui.onNodeWithText(ep.title).assertIsDisplayed()
        ui.onNodeWithContentDescription("Назад").performClick()
        ui.onNodeWithText("Каталог").assertIsDisplayed()
        ui.runOnIdle { assertEquals(1, backedOut) }
    }
}
