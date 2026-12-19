package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.korenskoy.yandexmusic.data.podcast.PublicPodcastEpisode
import com.korenskoy.yandexmusic.data.podcast.PublicPodcastFeed
import com.korenskoy.yandexmusic.presentation.podcast.PublicPodcastBrowser
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Exercises the actual browser content without a real network request or playing audio. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "ru-rRU-w412dp-h850dp")
class PublicPodcastBrowserTest {
    @get:Rule val ui = createComposeRule()

    @Test fun explicitLoadThenExplicitEpisodePick() {
        val link = "https://publisher.example/rss"
        val episode = PublicPodcastEpisode("Голоса города", "https://publisher.example/city.mp3")
        val selected = mutableListOf<String>()
        val submitted = mutableListOf<String>()
        ui.setContent { YandexMusicTheme {
            var url by remember { mutableStateOf("") }
            var feed by remember { mutableStateOf<PublicPodcastFeed?>(null) }
            PublicPodcastBrowser(url, { url = it }, false, false, feed, null, onLoad = {
                submitted += url
                feed = PublicPodcastFeed("Архив звука", listOf(episode))
            }, onEpisode = { selected += it })
        } }

        ui.onNodeWithText("Открыть ленту").assertIsNotEnabled()
        ui.onNodeWithText("Публичная HTTPS-ссылка на RSS").performTextInput(link)
        ui.runOnIdle { assertEquals(emptyList<String>(), submitted) }
        ui.onNodeWithText("Открыть ленту").performClick()
        ui.onNodeWithText("Архив звука").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(listOf(link), submitted)
            assertEquals(emptyList<String>(), selected)
        }
        ui.onNodeWithText(episode.title).performClick()
        ui.runOnIdle { assertEquals(listOf(episode.audioUrl), selected) }
    }

    @Test fun failedFeedRemainsRetryableWithoutClaimingAnEpisodeWasLoaded() {
        var requests = 0
        ui.setContent { YandexMusicTheme {
            PublicPodcastBrowser("https://publisher.example/rss", {}, false, true, null, null,
                onLoad = { requests++ }, onEpisode = { error("No episode should be selectable") })
        } }
        ui.onNodeWithText("Не удалось открыть RSS. Проверьте ссылку и подключение.").assertIsDisplayed()
        ui.onNodeWithText("Открыть ленту").performClick()
        ui.runOnIdle { assertEquals(1, requests) }
    }
}
