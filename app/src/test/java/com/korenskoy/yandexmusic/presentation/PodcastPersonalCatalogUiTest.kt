package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.korenskoy.yandexmusic.data.podcast.PodcastDirectoryShow
import com.korenskoy.yandexmusic.data.podcast.PodcastPersonalShow
import com.korenskoy.yandexmusic.data.podcast.PodcastStorefront
import com.korenskoy.yandexmusic.data.podcast.RadioTOfficial
import com.korenskoy.yandexmusic.presentation.podcast.PodcastAction
import com.korenskoy.yandexmusic.presentation.podcast.PodcastScreen
import com.korenskoy.yandexmusic.presentation.podcast.PodcastSubscription
import com.korenskoy.yandexmusic.presentation.podcast.PodcastUiState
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
@Config(sdk = [35], application = Application::class, qualifiers = "ru-rRU-w412dp-h950dp-xhdpi")
class PodcastPersonalCatalogUiTest {
    @get:Rule val ui = createComposeRule()

    private val radioAlias = "https://feeds.feedburner.com/Radio-t"
    private val first = PodcastDirectoryShow("Звуки космоса", "Студия", "https://publisher.example/rss",
        "https://podcasts.apple.com/ru/podcast/id123")
    private val second = first.copy(title = "Наука сегодня", feedUrl = "https://publisher.example/science.xml")
    private val openActions = mutableListOf<PodcastAction.Open>()

    @Test fun noHistoryDoesNotInventAFeaturedShowAndKeepsFirstDirectoryResult() {
        ui.setContent { YandexMusicTheme {
            PodcastScreen(PodcastUiState(catalogStarted = true, shows = listOf(first, second)), {
                if (it is PodcastAction.Open) openActions += it
            })
        } }
        ui.onNodeWithText("ЧАСТО ОТКРЫВАЕШЬ").assertDoesNotExist()
        ui.onNodeWithText("ТВОЙ ВЫБОР").assertDoesNotExist()
        ui.onNodeWithText("В ФОКУСЕ").assertDoesNotExist()
        ui.onNodeWithText("Радио-Т").assertIsDisplayed()
        ui.onNodeWithText(first.title).performClick()
        ui.runOnIdle { assertEquals(listOf(PodcastAction.Open(first.feedUrl)), openActions) }
    }

    @Test fun savedRadioAliasIsTheOnlyRadioCardAndKeepsTheOriginalSubscriptionKey() {
        val hero = PodcastPersonalShow(title = "Радио-Т", feedUrl = radioAlias, frequent = true)
        val duplicate = first.copy(title = "Радио-Т из каталога", feedUrl = RadioTOfficial.RSS)
        ui.setContent { YandexMusicTheme {
            PodcastScreen(PodcastUiState(catalogStarted = true, personalized = hero, shows = listOf(duplicate, first)), {
                if (it is PodcastAction.Open) openActions += it
            })
        } }
        ui.onNodeWithText("ЧАСТО ОТКРЫВАЕШЬ").assertIsDisplayed()
        ui.onAllNodesWithText("Радио-Т").assertCountEquals(1)
        ui.onNodeWithText("Радио-Т из каталога").assertDoesNotExist()
        ui.onNodeWithText(first.title).assertIsDisplayed()
        ui.onNodeWithText("Радио-Т").performClick()
        ui.runOnIdle { assertEquals(listOf(PodcastAction.Open(radioAlias, fromSearch = false)), openActions) }
    }

    @Test fun categoryHidePersonalHeroAndKeepItsMatchingShowInResults() {
        val hero = PodcastPersonalShow(title = first.title, feedUrl = first.feedUrl)
        ui.setContent { YandexMusicTheme {
            var state by remember { mutableStateOf(PodcastUiState(catalogStarted = true,
                storefront = PodcastStorefront.INTERNATIONAL, personalized = hero, shows = listOf(first, second))) }
            PodcastScreen(state, { action ->
                when (action) {
                    is PodcastAction.Search -> state = state.copy(catalogQuery = action.query)
                    is PodcastAction.Open -> openActions += action
                    else -> Unit
                }
            })
        } }
        ui.onNodeWithText("ТВОЙ ВЫБОР").assertIsDisplayed()
        ui.onNodeWithText("Международные").assertIsDisplayed()
        ui.onNodeWithText("История").performClick()
        ui.onNodeWithText("Поиск: History").assertIsDisplayed()
        ui.onNodeWithText("ТВОЙ ВЫБОР").assertDoesNotExist()
        ui.onNodeWithText(first.title).performClick()
        ui.runOnIdle { assertEquals(listOf(PodcastAction.Open(first.feedUrl, fromSearch = true)), openActions) }
    }

    @Test fun exactRadioSearchStillUsesTheDirectFeedAndCountsAsSearch() {
        ui.setContent { YandexMusicTheme {
            PodcastScreen(PodcastUiState(catalogStarted = true, catalogQuery = "Радио–Т 1043",
                storefront = PodcastStorefront.INTERNATIONAL,
                personalized = PodcastPersonalShow(title = "Радио-Т", feedUrl = radioAlias, frequent = true),
                feeds = listOf(PodcastSubscription(radioAlias, "Радио-Т"))), {
                if (it is PodcastAction.Open) openActions += it
            })
        } }
        ui.onNodeWithText("ЧАСТО ОТКРЫВАЕШЬ").assertDoesNotExist()
        ui.onNodeWithText("Радио-Т").performClick()
        ui.runOnIdle { assertEquals(listOf(PodcastAction.Open(radioAlias, fromSearch = true)), openActions) }
    }
}
