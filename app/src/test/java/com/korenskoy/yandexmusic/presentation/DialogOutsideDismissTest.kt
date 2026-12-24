package com.korenskoy.yandexmusic.presentation

import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.DeliveryLevel
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.data.updater.UpdateCheckResult
import com.korenskoy.yandexmusic.domain.model.RadioCategory
import com.korenskoy.yandexmusic.domain.model.RadioStation
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import com.korenskoy.yandexmusic.presentation.account.AccountManagementDialog
import com.korenskoy.yandexmusic.presentation.account.StartupAccountPickerDialog
import com.korenskoy.yandexmusic.presentation.car.CarRadio
import com.korenskoy.yandexmusic.presentation.car.CarScreen
import com.korenskoy.yandexmusic.presentation.car.LocalCarClock
import com.korenskoy.yandexmusic.presentation.hifi.ArtworkTint
import com.korenskoy.yandexmusic.presentation.hifi.HiFiAlertDialog
import com.korenskoy.yandexmusic.presentation.hifi.HiFiDialogAction
import com.korenskoy.yandexmusic.presentation.hifi.LocalArtworkTint
import com.korenskoy.yandexmusic.presentation.hifi.LocalLinkState
import com.korenskoy.yandexmusic.presentation.main.components.SettingsActions
import com.korenskoy.yandexmusic.presentation.main.components.SettingsSheet
import com.korenskoy.yandexmusic.presentation.main.components.SettingsUiState
import com.korenskoy.yandexmusic.presentation.main.components.WaveTuneSheet
import com.korenskoy.yandexmusic.presentation.player.ShareTrackDialog
import com.korenskoy.yandexmusic.presentation.update.UpdateDialog
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Verifies unified outside-tap dismissal across all dialogs, sheets, and CarScreen panels (#24).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class DialogOutsideDismissTest {

    @get:Rule
    val compose = createComposeRule()

    private fun advanceFrames() {
        repeat(15) {
            compose.mainClock.advanceTimeBy(80)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun tapOutsideLastRoot() {
        val roots = compose.onAllNodes(isRoot())
        val count = roots.fetchSemanticsNodes().size
        roots[count - 1].performTouchInput { click(Offset(4f, 4f)) }
        advanceFrames()
    }

    private val sampleTrack = TrackDetailsDto(
        id = JsonPrimitive("101"),
        title = "Тестовый трек",
        artists = listOf(ArtistDto(name = "Тестовый артист")),
        durationMs = 180_000L
    )

    private val sampleAccount = UserAccount(
        uid = "u42",
        login = "user42",
        displayName = "Пользователь 42",
        token = "tok",
        hasPlus = true,
        plusCheckedAt = 1_792_500_000_000L
    )

    @Test
    fun hiFiAlertDialogDismissesOutsideAndStaysOnInsideTap() {
        RuntimeEnvironment.setQualifiers("w1280dp-h720dp-land-mdpi")
        compose.mainClock.autoAdvance = false
        var dismissed = false
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                HiFiAlertDialog(
                    onDismissRequest = { dismissed = true },
                    title = "Заголовок теста",
                    confirm = { HiFiDialogAction("ОК", {}) },
                    content = { Text("Тело диалога") }
                )
            }
        }
        advanceFrames()
        compose.onNodeWithText("Заголовок теста").performTouchInput { click() }
        advanceFrames()
        assertFalse(dismissed)

        tapOutsideLastRoot()
        assertTrue(dismissed)
    }

    @Test
    fun updateDialogDismissesOutsideAndStaysOnInsideTap() {
        RuntimeEnvironment.setQualifiers("w1280dp-h720dp-land-mdpi")
        compose.mainClock.autoAdvance = false
        var dismissed = false
        val info = UpdateCheckResult.UpdateAvailable(
            versionName = "1.17.3",
            title = "v1.17.3",
            changelog = "Исправления",
            apkDownloadUrl = "https://example.com/app.apk",
            apkSizeBytes = 10_000_000L
        )
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                UpdateDialog(
                    updateInfo = info,
                    downloadProgress = -1f,
                    onStartDownload = {},
                    onInstall = {},
                    onDismiss = { dismissed = true }
                )
            }
        }
        advanceFrames()
        compose.onNodeWithText("v1.17.3").performTouchInput { click() }
        advanceFrames()
        assertFalse(dismissed)

        tapOutsideLastRoot()
        assertTrue(dismissed)
    }

    @Test
    fun shareTrackDialogDismissesOutsideAndStaysOnInsideTap() {
        RuntimeEnvironment.setQualifiers("w1280dp-h720dp-land-mdpi")
        compose.mainClock.autoAdvance = false
        var dismissed = false
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                ShareTrackDialog(track = sampleTrack, onDismiss = { dismissed = true })
            }
        }
        advanceFrames()
        compose.onNodeWithText("Тестовый трек").performTouchInput { click() }
        advanceFrames()
        assertFalse(dismissed)

        tapOutsideLastRoot()
        assertTrue(dismissed)
    }

    @Test
    fun accountManagementDialogDismissesOutsideAndStaysOnInsideTap() {
        RuntimeEnvironment.setQualifiers("w1280dp-h720dp-land-mdpi")
        compose.mainClock.autoAdvance = false
        var dismissed = false
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                AccountManagementDialog(
                    accounts = listOf(sampleAccount),
                    activeAccount = sampleAccount,
                    defaultAccountUid = sampleAccount.uid,
                    onSwitchAccount = {},
                    onSetDefaultAccount = {},
                    onAddNewAccount = {},
                    onRemoveAccount = {},
                    onLogoutCurrent = {},
                    onLogoutAll = {},
                    onDismiss = { dismissed = true }
                )
            }
        }
        advanceFrames()
        compose.onNodeWithText("Пользователь 42").performTouchInput { click() }
        advanceFrames()
        assertFalse(dismissed)

        tapOutsideLastRoot()
        assertTrue(dismissed)
    }

    @Test
    fun startupAccountPickerDismissesOutsideWithSelectedUid() {
        RuntimeEnvironment.setQualifiers("w1280dp-h720dp-land-mdpi")
        compose.mainClock.autoAdvance = false
        var selectedUid: String? = null
        var remembered: Boolean? = null
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                StartupAccountPickerDialog(
                    accounts = listOf(sampleAccount),
                    activeAccount = sampleAccount,
                    onSelectAccount = { uid, rem ->
                        selectedUid = uid
                        remembered = rem
                    },
                    onAddNewAccount = {}
                )
            }
        }
        advanceFrames()
        tapOutsideLastRoot()
        assertEquals("u42", selectedUid)
        assertEquals(false, remembered)
    }

    @Test
    fun waveTuneSheetDismissesOutside() {
        RuntimeEnvironment.setQualifiers("w1280dp-h720dp-land-mdpi")
        compose.mainClock.autoAdvance = false
        var waveDismissed = false
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                WaveTuneSheet(tuning = WaveTuning(), onChange = {}, onDismiss = { waveDismissed = true })
            }
        }
        advanceFrames()
        tapOutsideLastRoot()
        assertTrue(waveDismissed)
    }

    @Test
    fun settingsSheetDismissesOutside() {
        RuntimeEnvironment.setQualifiers("w1280dp-h720dp-land-mdpi")
        compose.mainClock.autoAdvance = false
        var settingsDismissed = false
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                SettingsSheet(state = SettingsUiState(), actions = SettingsActions(), onDismiss = { settingsDismissed = true })
            }
        }
        advanceFrames()
        tapOutsideLastRoot()
        assertTrue(settingsDismissed)
    }

    @Test
    fun carStationsPanelDismissesOnOutsideTap() {
        RuntimeEnvironment.setQualifiers("w1280dp-h720dp-land-mdpi")
        val radioTrack = TrackDetailsDto(id = JsonPrimitive("radio_frisky"), title = "Frisky Radio", isRadio = true)
        val radio = CarRadio(
            stations = listOf(RadioStation("frisky", "Frisky Radio", "", "https://stream.frisky.friskyradio.com/", "", RadioCategory.DANCE)),
            favourites = emptySet(),
            onAir = "frisky",
            onPlay = {},
            onToggleFavourite = {}
        )
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                CompositionLocalProvider(
                    LocalArtworkTint provides ArtworkTint(Color(0xFF3F6FC4), Color(0xFF1B2A6B)),
                    LocalCarClock provides { 1_792_567_800_000L },
                    LocalLinkState provides DeliveryLevel.GOOD
                ) {
                    Box(Modifier.fillMaxSize()) {
                        CarScreen(
                            currentTrack = radioTrack,
                            isPlaying = true,
                            likedTrackIds = emptySet(),
                            onPlayPauseClick = {},
                            onNextClick = {},
                            onPrevClick = {},
                            onToggleLike = {},
                            onDislikeClick = {},
                            onPlayMyVibe = {},
                            onPlayFavorites = {},
                            onPlayRadio = {},
                            onExit = {},
                            isLandscape = true,
                            source = PlaylistSource.RADIO,
                            initialStationsOpen = true,
                            radio = radio
                        )
                    }
                }
            }
        }
        advanceFrames()
        compose.onNodeWithText("Станции").assertIsDisplayed()
        compose.onNodeWithContentDescription("Закрыть").assertIsDisplayed()
        compose.onRoot().performTouchInput { click(Offset(width * 0.12f, height * 0.25f)) }
        advanceFrames()
        compose.onNodeWithContentDescription("Закрыть").assertDoesNotExist()
    }

    @Test
    fun carQueuePanelDismissesOnOutsideTap() {
        RuntimeEnvironment.setQualifiers("w1280dp-h720dp-land-mdpi")
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                CompositionLocalProvider(
                    LocalArtworkTint provides ArtworkTint(Color(0xFF3F6FC4), Color(0xFF1B2A6B)),
                    LocalCarClock provides { 1_792_567_800_000L },
                    LocalLinkState provides DeliveryLevel.GOOD
                ) {
                    Box(Modifier.fillMaxSize()) {
                        CarScreen(
                            currentTrack = sampleTrack,
                            isPlaying = true,
                            likedTrackIds = emptySet(),
                            onPlayPauseClick = {},
                            onNextClick = {},
                            onPrevClick = {},
                            onToggleLike = {},
                            onDislikeClick = {},
                            onPlayMyVibe = {},
                            onPlayFavorites = {},
                            onPlayRadio = {},
                            onExit = {},
                            isLandscape = true,
                            source = PlaylistSource.VIBE,
                            initialQueueOpen = true
                        )
                    }
                }
            }
        }
        advanceFrames()
        compose.onNodeWithText("Очередь").assertIsDisplayed()
        compose.onNodeWithContentDescription("Закрыть").assertIsDisplayed()
        compose.onRoot().performTouchInput { click(Offset(width * 0.12f, height * 0.25f)) }
        advanceFrames()
        compose.onNodeWithContentDescription("Закрыть").assertDoesNotExist()
    }
}
