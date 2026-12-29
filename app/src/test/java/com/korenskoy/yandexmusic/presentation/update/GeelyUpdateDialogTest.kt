package com.korenskoy.yandexmusic.presentation.update

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.korenskoy.yandexmusic.data.updater.InstallState
import com.korenskoy.yandexmusic.data.updater.UpdateCheckResult
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A first update on a head unit can be stuck before or after a request to confirm. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class GeelyUpdateDialogTest {
    @get:Rule val compose = createComposeRule()

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-night-mdpi")
    fun aStalledFirstSessionOffersTheCheckedApkBeforeTheTimeout() = waiting(InstallState.Started, dark = true)

    @Test
    @Config(qualifiers = "w360dp-h800dp-port-xhdpi")
    fun aConfirmationThatClosedWithoutAResultAlsoOffersTheFile() = waiting(InstallState.Confirming, dark = false)

    @Test
    @Config(qualifiers = "w640dp-h360dp-land-mdpi")
    fun aDownloadedFileAloneIsNotVerifiedAndPendingActionsAreDisabled() {
        val checked = mutableStateOf(false)
        val allowed = mutableStateOf(true)
        val mismatch = mutableStateOf(false)
        val pending = mutableStateOf(false)
        compose.setContent {
            YandexMusicTheme(darkTheme = false) {
                UpdateDialog(
                    updateInfo = UpdateCheckResult.UpdateAvailable("1.17.8", "Yandex Music Lite", "", "", 0L),
                    downloadProgress = 2f,
                    onStartDownload = {}, onInstall = {}, onDismiss = {},
                    hasInstallPermission = allowed.value,
                    isSignatureMismatch = mismatch.value,
                    checked = checked.value, manualPending = pending.value,
                    installState = InstallState.Started
                )
            }
        }
        val open = compose.onNodeWithText("Открыть APK")
        open.assertDoesNotExist()
        compose.runOnIdle {
            checked.value = true
            allowed.value = false
        }
        open.assertDoesNotExist()
        compose.runOnIdle {
            allowed.value = true
            mismatch.value = true
        }
        open.assertDoesNotExist()
        compose.runOnIdle {
            mismatch.value = false
            pending.value = true
        }
        open.assertIsDisplayed().assertIsNotEnabled()
        compose.runOnIdle { pending.value = false }
        open.assertIsEnabled()
    }

    private fun waiting(state: InstallState, dark: Boolean) {
        var opens = 0
        var installs = 0
        var dismissed = 0
        compose.setContent {
            YandexMusicTheme(darkTheme = dark) {
                UpdateDialog(
                    updateInfo = UpdateCheckResult.UpdateAvailable(
                        "1.17.8", "Yandex Music Lite", "Фикс багов", "https://github.com/x.apk", 8_000_000L
                    ),
                    downloadProgress = 2f,
                    hasInstallPermission = true,
                    onStartDownload = { error("No second download") },
                    onInstall = { installs++ },
                    onDismiss = { dismissed++ },
                    installState = state,
                    checked = true,
                    onOpenApk = { opens++ }
                )
            }
        }
        compose.onNodeWithText("Открыть APK").assertIsDisplayed().assertIsEnabled().performClick()
        compose.onNodeWithText("Ожидание установщика Android").assertIsDisplayed()
        compose.onNodeWithText("Файл загружен и проверен.").assertIsDisplayed()
        compose.onNodeWithText("Позже").performClick()
        compose.runOnIdle {
            assertEquals(1, opens)
            assertEquals(0, installs)
            assertEquals(1, dismissed)
        }
    }
}
