package com.korenskoy.yandexmusic

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.lyrics.LyricsAnswer
import com.korenskoy.yandexmusic.presentation.hifi.LocalLyrics
import com.korenskoy.yandexmusic.presentation.hifi.LyricsUi
import com.korenskoy.yandexmusic.presentation.hifi.behindPlayer
import com.korenskoy.yandexmusic.presentation.hifi.remoteFocus
import com.korenskoy.yandexmusic.presentation.main.components.MiniPlayer
import com.korenskoy.yandexmusic.presentation.main.components.SettingsActions
import com.korenskoy.yandexmusic.presentation.main.components.SettingsSheet
import com.korenskoy.yandexmusic.presentation.main.components.SettingsUiState
import com.korenskoy.yandexmusic.presentation.player.FullScreenPlayer
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RemotePlayerInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun press(key: Int) {
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(key)
        compose.waitForIdle()
    }

    private fun assertInside(tag: String) {
        val layer = hasTestTag(tag)
        compose.onAllNodes(isFocused() and (layer or hasAnyAncestor(layer)), useUnmergedTree = true)
            .assertCountEquals(1)
    }

    private fun player() {
        val tracks = listOf("1", "2", "3").map { TrackDetailsDto(id = JsonPrimitive(it), title = "Трек $it", durationMs = 180000) }
        val words = LyricsUi(known = { LyricsAnswer.Text("Слова песни") }, hasOverride = { true })
        compose.setContent {
            YandexMusicTheme {
                CompositionLocalProvider(LocalLyrics provides words) {
                    Box(Modifier.fillMaxSize().remoteFocus()) {
                        Button(onClick = {}, modifier = Modifier.align(Alignment.BottomEnd)) { Text("В авто") }
                        Box(Modifier.testTag("player")) {
                            FullScreenPlayer(
                                track = tracks.first(), isPlaying = false, isLiked = false, progress = { 0L }, queue = tracks,
                                onPlayPauseClick = {}, onToggleLike = {}, onNextClick = {}, onPrevClick = {},
                                onSeekTo = {}, onTrackSelect = {}, onRemoveFromQueue = {},
                                onCollapse = {}, onCloseAndClear = {}, onDislikeClick = {}
                            )
                        }
                    }
                }
            }
        }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
    }

    @Test
    fun arrowsAndTabStayInsideExpandedPlayer() {
        player()
        compose.onNodeWithContentDescription("Свернуть плеер").requestFocus()
        val arrows = listOf(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT)
        for (key in arrows + List(20) { KeyEvent.KEYCODE_TAB }) {
            press(key)
            assertInside("player")
        }
    }

    @Test
    fun queueAndLyricsReturnFocusToTheirOpener() {
        player()
        compose.onNodeWithContentDescription("Очередь").requestFocus()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertInside("queue_window")
        repeat(10) {
            press(KeyEvent.KEYCODE_TAB)
            assertInside("queue_window")
        }
        Espresso.pressBack()
        compose.onNodeWithContentDescription("Очередь").assertIsFocused()
        compose.onNodeWithContentDescription("Текст песни").requestFocus()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("Слова песни").assertIsDisplayed()
        repeat(3) {
            press(KeyEvent.KEYCODE_TAB)
            compose.onNodeWithText("Слова песни").assertIsFocused()
        }
        Espresso.pressBack()
        compose.onNodeWithContentDescription("Текст песни").assertIsFocused()
    }

    @Test
    fun collapsingReturnsToTheMiniPlayerAfterItsExitAnimation() {
        val expanded = mutableStateOf(false)
        val track = TrackDetailsDto(id = JsonPrimitive("1"), title = "Радио", isRadio = true)
        compose.setContent {
            YandexMusicTheme {
                Box(Modifier.fillMaxSize().remoteFocus()) {
                    Box(Modifier.fillMaxSize().behindPlayer(expanded.value)) {
                        Button(onClick = {}) { Text("В авто") }
                        AnimatedVisibility(visible = !expanded.value, modifier = Modifier.align(Alignment.BottomCenter)) {
                            MiniPlayer(
                                track = track, isPlaying = false, progress = { 0L }, onPlayPauseClick = {},
                                onNextClick = {}, onClick = { expanded.value = true }, onDismiss = {},
                                modifier = Modifier.testTag("mini")
                            )
                        }
                    }
                    AnimatedVisibility(visible = expanded.value) {
                        FullScreenPlayer(
                            track = track, isPlaying = false, isLiked = false, progress = { 0L }, queue = listOf(track),
                            onPlayPauseClick = {}, onToggleLike = {}, onNextClick = {}, onPrevClick = {},
                            onSeekTo = {}, onTrackSelect = {}, onRemoveFromQueue = {},
                            onCollapse = { expanded.value = false }, onCloseAndClear = {}, onDislikeClick = {},
                            expanded = expanded.value
                        )
                    }
                }
            }
        }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithTag("mini").requestFocus()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithContentDescription("Свернуть плеер").assertIsFocused()
        compose.onNodeWithText("В авто").assertDoesNotExist()
        Espresso.pressBack()
        compose.onNodeWithTag("mini").assertIsFocused()
    }

    @Test
    fun settingsKeepFocusInTheirWindowAndReturnItOnBack() {
        val open = mutableStateOf(false)
        compose.setContent {
            YandexMusicTheme {
                Button(onClick = { open.value = true }) { Text("Открыть настройки") }
                if (open.value) SettingsSheet(SettingsUiState(), SettingsActions(), onDismiss = { open.value = false })
            }
        }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Открыть настройки").requestFocus()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        repeat(10) {
            press(KeyEvent.KEYCODE_TAB)
            assertInside("settings_window")
        }
        Espresso.pressBack()
        compose.onNodeWithText("Открыть настройки").assertIsFocused()
    }
}
