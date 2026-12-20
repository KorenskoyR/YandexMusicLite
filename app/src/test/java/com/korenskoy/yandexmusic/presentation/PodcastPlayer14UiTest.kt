package com.korenskoy.yandexmusic.presentation

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.asAndroidBitmap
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
import java.io.File

/**
 * Runs against composables, not source strings. Fake shows & publisher metadata; no account, network or audio.
 * Optional: PODCAST_UI_PREVIEWS=1 ./gradlew :app:testDebugUnitTest --tests '*PodcastPlayer14UiTest'
 * PNGs appear under app/build/reports/podcast-1.4-preview/. No screenshot accesses the device's apps.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "ru-rRU-w412dp-h900dp-xhdpi")
class PodcastPlayer14UiTest {
    @get:Rule val ui = createComposeRule()

    private val studio = "Бюро звука"
    private val publisher = "https://publisher.example"
    private val chapter = PodcastChapter(115_000, "Глава вторая: долгота")
    private val show = PodcastDirectoryShow("Атлас ночи", studio, "$publisher/atlas.xml", "https://podcasts.apple.com/ru/podcast/id12345")
    private val extra = listOf("Открытый океан", "Архитектура звука", "Физика города").mapIndexed { i, t ->
        PodcastDirectoryShow(t, studio, "$publisher/show-$i.xml", "https://podcasts.apple.com/ru/podcast/id1234$i")
    }
    private val ep = PodcastEpisode("Как измерить расстояние до звёзд", "$publisher/stars.mp3", "audio/mpeg",
        transcriptUrl = "$publisher/stars.vtt", transcriptType = "text/vtt", inlineChapters = listOf(chapter))
    private val feed = PodcastFeed(show.title, show.feedUrl, listOf(ep))
    private val sampleNow = PodcastNow(ep, positionMs = 62_000, durationMs = 1_800_000,
        quality = "MP3 · ≈128 кбит/с · 44,1 кГц", chapters = listOf(chapter), caption = "Свет дошёл до нас спустя годы.", feedTitle = show.title)
    private val events = mutableListOf<PodcastAction>()

    /** Use either visible text or accessibility descriptions; only the actionable node counts. */
    private fun tapLabel(name: String) = ui.onNode(
        hasClickAction() and (hasContentDescription(name, substring = true, ignoreCase = true) or
            hasText(name, substring = true, ignoreCase = true))
    ).performClick()

    private fun render(fromFeed: Boolean = true) {
        ui.setContent {
            var state by remember { mutableStateOf(PodcastUiState(catalogStarted = true,
                shows = listOf(show) + extra, selectedUrl = show.feedUrl.takeIf { fromFeed }, feed = feed.takeIf { fromFeed })) }
            YandexMusicTheme {
                PodcastScreen(state, { action ->
                    events.add(action)
                    state = when (action) {
                        is PodcastAction.Open -> state.copy(selectedUrl = action.url, feed = feed)
                        is PodcastAction.Play -> state.copy(now = sampleNow)
                        is PodcastAction.Speed -> state.copy(now = state.now?.copy(speed = action.value))
                        is PodcastAction.Seek -> state.copy(now = state.now?.copy(positionMs = action.ms))
                        PodcastAction.Toggle -> state.copy(now = state.now?.let { it.copy(playing = !it.playing) })
                        PodcastAction.Back -> state.copy(selectedUrl = null, feed = null)
                        else -> state
                    }
                })
            }
        }
        ui.waitForIdle()
    }

    private fun enterPlayer() {
        render()
        ui.onNodeWithText(ep.title).performClick()
        ui.onNodeWithContentDescription("Свернуть плеер", ignoreCase = true).assertExists()
        ui.runOnIdle { assertEquals(ep, events.filterIsInstance<PodcastAction.Play>().single().episode) }
    }

    @Test fun speedChangesWithoutLeavingPlayerAndCollapseKeepsOpenFeed() {
        enterPlayer()
        tapLabel("Скорость воспроизведения")
        ui.onNodeWithText("1,5×").performClick()
        ui.runOnIdle { assertEquals(1.5f, events.filterIsInstance<PodcastAction.Speed>().single().value, 0f) }
        tapLabel("Свернуть плеер")
        ui.onNodeWithContentDescription("Назад", ignoreCase = true).assertExists()
        ui.runOnIdle { assertFalse(events.contains(PodcastAction.Back)) }
    }

    @Test fun audioInformationReportsDecoderNotNominalFeedMime() {
        enterPlayer()
        tapLabel("Качество звука")
        ui.onNodeWithText("Кодек: MP3").assertIsDisplayed()
        ui.onNodeWithText("Частота дискретизации: 44,1 кГц").assertIsDisplayed()
        ui.onNodeWithText("Битрейт: ≈128 кбит/с").assertIsDisplayed()
        ui.onNodeWithText("Это оценка среднего битрейта", substring = true).assertIsDisplayed()
    }

    @Test fun skipButtonsAndPauseControlTheEpisode() {
        enterPlayer()
        tapLabel("Назад на 15 секунд")
        tapLabel("Вперёд на 30 секунд")
        ui.runOnIdle { assertEquals(listOf(47_000L,77_000L), events.filterIsInstance<PodcastAction.Seek>().map { it.ms }) }
        // Restrict to the modal player: a second play/pause button lives in the underlying feed.
        ui.onNode(hasContentDescription("Воспроизвести") and hasAnyAncestor(isDialog())).performClick()
        ui.onNode(hasContentDescription("Пауза") and hasAnyAncestor(isDialog())).assertExists()
        ui.runOnIdle { assertEquals(1, events.count { it == PodcastAction.Toggle }) }
    }

    @Test fun chapterSelectionSeeksInsideSameEpisode() {
        enterPlayer()
        tapLabel("Темы выпуска")
        ui.onNodeWithText(chapter.title).performClick()
        ui.runOnIdle { assertEquals(chapter.startMs, events.filterIsInstance<PodcastAction.Seek>().single().ms) }
    }

    @Test fun transcriptUsesCurrentCue() {
        enterPlayer()
        tapLabel("Субтитры")
        ui.onNodeWithText(sampleNow.caption!!).assertExists()
    }

    /** Test fixture documents the actual fallback-art rendering when a publisher doesn't provide covers. */
    @Test fun catalogueAndPlayerPreviews() {
        render(fromFeed = false)
        ui.onNodeWithText("Каталог").assertExists()
        snapshot("01-catalog")
        ui.onNodeWithText(show.title).performClick()
        snapshot("02-feed")
        ui.onNodeWithText(ep.title).performClick()
        ui.onNodeWithContentDescription("Свернуть плеер", ignoreCase = true).assertExists()
        snapshot("03-player")
    }

    private fun snapshot(name: String) {
        if (System.getenv("PODCAST_UI_PREVIEWS") != "1") return
        ui.waitForIdle()
        // A popup is its own Compose root; order is undefined when both windows are visible.
        val node = if(name=="03-player") ui.onNode(isDialog()) else ui.onRoot()
        val bitmap = node.captureToImage().asAndroidBitmap()
        check(bitmap.width > 100 && bitmap.height > 100)
        val folder = File("build/reports/podcast-1.4-preview").apply { mkdirs() }
        File(folder, "$name.png").outputStream().use { out -> check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) }
    }
}
