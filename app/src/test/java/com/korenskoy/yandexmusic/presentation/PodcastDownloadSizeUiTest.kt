package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.korenskoy.yandexmusic.data.podcast.PodcastEpisode
import com.korenskoy.yandexmusic.data.podcast.PodcastHistoryEntry
import com.korenskoy.yandexmusic.presentation.podcast.PodcastAction
import com.korenskoy.yandexmusic.presentation.podcast.PodcastDownloadControl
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
@Config(sdk = [35], application = Application::class, qualifiers = "ru-rRU-w412dp-h900dp-xhdpi")
class PodcastDownloadSizeUiTest {
    @get:Rule val ui = createComposeRule()

    private val ep = PodcastEpisode("Электричество в природе", "https://publisher.example/scitech.mp3", "audio/mpeg")
    private val entry = PodcastHistoryEntry(ep, "https://publisher.example/scitech.xml", "Лаборатория")
    private val actions = mutableListOf<PodcastAction>()
    private val checking = mutableStateOf(false)

    private fun render(size: Long?) {
        ui.setContent {
            YandexMusicTheme {
                PodcastDownloadControl(entry, download = null, onAction = {
                    actions.add(it)
                    if (it is PodcastAction.LookupSize) checking.value = true
                }, expectedBytes = size, isSizeLoading = checking.value)
            }
        }
        ui.onNodeWithContentDescription("Скачать на устройство").performClick()
    }

    @Test fun knownEstimateIsVisibleBeforeDownloadAndMakesNoLookupRequest() {
        render(12L * 1024 * 1024)
        ui.onNodeWithText("Размер: около 12 МБ").assertIsDisplayed()
        ui.runOnIdle { assertEquals(emptyList<PodcastAction>(), actions) }
        ui.onNodeWithText("Скачать").performClick()
        ui.runOnIdle { assertEquals(listOf<PodcastAction>(PodcastAction.Download(entry)), actions) }
    }

    @Test fun oneLookupAndUnknownSizeDoesNotPreventExplicitDownload() {
        render(null)
        ui.onNodeWithText("Уточняем размер…").assertIsDisplayed()
        ui.onNodeWithText("Скачать").assertIsNotEnabled()
        ui.runOnIdle {
            assertEquals(listOf<PodcastAction>(PodcastAction.LookupSize(entry)), actions)
            checking.value = false
        }
        ui.onNodeWithText("Сервер не сообщил размер.").assertIsDisplayed()
        ui.onNodeWithText("Скачать").performClick()
        ui.runOnIdle {
            assertEquals(listOf(PodcastAction.LookupSize(entry), PodcastAction.Download(entry)), actions)
        }
    }
}
