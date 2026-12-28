package com.korenskoy.yandexmusic.presentation

import android.app.Application
import android.app.Dialog
import androidx.activity.ComponentDialog
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import com.korenskoy.yandexmusic.presentation.main.components.SettingsActions
import com.korenskoy.yandexmusic.presentation.main.components.SettingsPage
import com.korenskoy.yandexmusic.presentation.main.components.SettingsSheet
import com.korenskoy.yandexmusic.presentation.main.components.SettingsUiState
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** The interface behind the overlay must not be exposed for a frame when replacing its content. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SettingsDisplayTransitionTest {
    @get:Rule val compose = createComposeRule()

    @Test
    @Config(qualifiers = "w360dp-h800dp-port-mdpi")
    fun phoneKeepsOneVisibleWindowWhileOpeningScaleAndGoingBack() =
        verifyNavigation("Масштаб интерфейса", "ui_scale_window", dark = false)

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-night-xhdpi")
    fun wideScreenKeepsOneVisibleWindowWhileOpeningSafeZoneAndGoingBack() =
        verifyNavigation("Безопасная зона экрана", "safe_zone_window", dark = true)

    @Test
    @Config(qualifiers = "w360dp-h800dp-port-xhdpi")
    fun backDropsTheDraftBeforeReopeningAndTheShadeDismissesTheOverlayOnly() {
        var writes = 0
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                SettingsSheet(
                    state = SettingsUiState(),
                    actions = SettingsActions(onSafeInsetsChange = { _, _, _, _ -> writes++ }),
                    onDismiss = {}, initialPage = SettingsPage.SCALE_INSETS
                )
            }
        }
        compose.onNodeWithText("Безопасная зона экрана").performClick()
        compose.onNodeWithText("Вручную").performClick()
        compose.onNodeWithTag("zone_top_1").performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithTag("zone_top_-1").assertIsEnabled()
        pressBack()
        compose.onNodeWithTag("zone_top_1").assertDoesNotExist()
        compose.onNodeWithTag("safe_zone_window").assertIsDisplayed()
        pressBack()
        compose.onNodeWithTag("scale_insets_window").assertIsDisplayed()
        compose.onNodeWithText("Безопасная зона экрана").performClick()
        compose.onNodeWithText("Вручную").performClick()
        compose.onNodeWithTag("zone_top_-1").assertIsNotEnabled()
        val roots = compose.onAllNodes(isRoot())
        roots[roots.fetchSemanticsNodes().lastIndex].performTouchInput { click(Offset(4f, 4f)) }
        compose.onNodeWithTag("safe_zone_window").assertDoesNotExist()
        compose.onNodeWithTag("settings_window").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, writes) }
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-mdpi")
    fun remoteCanReturnToTheRowThatOpenedTheEditorAndCloseTheOverlay() {
        compose.setContent {
            YandexMusicTheme(darkTheme = false) {
                SettingsSheet(
                    state = SettingsUiState(), actions = SettingsActions(),
                    onDismiss = {}, initialPage = SettingsPage.SCALE_INSETS
                )
            }
        }
        val row = compose.onNodeWithText("Безопасная зона экрана")
        row.requestFocus().performKeyInput { pressKey(Key.DirectionCenter) }
        compose.onNodeWithTag("safe_zone_window").assertIsDisplayed()
        pressBack()
        row.assertIsFocused()
        compose.onNodeWithText("Масштаб интерфейса").performClick()
        compose.onNode(hasContentDescription("Закрыть") and hasAnyAncestor(hasTestTag("ui_scale_window"))).performClick()
        compose.onNodeWithTag("ui_scale_window").assertDoesNotExist()
        compose.onNodeWithTag("settings_window").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-port-mdpi")
    fun openingSafeZoneAgainDuringBackAnimationStartsFromSavedValues() {
        var writes = 0
        compose.setContent {
            YandexMusicTheme(darkTheme = false) {
                SettingsSheet(
                    state = SettingsUiState(),
                    actions = SettingsActions(onSafeInsetsChange = { _, _, _, _ -> writes++ }),
                    onDismiss = {}, initialPage = SettingsPage.SAFE_ZONE
                )
            }
        }
        compose.onNodeWithText("Li Auto").performClick()
        compose.mainClock.autoAdvance = false
        try {
            pressBack()
            compose.mainClock.advanceTimeBy(48L)
            compose.onNodeWithText("Безопасная зона экрана").performSemanticsAction(SemanticsActions.OnClick)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithTag("safe_zone_window").assertIsDisplayed()
        compose.onNodeWithText("Применить").performClick()
        compose.runOnIdle { assertEquals("Canceled Li Auto draft was saved", 0, writes) }
    }

    private fun pressBack() {
        compose.runOnIdle {
            val dialog = ShadowDialog.getLatestDialog() as ComponentDialog
            dialog.onBackPressedDispatcher.onBackPressed()
        }
        compose.waitForIdle()
    }

    private fun verifyNavigation(label: String, tag: String, dark: Boolean) {
        compose.setContent {
            YandexMusicTheme(darkTheme = dark) {
                SettingsSheet(
                    state = SettingsUiState(), actions = SettingsActions(),
                    onDismiss = {}, initialPage = SettingsPage.INTERFACE
                )
            }
        }
        compose.onNodeWithText("Масштаб и отступы").performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithTag("scale_insets_window").assertIsDisplayed()
        val overlay = compose.runOnIdle { requireNotNull(ShadowDialog.getLatestDialog()) }
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithText(label).performClick()
            checkFrames(overlay, tag)
            compose.runOnIdle { (overlay as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
            checkFrames(overlay, "scale_insets_window")
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithTag(tag).assertDoesNotExist()
    }

    private fun checkFrames(overlay: Dialog, destination: String) {
        val card = compose.onNode(
            hasTestTag("scale_insets_window") or hasTestTag("ui_scale_window") or hasTestTag("safe_zone_window")
        )
        val start = card.fetchSemanticsNode().boundsInRoot
        val heights = mutableListOf(start.height)
        repeat(18) { index ->
            compose.mainClock.advanceTimeByFrame()
            compose.runOnIdle {
                val frame = "$destination at frame $index"
                assertSame("Reopened the Android dialog for $frame", overlay, ShadowDialog.getLatestDialog())
                assertTrue("Dismissed the Android dialog for $frame", overlay.isShowing)
                assertTrue("Lost the window surface for $frame", overlay.window?.decorView?.isAttachedToWindow == true)
            }
            val bounds = card.fetchSemanticsNode().boundsInRoot
            assertEquals("Window width at frame $index", start.width, bounds.width, 1f)
            assertEquals("Window centre at frame $index", start.center.y, bounds.center.y, 1f)
            heights += bounds.height
        }
        assertTrue("Expected intermediate heights for $destination: $heights", heights.distinct().size > 2)
        val direction = if (heights.last() > heights.first()) 1 else -1
        assertTrue("Size changed direction for $destination: $heights", heights.zipWithNext().all { (a, b) ->
            (b - a) * direction >= -1f
        })
        compose.onNodeWithTag(destination).assertIsDisplayed()
    }
}
