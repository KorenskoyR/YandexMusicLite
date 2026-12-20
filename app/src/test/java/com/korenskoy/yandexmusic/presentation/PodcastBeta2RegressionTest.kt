package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.korenskoy.yandexmusic.data.podcast.*
import com.korenskoy.yandexmusic.presentation.podcast.*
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
@Config(sdk = [35], application = Application::class, qualifiers = "ru-rRU-w412dp-h900dp-xhdpi")
class PodcastBeta2RegressionTest {
    @get:Rule val ui = createComposeRule()
    private val url = "https://publisher.example/show.rss"
    private val ep = PodcastEpisode("Сохранённый выпуск", "https://publisher.example/one.mp3", "audio/mpeg")
    private val original = PodcastNow(ep, feedTitle = "Тестовая передача", durationMs = 600_000, positionMs = 20_000)
    private val tag = "podcast-episode-cover"

    @Test fun scrubCommitsOnceAndBufferingDoesNotMoveOrResizeArtwork() {
        val now = mutableStateOf(original)
        val seeks = mutableListOf<Long>()
        ui.setContent { YandexMusicTheme {
            PodcastFullPlayer(now.value, { action ->
                if (action is PodcastAction.Seek) {
                    seeks.add(action.ms)
                    now.value = original.copy(positionMs = action.ms, playerStatus = "Подключаем поток подкаста…")
                }
            }, {})
        } }
        val cover = ui.onNodeWithTag(tag)
        val start = cover.fetchSemanticsNode().boundsInRoot
        ui.onNodeWithContentDescription("Позиция в треке").performTouchInput {
            swipe(Offset(width * .15f, centerY), Offset(width * .75f, centerY), durationMillis = 520)
        }
        ui.onNodeWithText("Подключаем поток подкаста…").assertIsDisplayed()
        assertTrue(seeks.single() in 400_000L..480_000L)
        assertEquals(start, cover.fetchSemanticsNode().boundsInRoot)
        ui.runOnIdle { now.value = now.value.copy(playerStatus = null) }
        assertEquals(start, cover.fetchSemanticsNode().boundsInRoot)
    }

    @Test fun shortCoverDragReturnsAndLongCoverDragDismissesOnce() {
        var closed = 0
        ui.setContent {
            var open by remember { mutableStateOf(true) }
            YandexMusicTheme { if (open) PodcastFullPlayer(original, {}, { closed++; open = false }) }
        }
        val cover = ui.onNodeWithTag(tag)
        val start = cover.fetchSemanticsNode().boundsInRoot
        cover.performTouchInput { swipe(center, center + Offset(0f, 50f), durationMillis = 500) }
        ui.waitForIdle()
        assertEquals(start, cover.fetchSemanticsNode().boundsInRoot)
        assertEquals(0, closed)
        ui.mainClock.autoAdvance = false
        cover.performTouchInput {
            down(Offset(centerX, height * .08f))
            moveTo(Offset(centerX, height * .50f), delayMillis = 80)
            moveTo(Offset(centerX, height * .95f), delayMillis = 80)
        }
        ui.mainClock.advanceTimeBy(32)
        val held = cover.fetchSemanticsNode().boundsInRoot.top
        assertTrue("Cover must follow the finger", held > start.top + 24f)
        cover.performTouchInput { up() }
        ui.mainClock.advanceTimeBy(32)
        // The previous bug reset the entire surface to its original position for
        // a frame before starting slideOut. Check the release, not just eventual dismissal.
        val frames = ui.onAllNodesWithTag(tag).fetchSemanticsNodes()
        if (frames.isNotEmpty()) assertTrue("Cover snapped back after release", frames.single().boundsInRoot.top >= held - 3f)
        ui.mainClock.autoAdvance = true
        cover.assertDoesNotExist()
        assertEquals(1, closed)
    }

    @Test fun subscriptionRowsRemainPlayableWhilePublisherIsUnavailable() {
        val sub = PodcastSubscription(url, original.feedTitle)
        val saved = PodcastHistoryEntry(ep, url, sub.title, positionMs = original.positionMs)
        val actions = mutableListOf<PodcastAction>()
        ui.setContent {
            var state by remember { mutableStateOf(PodcastUiState(catalogStarted = true, feeds = listOf(sub))) }
            YandexMusicTheme { PodcastScreen(state, { action ->
                actions.add(action)
                when(action) {
                    is PodcastAction.Open -> state = state.copy(selectedUrl = action.url, feed = localSubscriptionFeed(sub, listOf(saved)),
                        feedNotice = "Показан сохранённый список.")
                    is PodcastAction.Play -> state = state.copy(now = original)
                    else -> Unit
                }
            }) }
        }
        ui.onNodeWithText("Медиатека").performClick()
        ui.onNode(hasScrollAction()).performScrollToNode(hasText(sub.title))
        ui.onNodeWithText(sub.title).performClick()
        ui.onNodeWithText(ep.title).performClick()
        ui.onNodeWithContentDescription("Свернуть плеер", ignoreCase = true).assertExists()
        assertEquals(url, actions.filterIsInstance<PodcastAction.Open>().single().url)
        assertEquals(ep, actions.filterIsInstance<PodcastAction.Play>().single().episode)
    }
}
