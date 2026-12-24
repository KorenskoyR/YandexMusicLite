package com.korenskoy.yandexmusic.presentation

import android.app.Application
import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.domain.model.CarLayout
import com.korenskoy.yandexmusic.presentation.car.CarScreen
import com.korenskoy.yandexmusic.presentation.car.LocalCarClock
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import com.korenskoy.yandexmusic.utils.LocalStreamQuality
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class CarQualityTransitionTest {
    @get:Rule val compose = createComposeRule()

    @Test
    @Config(qualifiers = "ru-w360dp-h800dp-port-xhdpi")
    fun portrait() = checkRow(landscape = false, dark = true)

    @Test
    @Config(qualifiers = "ru-w800dp-h360dp-land-xhdpi")
    fun landscape() = checkRow(landscape = true, dark = false)

    @Test
    @Config(qualifiers = "ru-w1440dp-h480dp-land-mdpi")
    fun wideWithLongSource() = checkRow(landscape = true, dark = true, longSource = true)

    @Test
    @Config(qualifiers = "ru-w320dp-h640dp-port-hdpi")
    fun compactWithoutSource() = checkRow(landscape = false, dark = false, noSource = true)

    @Test
    @Config(qualifiers = "ru-w1280dp-h360dp-land-mdpi")
    fun lowStrip() = checkRow(landscape = true, dark = true)

    private fun checkRow(landscape: Boolean, dark: Boolean, longSource: Boolean = false, noSource: Boolean = false) {
        val first = "MP3 · 192 КБИТ/С"
        val second = "FLAC · 1626 КБИТ/С · ИЗ КЭША"
        val quality = mutableStateOf<String?>(first)
        val track = mutableStateOf(TrackDetailsDto(id = JsonPrimitive("1"), title = "Линия света", durationMs = 180_000))
        val seed = if (longSource) track.value.copy(title = "Очень длинное название ".repeat(5).trim()) else null
        var clicks = 0
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme(darkTheme = dark) {
                CompositionLocalProvider(LocalStreamQuality provides quality.value, LocalCarClock provides { 1_792_567_800_000L }) {
                    CarScreen(
                        currentTrack = track.value, isPlaying = true, likedTrackIds = emptySet(),
                        onPlayPauseClick = {}, onNextClick = {}, onPrevClick = {}, onToggleLike = {},
                        onDislikeClick = {}, onPlayMyVibe = {}, onPlayFavorites = {}, onPlayRadio = {}, onExit = {},
                        isLandscape = landscape, layout = if (longSource) CarLayout.THREE else CarLayout.TWO,
                        source = if (noSource) PlaylistSource.SEARCH else PlaylistSource.VIBE,
                        trackWaveSeed = seed, onOpenSettings = {}, onVoiceSearch = {}, onQualityClick = { clicks++ }
                    )
                }
            }
        }
        fun advance(ms: Long) {
            compose.mainClock.advanceTimeBy(ms)
            shadowOf(Looper.getMainLooper()).idle()
            compose.waitForIdle()
        }
        // The three-column layout also lists the current title in the queue.
        fun bounds(text: String) = compose.onAllNodesWithText(text, useUnmergedTree = true)
            .fetchSemanticsNodes().maxBy { it.boundsInRoot.height }.boundsInRoot
        val source = if (seed != null) "ВОЛНА ПО ТРЕКУ «${seed.title!!.uppercase()}»" else "МОЯ ВОЛНА"
        advance(600)
        compose.onNodeWithText(first).assertIsDisplayed()
        val titleBounds = bounds("Линия света")
        val sourceBounds = if (noSource) null else bounds(source)
        fun checkPosition() {
            assertEquals("title", titleBounds, bounds("Линия света"))
            if (sourceBounds != null) assertEquals("source", sourceBounds, bounds(source))
        }
        compose.runOnIdle {
            track.value = track.value.copy(id = JsonPrimitive("2"))
            quality.value = null
        }
        advance(400)
        compose.onNodeWithText(first).assertDoesNotExist()
        checkPosition()
        compose.runOnIdle { quality.value = second }
        advance(48)
        checkPosition()
        advance(300)
        checkPosition()
        compose.onNodeWithText(second).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, clicks) }
        compose.runOnIdle { quality.value = null }
        advance(32)
        compose.runOnIdle { quality.value = first }
        advance(48)
        compose.onNodeWithText(second).assertDoesNotExist()
        checkPosition()
        advance(300)
        compose.onNodeWithText(first).assertIsDisplayed()
    }
}
