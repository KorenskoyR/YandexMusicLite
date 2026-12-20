package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.korenskoy.yandexmusic.data.podcast.PodcastDownload
import com.korenskoy.yandexmusic.data.podcast.PodcastEpisode
import com.korenskoy.yandexmusic.data.podcast.PodcastHistoryEntry
import com.korenskoy.yandexmusic.presentation.podcast.PodcastAction
import com.korenskoy.yandexmusic.presentation.podcast.PodcastFullPlayer
import com.korenskoy.yandexmusic.presentation.podcast.PodcastNow
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** UI checks for a pre-existing offline copy, download recovery, and playback controls. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "ru-rRU-w412dp-h900dp-xhdpi")
class PodcastOfflineAndControlsUiTest {
    @get:Rule val ui = createComposeRule()

    private val episode = PodcastEpisode("Электричество в природе", "https://publisher.example/scitech.mp3", "audio/mpeg")
    private val entry = PodcastHistoryEntry(episode, "https://publisher.example/scitech.xml", "Лаборатория")
    private val normal = PodcastNow(episode = episode, entry = entry, feedTitle = entry.feedTitle,
        durationMs = 180_000L, positionMs = 42_000L)
    private val current = mutableStateOf(normal)
    private val actions = mutableListOf<PodcastAction>()

    private fun render(now: PodcastNow) {
        current.value = now
        ui.setContent { YandexMusicTheme { PodcastFullPlayer(current.value, { actions.add(it) }, {}) } }
    }

    @Test fun streamRejectionOffersRetryAndAnExistingOfflineCopyResumesSameEpisode() {
        render(normal.copy(durationMs = 0L, canRetry = true,
            playerStatus = "Сервер аудио отклонил запрос (HTTP 403)."))
        val retry = "Повторить воспроизведение"
        val listenOffline = "Слушать офлайн"

        ui.onNodeWithText(listenOffline).assertDoesNotExist()
        ui.onNodeWithText(retry).assertIsDisplayed().performClick()
        ui.runOnIdle {
            assertEquals(listOf<PodcastAction>(PodcastAction.Toggle), actions)
            current.value = current.value.copy(download = PodcastDownload(entry, bytes = 524_288L,
                total = 524_288L, ready = true))
        }

        ui.onNodeWithText(retry).assertDoesNotExist()
        ui.onNodeWithText(listenOffline).assertIsDisplayed().performClick()
        ui.runOnIdle {
            assertEquals(listOf(PodcastAction.Resume(entry)), actions.filterIsInstance<PodcastAction.Resume>())
            current.value = current.value.copy(offline = true, canRetry = false, playerStatus = null)
        }
        ui.onNodeWithText("Офлайн · 512 КБ").assertIsDisplayed()
        ui.onNodeWithText(listenOffline).assertDoesNotExist()
    }

    @Test fun readyEpisodeShowsDeleteAndRemovalRequiresConfirmation() {
        render(normal.copy(download = PodcastDownload(entry, 500L, 500L, true)))
        ui.onNodeWithContentDescription("Скачать на устройство").assertDoesNotExist()
        ui.onNodeWithContentDescription("Удалить скачанный выпуск").performClick()
        ui.onNodeWithText("Отмена").performClick()
        ui.runOnIdle { assertTrue(actions.isEmpty()) }
        ui.onNodeWithContentDescription("Удалить скачанный выпуск").performClick()
        ui.onNodeWithText("Удалить").performClick()
        ui.runOnIdle { assertEquals(listOf<PodcastAction>(PodcastAction.RemoveDownload(entry)), actions) }
    }

    @Test fun downloadErrorCanRetryExactEpisodeOrDismiss() {
        render(normal.copy(downloadError = "Скачать выпуск не удалось."))
        ui.onNodeWithText("Скачать выпуск не удалось.").assertIsDisplayed()
        ui.onNodeWithText("Повторить загрузку").performClick()
        ui.onNodeWithText("Понятно").performClick()
        ui.runOnIdle {
            assertEquals(listOf<PodcastAction>(PodcastAction.Download(entry), PodcastAction.ClearDownloadError), actions)
        }
    }

    @Test fun fiveControlsShareOneRowInMusicPlayerOrder() {
        render(normal)
        val labels = listOf("Скачать на устройство", "Назад на 15 секунд", "Воспроизвести",
            "Вперёд на 30 секунд", "Добавить выпуск в избранное")
        val centers = labels.map { label ->
            ui.onNodeWithContentDescription(label).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center
        }
        assertTrue("Expected Download, −15, Play, +30, Heart from left to right: $centers",
            centers.zipWithNext().all { (left, right) -> left.x < right.x })
        assertTrue("Expected one shared row, not another Download chip above it: $centers",
            centers.maxOf { it.y } - centers.minOf { it.y } <= 2f)
    }

    @Test fun onlyAvailableEpisodeActionsAreShown() {
        render(normal.copy(hasNext = true, durationMs = 0))
        ui.onNodeWithContentDescription("Назад на 15 секунд").assertDoesNotExist()
        ui.onNodeWithContentDescription("Вперёд на 30 секунд").assertDoesNotExist()
        ui.onNodeWithContentDescription("Предыдущий выпуск").assertDoesNotExist()
        ui.onNodeWithContentDescription("Субтитры").assertDoesNotExist()
        ui.onNodeWithContentDescription("Темы выпуска").assertDoesNotExist()
        ui.onNodeWithContentDescription("Следующий выпуск").assertIsDisplayed().performClick()
        ui.runOnIdle { current.value = normal.copy(hasPrevious = true) }
        ui.onNodeWithContentDescription("Следующий выпуск").assertDoesNotExist()
        ui.onNodeWithContentDescription("Предыдущий выпуск").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(listOf(PodcastAction.Next, PodcastAction.Previous), actions) }
    }
}
