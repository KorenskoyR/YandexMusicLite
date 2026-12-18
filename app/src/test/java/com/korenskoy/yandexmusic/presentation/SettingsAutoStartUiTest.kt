package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextLayoutResult
import com.korenskoy.yandexmusic.domain.model.AutoStartMode
import com.korenskoy.yandexmusic.presentation.main.components.SettingsActions
import com.korenskoy.yandexmusic.presentation.main.components.SettingsPage
import com.korenskoy.yandexmusic.presentation.main.components.SettingsSheet
import com.korenskoy.yandexmusic.presentation.main.components.SettingsUiState
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-port-xhdpi", application = Application::class)
class SettingsAutoStartUiTest {

    @get:Rule
    val compose = createComposeRule()

    private fun SemanticsNodeInteraction.assertNoTextOverflow(label: String) {
        val node = fetchSemanticsNode()
        val results = mutableListOf<TextLayoutResult>()
        val action = node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action
        if (action != null && action(results) && results.isNotEmpty()) {
            val layout = results.first()
            val detail = "size=${layout.size} lines=${layout.lineCount} " +
                "wOver=${layout.didOverflowWidth} hOver=${layout.didOverflowHeight} " +
                "mp=${layout.multiParagraph.width}x${layout.multiParagraph.height}"
            assertFalse("$label must not overflow vertically ($detail)", layout.didOverflowHeight)
            for (line in 0 until layout.lineCount) {
                assertFalse("$label must not ellipsize on line $line ($detail)", layout.isLineEllipsized(line))
                assertFalse(
                    "$label clipped horizontally on line $line: right=${layout.getLineRight(line)} ($detail)",
                    layout.getLineRight(line) > layout.size.width + 1f
                )
            }
        }
    }

    @Test
    fun modesHiddenWhenOffAndSelectableWhenEnabled() {
        val picked = mutableListOf<AutoStartMode>()
        compose.setContent {
            YandexMusicTheme {
                SettingsSheet(
                    state = SettingsUiState(autoStart = false, autoStartMode = AutoStartMode.OFF),
                    actions = SettingsActions(onAutoStartModeChange = { picked += it }),
                    onDismiss = {},
                    initialPage = SettingsPage.PLAYBACK
                )
            }
        }
        compose.onNodeWithText("Запуск с устройством").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Открывать экран").assertDoesNotExist()
        compose.onNodeWithText("В фоне без музыки").assertDoesNotExist()
        compose.onNodeWithText("В фоне с музыкой").assertDoesNotExist()
    }

    @Test
    fun allThreeModesAndNoteRenderWithoutOverflowAt360dp() {
        val picked = mutableListOf<AutoStartMode>()
        compose.setContent {
            YandexMusicTheme {
                SettingsSheet(
                    state = SettingsUiState(autoStart = true, autoStartMode = AutoStartMode.BACKGROUND_IDLE),
                    actions = SettingsActions(onAutoStartModeChange = { picked += it }),
                    onDismiss = {},
                    initialPage = SettingsPage.PLAYBACK
                )
            }
        }
        for (label in listOf("Открывать экран", "В фоне без музыки", "В фоне с музыкой")) {
            compose.onNodeWithText(label, useUnmergedTree = true).performScrollTo().assertIsDisplayed().assertNoTextOverflow(label)
        }
        compose.onNodeWithText("В фоне с музыкой").performScrollTo().performClick()
        assertEquals(listOf(AutoStartMode.BACKGROUND_PLAY), picked)
        compose.onNodeWithText("На Android 8+ для запуска после сна", substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w320dp-h568dp-port-hdpi")
    fun modesDoNotOverflowAt320dp() {
        compose.setContent {
            YandexMusicTheme {
                SettingsSheet(
                    state = SettingsUiState(autoStart = true, autoStartMode = AutoStartMode.FOREGROUND),
                    actions = SettingsActions(),
                    onDismiss = {},
                    initialPage = SettingsPage.PLAYBACK
                )
            }
        }
        for (label in listOf("Открывать экран", "В фоне без музыки", "В фоне с музыкой")) {
            compose.onNodeWithText(label, useUnmergedTree = true).performScrollTo().assertIsDisplayed().assertNoTextOverflow(label)
        }
    }

    @Test
    @Config(qualifiers = "w191dp-h360dp-port-xhdpi")
    fun modesDoNotOverflowAt191dp() {
        compose.setContent {
            YandexMusicTheme {
                SettingsSheet(
                    state = SettingsUiState(autoStart = true, autoStartMode = AutoStartMode.BACKGROUND_PLAY),
                    actions = SettingsActions(),
                    onDismiss = {},
                    initialPage = SettingsPage.PLAYBACK
                )
            }
        }
        for (label in listOf("Открывать экран", "В фоне без музыки", "В фоне с музыкой")) {
            compose.onNodeWithText(label, useUnmergedTree = true).performScrollTo().assertIsDisplayed().assertNoTextOverflow(label)
        }
    }
}
