package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.korenskoy.yandexmusic.presentation.hifi.remoteFocus
import com.korenskoy.yandexmusic.presentation.hifi.HiFiLinkBadge
import com.korenskoy.yandexmusic.presentation.hifi.LocalLinkState
import com.korenskoy.yandexmusic.data.player.DeliveryLevel
import com.korenskoy.yandexmusic.data.player.SoundQuality
import com.korenskoy.yandexmusic.presentation.main.components.*
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RemoteNavigationTest {
    @get:Rule val compose = createComposeRule()

    @Test
    @Config(qualifiers = "w360dp-h800dp-port-xhdpi")
    fun deliveryLevelKeepsBothCarSlotsStillAndWarnsOnlyWhenNeeded() {
        val state = mutableStateOf(DeliveryLevel.CHECKING)
        compose.setContent {
            YandexMusicTheme {
                CompositionLocalProvider(LocalLinkState provides state.value) {
                    androidx.compose.foundation.layout.Column {
                        HiFiLinkBadge(Modifier.testTag("wide"), persistent = true)
                        HiFiLinkBadge(Modifier.testTag("compact"), persistent = true, compact = true)
                        HiFiLinkBadge(Modifier.testTag("warning"))
                    }
                }
            }
        }
        val wide = compose.onNodeWithTag("wide").fetchSemanticsNode().boundsInRoot
        val compact = compose.onNodeWithTag("compact").fetchSemanticsNode().boundsInRoot
        val labels = listOf("Проверка связи", "Нет связи", "Слабая связь", "Средняя связь", "Хорошая связь", "Отличная связь")
        for ((index, level) in DeliveryLevel.entries.withIndex()) {
            compose.runOnIdle { state.value = level }
            compose.waitForIdle()
            val label = labels[index]
            assertEquals(index - 1, level.bars)
            if (level == DeliveryLevel.NONE || level == DeliveryLevel.WEAK) {
                compose.onNodeWithTag("warning").assertHasNoClickAction()
            }
            assertEquals(wide, compose.onNodeWithTag("wide").fetchSemanticsNode().boundsInRoot)
            assertEquals(compact, compose.onNodeWithTag("compact").fetchSemanticsNode().boundsInRoot)
            compose.onNodeWithContentDescription(label).assertIsDisplayed()
            compose.onAllNodesWithText(label).assertCountEquals(if (level == DeliveryLevel.NONE || level == DeliveryLevel.WEAK) 2 else 1)
        }
        compose.onNodeWithTag("warning").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-port-xhdpi")
    fun phoneRebalancesTabsAndRestoresCar() = verifyBar(false)

    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-night-xhdpi")
    fun tabletRebalancesDockAndAcceptsDpad() = verifyBar(true)

    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-night-xhdpi")
    fun settingsRemoteMovesFromMenuToOptionsAndCanToggleEconomy() {
        val selected = mutableStateOf(SoundQuality.AUTO)
        compose.setContent {
            YandexMusicTheme {
                SettingsSheet(
                    state = SettingsUiState(soundQuality = selected.value),
                    actions = SettingsActions(onSoundQualityChange = { selected.value = it }),
                    onDismiss = {},
                    initialPage = SettingsPage.PLAYBACK
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Воспроизведение").requestFocus().performKeyInput { pressKey(Key.DirectionRight) }
        compose.onNodeWithText("Настройка звука").assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        compose.waitForIdle()
        compose.onNodeWithText("Автоматическое").assertIsSelected().requestFocus().performKeyInput {
            repeat(3) { pressKey(Key.DirectionDown) }
            pressKey(Key.DirectionCenter)
        }
        compose.onNodeWithText("Экономичное").assertIsFocused().assertIsSelected()
        compose.runOnIdle { assertEquals(SoundQuality.ECONOMY, selected.value) }
        compose.onNodeWithText("Экономичное").performKeyInput { pressKey(Key.DirectionLeft) }
        compose.onNodeWithText("Воспроизведение").assertIsFocused()
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-port-xhdpi")
    fun phoneQualityAndCompatibilityAreIndependentAndBackShowsSelection() {
        val selected = mutableStateOf(SoundQuality.AUTO)
        val compatible = mutableStateOf(false)
        val noAac = mutableStateOf(false)
        compose.setContent {
            YandexMusicTheme(darkTheme = false) {
                SettingsSheet(
                    state = SettingsUiState(soundQuality = selected.value, compatibleSound = compatible.value, excludeAac = noAac.value),
                    actions = SettingsActions(
                        onSoundQualityChange = { selected.value = it },
                        onCompatibleSoundChange = { compatible.value = it },
                        onExcludeAacChange = { noAac.value = it }
                    ),
                    onDismiss = {},
                    initialPage = SettingsPage.PLAYBACK
                )
            }
        }
        compose.onNodeWithText("Яндекс Станция · Bluetooth").assertDoesNotExist()
        compose.onNodeWithText("Настройка звука").performClick()
        compose.waitForIdle()
        for (label in listOf("Автоматическое", "Превосходное", "Оптимальное", "Экономичное")) {
            compose.onNodeWithText(label).performScrollTo().performClick()
            compose.onNodeWithText("Не использовать FLAC").performScrollTo().performClick().assertIsOn()
            compose.onNodeWithText("Для каталога и новых загрузок — AAC, MP3.").assertExists()
            compose.onNodeWithText("Не использовать AAC").performScrollTo().assertIsOff().performClick().assertIsOn()
            compose.onNodeWithText("Для каталога и новых загрузок — MP3.").assertExists()
            compose.onNodeWithText(label).assertIsSelected()
            compose.onNodeWithText("Не использовать FLAC").performScrollTo().performClick().assertIsOff()
            compose.onNodeWithText("Для каталога и новых загрузок — FLAC, MP3.").assertExists()
            compose.onNodeWithText("Не использовать AAC").performScrollTo().assertIsOn().performClick().assertIsOff()
            compose.onNodeWithText("Для каталога и новых загрузок — FLAC, AAC, MP3.").assertExists()
            compose.onNodeWithText(label).assertIsSelected()
        }
        compose.onNodeWithContentDescription("Назад").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Настройка звука").assertIsDisplayed()
        compose.onNodeWithText("Экономичное").assertIsDisplayed()
    }

    @Test
    fun reserveShowsTheActualIndexInsteadOfAssumingOneFormat() {
        compose.setContent {
            YandexMusicTheme {
                androidx.compose.foundation.layout.Column {
                    RoadReserveRows(100, {}, 64L * 1024 * 1024, {}, 7)
                }
            }
        }
        compose.onNodeWithText("Занято 64 из 100 МБ · 7 записей").assertExists()
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-xhdpi")
    fun settingsInterfaceTogglesCarMode() {
        val settings = mutableStateOf(SettingsUiState())
        val tab = "Показывать вкладку «В авто»"
        compose.setContent {
            YandexMusicTheme(darkTheme = false) {
                SettingsSheet(
                    state = settings.value,
                    actions = SettingsActions(
                        onCarOnlyModeChange = { settings.value = settings.value.copy(carOnlyMode = it) },
                        onHideCarTabChange = { settings.value = settings.value.copy(hideCarTab = it) }
                    ),
                    onDismiss = {},
                    initialPage = SettingsPage.INTERFACE
                )
            }
        }
        compose.onNodeWithText("Интерфейс").requestFocus().performKeyInput { pressKey(Key.DirectionRight) }
        compose.onNodeWithText("Классический").assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
        compose.onNodeWithText(tab).assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        compose.runOnIdle { assertEquals(true, settings.value.hideCarTab) }
        compose.onNodeWithText(tab).performKeyInput { pressKey(Key.DirectionUp) }
        compose.onNodeWithText("Классический").assertIsFocused().performKeyInput { pressKey(Key.DirectionRight) }
        compose.onNode(hasText("В авто") and hasClickAction() and isFocused()).performKeyInput { pressKey(Key.DirectionCenter) }
        compose.onNodeWithText(tab).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(true, settings.value.carOnlyMode)
            assertEquals(true, settings.value.hideCarTab)
        }
    }

    private fun verifyBar(wide: Boolean) {
        val hide = mutableStateOf(false)
        var selected = MainTab.HOME
        compose.setContent {
            YandexMusicTheme(darkTheme = wide) {
                Box(Modifier.remoteFocus()) {
                    if (wide) FloatingGlassDock("home", { selected = it }, hideCarTab = hide.value) {}
                    else FloatingGlassBottomBar("home", { selected = it }, hideCarTab = hide.value)
                }
            }
        }
        fun tab(label: String) = compose.onNodeWithContentDescription(label)
        compose.waitForIdle()
        val before = tab("Волна").fetchSemanticsNode().boundsInRoot.width
        tab("В авто").assertExists()
        compose.runOnIdle { hide.value = true }
        compose.waitForIdle()
        tab("В авто").assertDoesNotExist()
        for (label in listOf("Волна", "Поиск", "Музыка", "Радио")) {
            assertEquals(before * 1.25f, tab(label).fetchSemanticsNode().boundsInRoot.width, 3f)
        }
        tab("Волна").requestFocus().performKeyInput { pressKey(Key.DirectionRight) }
        tab("Поиск").assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        compose.runOnIdle {
            assertEquals(MainTab.SEARCH, selected)
            hide.value = false
        }
        compose.waitForIdle()
        tab("В авто").assertExists()
        assertEquals(before, tab("Радио").fetchSemanticsNode().boundsInRoot.width, 3f)
    }
}
