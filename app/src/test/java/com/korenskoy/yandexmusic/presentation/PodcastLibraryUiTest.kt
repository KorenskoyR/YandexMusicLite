package com.korenskoy.yandexmusic.presentation

import android.app.Application
import android.content.ContextWrapper
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.korenskoy.yandexmusic.data.podcast.*
import com.korenskoy.yandexmusic.presentation.podcast.*
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import java.io.File
import org.robolectric.RuntimeEnvironment
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Real Compose screen: discover a show without pasting a feed, follow it, find it in library. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h950dp")
class PodcastLibraryUiTest {
    @get:Rule val ui = createComposeRule()
    val show = PodcastDirectoryShow("Звуки космоса", "Студия", "https://publisher.example/rss", "https://podcasts.apple.com/ru/podcast/id123")
    val ep = PodcastEpisode("Запуск", "https://publisher.example/orbit.mp3", "audio/mpeg")
    val feed = PodcastFeed(show.title, show.feedUrl, listOf(ep))
    @Test fun radioTWorksWithoutAppleAndKeepsExistingFeedKey() {
        var opened: String? = null
        val old = "https://feeds.feedburner.com/Radio-t"
        ui.setContent { YandexMusicTheme {
            PodcastScreen(PodcastUiState(catalogStarted = true, catalogQuery = "Радио–Т 1041",
                feeds = listOf(PodcastSubscription(old, "Моя лента")),
                catalogError = "Каталог сейчас недоступен."), { action ->
                if (action is PodcastAction.Open) opened = action.url
            })
        } }
        ui.onNodeWithText("Радио-Т").performClick()
        ui.runOnIdle { assertEquals(old, opened) }
        ui.onNodeWithText("Ничего не найдено").assertDoesNotExist()
    }

    @Test fun browseFollowAndReturnWithoutRss() {
        var delivered: PodcastEpisode? = null
        ui.setContent {
            var state by remember { mutableStateOf(PodcastUiState(catalogStarted = true, shows = listOf(show))) }
            YandexMusicTheme { PodcastScreen(state, { action ->
                when (action) {
                    is PodcastAction.Open -> state = state.copy(selectedUrl = action.url, feed = feed)
                    PodcastAction.FollowCurrent -> state = state.copy(feeds = listOf(PodcastSubscription(feed.url, feed.title)))
                    PodcastAction.Back -> state = state.copy(selectedUrl = null, feed = null)
                    is PodcastAction.Play -> delivered = action.episode
                    else -> Unit
                }
            }) }
        }
        ui.onNodeWithText("Добавить RSS-ленту").assertDoesNotExist()
        ui.onNodeWithText(show.title).performClick()
        ui.onNodeWithText("Подписаться").performClick()
        ui.onNodeWithText("В подписках").assertExists()
        ui.onNodeWithContentDescription("Назад").performClick()
        ui.onNodeWithText("Медиатека").performClick()
        ui.onNodeWithText(show.title).performClick()
        ui.onNodeWithText(ep.title).performClick()
        ui.runOnIdle { assertEquals(ep, delivered) }
    }
    @get:Rule val folder = TemporaryFolder()

    @Test fun feedRowsShowReopenedListeningHistoryWithoutMaskingOfflineState() {
        val ctx = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getNoBackupFilesDir(): File = folder.root
        }
        fun item(id: String) = PodcastHistoryEntry(
            ep.copy(title = id, guid = id, audioUrl = "https://publisher.example/$id.mp3"), feed.url, feed.title)
        val part = item("part")
        val done = item("done")
        val unknown = item("live")
        val fresh = item("fresh").copy(episode = part.episode.copy(guid = "fresh", title = "fresh"))
        PodcastHistory(ctx).use { db ->
            db.begin(part); db.checkpoint(part, 32000, 100000, false, true)
            db.begin(done); db.checkpoint(done, 100000, 100000, true, true)
            db.begin(unknown); db.checkpoint(unknown, 42000, 0, false, true)
            val foreign = fresh.copy(feedUrl = "https://other.example/rss")
            db.begin(foreign); db.checkpoint(foreign, 60000, 100000, false, true)
        }
        val restored = PodcastHistory(ctx).use { it.entries.value }
        val revised = part.episode.copy(audioUrl = "https://publisher.example/changed.mp3")
        val episodes = feed.copy(episodes = listOf(revised, done.episode, unknown.episode, fresh.episode))
        val download = PodcastDownload(part.copy(episode = revised), 2048, ready = true)
        ui.setContent {
            var state by remember { mutableStateOf(PodcastUiState(catalogStarted = true, shows = listOf(show),
                history = restored, downloads = mapOf(PodcastDownloads.keyFor(part) to download))) }
            YandexMusicTheme { PodcastScreen(state, { if (it is PodcastAction.Open)
                state = state.copy(selectedUrl = it.url, feed = episodes) }) }
        }
        ui.onNode(hasScrollAction() and hasAnyDescendant(hasText("Каталог"))).performScrollToNode(hasText(show.title))
        ui.onNodeWithText(show.title).performClick()
        ui.onNodeWithText("Прослушано 32%").assertIsDisplayed()
        ui.onNodeWithText("Офлайн · 2 КБ").assertIsDisplayed()
        ui.onNodeWithContentDescription("Удалить скачанный выпуск").assertIsDisplayed()
        ui.onNodeWithText("Прослушано").assertIsDisplayed()
        ui.onNodeWithText("Остановились на 0:42").assertIsDisplayed()
        ui.onAllNodesWithText("Прослушано", substring = true, useUnmergedTree = true).assertCountEquals(2)
        ui.onNode(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo,
            ProgressBarRangeInfo(.32f, 0f..1f)), useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("fresh").assertIsDisplayed()
    }

    @Test fun favoritesAndDownloadsKeepRealHistoryAndNeverAnnounceCompletionFromPositionAlone() {
        val stale = PodcastHistoryEntry(ep, feed.url, feed.title)
        val current = stale.copy(positionMs = 100000, durationMs = 100000)
        val download = PodcastDownload(stale, 0, ready = true)
        ui.setContent { YandexMusicTheme {
            PodcastScreen(PodcastUiState(catalogStarted = true, favorites = listOf(stale), history = listOf(current),
                downloads = mapOf(PodcastDownloads.keyFor(stale) to download)), {})
        } }
        ui.onNodeWithText("Медиатека").performClick()
        ui.onAllNodesWithText("Прослушано 99%", useUnmergedTree = true).assertCountEquals(2)
        ui.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo,
            ProgressBarRangeInfo(.99f, 0f..1f)), useUnmergedTree = true).assertCountEquals(2)
        ui.onNodeWithText("Прослушано").assertDoesNotExist()
    }

    @Test fun continueWithoutSubscriptionUsesEpisodeAndSavedTime() {
        val entry = PodcastHistoryEntry(ep, feed.url, feed.title, positionMs = 62_000, durationMs = 420_000)
        var resumed: PodcastHistoryEntry? = null
        ui.setContent { YandexMusicTheme {
            PodcastScreen(PodcastUiState(catalogStarted = true, history = listOf(entry)), {
                if (it is PodcastAction.Resume) resumed = it.entry
            })
        } }
        ui.onNodeWithText("Продолжить").assertExists()
        ui.onNodeWithText("${feed.title} · С 1:02").performClick()
        ui.runOnIdle { assertEquals(entry, resumed) }
    }
    @Test fun typingDispatchesLiveSearchAndClearRestoresCatalog() {
        val actions = mutableListOf<PodcastAction>()
        ui.setContent {
            YandexMusicTheme { PodcastScreen(PodcastUiState(catalogStarted = true), { actions += it }) }
        }
        ui.onNodeWithText("Найти подкаст").performTextInput("космос")
        ui.runOnIdle { assertEquals(listOf<PodcastAction>(PodcastAction.SearchEdit("космос")), actions) }
        ui.onNodeWithText("космос").assertIsFocused()
        ui.onNodeWithContentDescription("Очистить поиск").performClick()
        ui.runOnIdle {
            assertEquals(listOf<PodcastAction>(PodcastAction.SearchEdit("космос"), PodcastAction.SearchEdit("")), actions)
        }
    }

    @Test fun searchButtonStillSubmitsImmediately() {
        val actions = mutableListOf<PodcastAction>()
        ui.setContent {
            YandexMusicTheme { PodcastScreen(PodcastUiState(catalogStarted = true), { actions += it }) }
        }
        ui.onNodeWithText("Найти подкаст").performTextInput("космос")
        ui.onNodeWithContentDescription("Искать").performClick()
        ui.runOnIdle {
            assertEquals(listOf<PodcastAction>(PodcastAction.SearchEdit("космос"), PodcastAction.Search("космос")), actions)
        }
    }
}
