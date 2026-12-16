package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.domain.model.CarSwipeAction
import com.korenskoy.yandexmusic.presentation.car.CarScreen
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp-land-mdpi", application = Application::class)
class CarSwipeTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun seekSwipeMovesBackWithoutSkippingTracks() {
        val commands = showCar(CarSwipeAction.SEEK)

        compose.onRoot().performTouchInput {
            swipe(Offset(width * 0.75f, height * 0.5f), Offset(width * 0.15f, height * 0.5f))
        }

        compose.runOnIdle { assertEquals(listOf("seek:0"), commands) }
    }

    @Test
    fun trackSwipeSkipsExactlyOnceWithoutSeeking() {
        val commands = showCar(CarSwipeAction.CHANGE_TRACK)

        compose.onRoot().performTouchInput {
            swipe(Offset(width * 0.75f, height * 0.5f), Offset(width * 0.15f, height * 0.5f))
        }

        compose.runOnIdle { assertEquals(listOf("next"), commands) }
    }

    @Test
    fun tappingTimelineSeeksEvenInTrackSwipeMode() {
        val commands = showCar(CarSwipeAction.CHANGE_TRACK)

        compose.onNodeWithContentDescription("Позиция в треке").performTouchInput { click(center) }

        compose.runOnIdle { assertEquals(listOf("seek:90000"), commands) }
    }

    @Test
    fun swipeWithQueueOpenDoesNotSeek() {
        val commands = showCar(CarSwipeAction.SEEK)
        compose.onNodeWithContentDescription("Очередь").performClick()
        compose.onNodeWithText("Следующий в очереди").assertIsDisplayed()

        compose.onRoot().performTouchInput {
            swipe(Offset(width * 0.75f, height * 0.5f), Offset(width * 0.15f, height * 0.5f))
        }

        compose.runOnIdle { assertEquals(emptyList<String>(), commands) }
    }

    private fun showCar(action: CarSwipeAction): List<String> {
        val commands = mutableListOf<String>()
        val track = TrackDetailsDto(id = JsonPrimitive("1"), title = "Текущий трек", durationMs = 180_000L)
        val next = TrackDetailsDto(id = JsonPrimitive("2"), title = "Следующий в очереди", durationMs = 180_000L)
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                CarScreen(
                    currentTrack = track,
                    isPlaying = false,
                    likedTrackIds = emptySet(),
                    onPlayPauseClick = {},
                    onNextClick = { commands.add("next") },
                    onPrevClick = { commands.add("previous") },
                    onToggleLike = {},
                    onDislikeClick = {},
                    onPlayMyVibe = {},
                    onPlayFavorites = {},
                    onPlayHits = {},
                    onPlayDownloaded = {},
                    onPlayRadio = {},
                    onExit = {},
                    isLandscape = true,
                    progress = { 20_000L },
                    durationMs = 180_000L,
                    onSeek = { commands.add("seek:$it") },
                    upcoming = listOf(next),
                    autoplayer = true,
                    swipeAction = action
                )
            }
        }
        return commands
    }
}
