package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.korenskoy.yandexmusic.domain.repository.SafeInsets
import com.korenskoy.yandexmusic.presentation.car.carWidePossible
import com.korenskoy.yandexmusic.presentation.main.components.DisplayOptionsWindow
import com.korenskoy.yandexmusic.presentation.main.components.SettingsActions
import com.korenskoy.yandexmusic.presentation.main.components.SettingsPage
import com.korenskoy.yandexmusic.presentation.main.components.SettingsSheet
import com.korenskoy.yandexmusic.presentation.main.components.SettingsUiState
import com.korenskoy.yandexmusic.presentation.main.components.withSystem
import com.korenskoy.yandexmusic.presentation.voice.LocalVoiceOverlays
import com.korenskoy.yandexmusic.presentation.voice.VoiceOverlays
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import com.korenskoy.yandexmusic.utils.ExtraSafeInsetsPx
import com.korenskoy.yandexmusic.utils.LocalAppWindowSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-port-mdpi", application = Application::class)
class Interface1178Test {
    @get:Rule val compose = createComposeRule()

    private val carTabTitle = "Показывать вкладку «В авто»"

    @Test
    fun carTabVisibilityBelongsToOneClassicProfileOnly() {
        val ui = mutableStateOf(SettingsUiState(profileKey = "a"))
        val writes = mutableListOf<Boolean>()
        compose.setContent {
            YandexMusicTheme(darkTheme = false) {
                SettingsSheet(
                    state = ui.value,
                    actions = SettingsActions(
                        onHideCarTabChange = {
                            writes += it
                            ui.value = ui.value.copy(hideCarTab = it)
                        },
                        onCarSourceBarChange = { ui.value = ui.value.copy(carSourceBar = it) }
                    ),
                    onDismiss = {}, initialPage = SettingsPage.INTERFACE
                )
            }
        }
        val switch = compose.onNode(isToggleable() and hasAnyAncestor(hasText(carTabTitle)))
        compose.onNodeWithText(carTabTitle).assertIsDisplayed()
        switch.assertIsOn().performTouchInput { click() }
        compose.runOnIdle { assertTrue(ui.value.hideCarTab) }
        switch.assertIsOff()
        compose.onNodeWithText(carTabTitle).performClick()
        switch.assertIsOn()
        compose.onNodeWithText("В режиме «В авто» показывает кнопки «Моя волна», «Поиск», «Музыка» и «Радио».")
            .performScrollTo().assertExists()
        compose.onNodeWithText("Нижняя панель источников").performScrollTo().performClick()
        compose.runOnIdle {
            assertFalse(ui.value.hideCarTab)
            assertFalse(ui.value.carSourceBar)
            assertFalse(ui.value.carOnlyMode)
            ui.value = SettingsUiState(profileKey = "b", hideCarTab = true)
        }
        switch.assertIsOff()
        compose.onNodeWithText("Показать вкладку").assertDoesNotExist()
        compose.onNodeWithText("Отменить").assertDoesNotExist()
        compose.runOnIdle { ui.value = ui.value.copy(carOnlyMode = true) }
        compose.onNodeWithText(carTabTitle).assertDoesNotExist()
        compose.onNodeWithText("Нижняя панель источников").assertIsDisplayed()
        compose.runOnIdle { ui.value = ui.value.copy(carOnlyMode = false) }
        switch.assertIsOff()
        compose.runOnIdle {
            assertEquals(listOf(true, false), writes)
            ui.value = ui.value.copy(carOnlyMode = true)
        }
        compose.onNodeWithText("Разворачивать плеер").assertHasNoClickAction()
        compose.onNodeWithText("Закрывать смахиванием").assertHasNoClickAction()
        compose.onNodeWithText("Масштаб и отступы").performScrollTo().performClick()
        compose.onNodeWithTag("scale_insets_window").assertIsDisplayed()
        compose.onNodeWithText("Безопасная зона экрана").performClick()
        compose.onNodeWithTag("safe_zone_window").assertIsDisplayed()
    }

    @Test
    fun aPreviousVoiceRestoreCannotUndoAManualSwitchOrAnotherProfilesChoice() {
        val overlays = VoiceOverlays()
        val ui = mutableStateOf(SettingsUiState(profileKey = "a"))
        compose.setContent {
            CompositionLocalProvider(LocalVoiceOverlays provides overlays) {
                YandexMusicTheme(darkTheme = true) {
                    SettingsSheet(
                        state = ui.value,
                        actions = SettingsActions(onHideCarTabChange = { ui.value = ui.value.copy(hideCarTab = it) }),
                        onDismiss = {}, initialPage = SettingsPage.INTERFACE
                    )
                }
            }
        }
        compose.runOnIdle { overlays.undoTab = true }
        compose.onNodeWithText(carTabTitle).performClick()
        compose.runOnIdle {
            assertTrue(ui.value.hideCarTab)
            assertFalse(overlays.undoTab)
            overlays.undoTab = true
            ui.value = SettingsUiState(profileKey = "b")
        }
        compose.runOnIdle {
            assertFalse(overlays.undoTab)
            overlays.undoTab = true
            ui.value = ui.value.copy(carOnlyMode = true)
        }
        compose.onNodeWithText(carTabTitle).assertDoesNotExist()
        compose.runOnIdle { assertFalse(overlays.undoTab) }
    }

    @Test
    fun previewRespectsExactLegacyInsetsAndOnlyApplyWrites() {
        val stored = SettingsUiState(profileKey = "a", safeInsetLeftDp = 974, safeInsetRightDp = 13)
        val ui = mutableStateOf(stored)
        val saved = mutableListOf<SafeInsets>()
        val visible = mutableStateOf(true)
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                CompositionLocalProvider(LocalAppWindowSize provides IntSize(2880, 1620)) {
                    if (visible.value) DisplayOptionsWindow(
                        SettingsPage.SAFE_ZONE, ui.value,
                        SettingsActions(onSafeInsetsChange = { l, r, t, b -> saved += SafeInsets(l, r, t, b) }),
                        onOpen = {}, onBack = {}, onClose = { visible.value = false }
                    )
                }
            }
        }
        val panel = compose.onNodeWithTag("safe_zone_window")
        val initial = panel.getUnclippedBoundsInRoot()
        compose.onNodeWithText("Li Auto").performClick()
        compose.onNodeWithTag("safe_zone_preview").assertIsDisplayed()
        compose.onNodeWithText("Доступно 1906 × ", substring = true).assertExists()
        assertEquals(initial, panel.getUnclippedBoundsInRoot())
        compose.onNodeWithText("Вручную").performClick()
        compose.onNodeWithTag("zone_right_-1").assertIsNotEnabled()
        compose.onNodeWithTag("zone_right_16").performScrollTo().performClick()
        compose.onNodeWithTag("zone_top_1").performScrollTo().performClick()
        compose.onNodeWithText("Сбросить").performClick()
        compose.runOnIdle {
            assertTrue(saved.isEmpty())
            ui.value = stored.copy(profileKey = "b")
        }
        compose.onNodeWithText("Вручную").performScrollTo().performClick()
        compose.onNodeWithTag("zone_right_1").performScrollTo().performClick()
        compose.onNodeWithTag("zone_bottom_16").performScrollTo().performClick()
        compose.onNodeWithText("Применить").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(SafeInsets(974, 14, 0, 16)), saved) }
        panel.assertDoesNotExist()
    }

    @Test
    fun layoutPickerMatchesUsableWidthAndExcludesTheSingleStrip() {
        val system = ExtraSafeInsetsPx(left = 60, top = 20, right = 0, bottom = 40)
        val extra = ExtraSafeInsetsPx(left = 974, top = 10, right = 35, bottom = 55)
        assertEquals(ExtraSafeInsetsPx(974, 20, 35, 55), extra.withSystem(system))
        assertTrue(carWidePossible(1920.dp, 720.dp))
        assertTrue(carWidePossible(1280.dp, 480.dp, 1.5f))
        assertFalse(carWidePossible(1280.dp, 720.dp))
        assertFalse(carWidePossible(1600.dp, 420.dp))
        assertFalse(carWidePossible(720.dp, 1920.dp))
    }
}
