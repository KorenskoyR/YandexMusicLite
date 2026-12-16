package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.domain.model.RepeatMode
import com.korenskoy.yandexmusic.presentation.car.CarScreen
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp-land-mdpi", application = Application::class)
class CarPlaybackModeTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun waveButtonEnablesTrackRepeat() {
        showCar(PlaylistSource.VIBE)

        compose.onNodeWithContentDescription("Повтор трека").performClick()

        compose.onNodeWithContentDescription("Повтор трека")
            .assertIsSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Повтор включён"))
    }

    @Test
    fun choosingShuffleReplacesTrackRepeat() {
        showCar(PlaylistSource.LIBRARY, initialRepeat = RepeatMode.ONE)
        compose.onNodeWithContentDescription("Режим воспроизведения").performClick()

        compose.onNodeWithText("Перемешивание").performClick()

        assertPlaylistMode("Перемешивание")
    }

    @Test
    fun choosingInOrderTurnsOffShuffle() {
        showCar(PlaylistSource.LIBRARY, initiallyShuffled = true)
        compose.onNodeWithContentDescription("Режим воспроизведения").performClick()

        compose.onNodeWithText("По порядку").performClick()

        assertPlaylistMode("По порядку")
    }

    private fun assertPlaylistMode(label: String) {
        compose.onNodeWithContentDescription("Режим воспроизведения")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label))
    }

    private fun showCar(
        source: PlaylistSource,
        initialRepeat: RepeatMode = RepeatMode.OFF,
        initiallyShuffled: Boolean = false
    ) {
        val track = TrackDetailsDto(id = JsonPrimitive("1"), title = "Текущий трек", durationMs = 180_000L)
        compose.setContent {
            var repeat by remember { mutableStateOf(initialRepeat) }
            var shuffled by remember { mutableStateOf(initiallyShuffled) }
            YandexMusicTheme(darkTheme = true) {
                CarScreen(
                    currentTrack = track,
                    isPlaying = false,
                    likedTrackIds = emptySet(),
                    onPlayPauseClick = {},
                    onNextClick = {},
                    onPrevClick = {},
                    onToggleLike = {},
                    onDislikeClick = {},
                    onPlayMyVibe = {},
                    onPlayFavorites = {},
                    onPlayHits = {},
                    onPlayDownloaded = {},
                    onPlayRadio = {},
                    onExit = {},
                    isLandscape = true,
                    source = source,
                    autoplayer = true,
                    repeatMode = repeat,
                    onSetRepeatMode = { repeat = it },
                    shuffled = shuffled,
                    onToggleShuffle = { shuffled = !shuffled }
                )
            }
        }
    }
}
