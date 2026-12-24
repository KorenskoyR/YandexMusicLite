package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.account.PlusCheckOutcome
import com.korenskoy.yandexmusic.presentation.account.NoPlusScreen
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SubscriptionScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test
    @Config(qualifiers = "w360dp-h720dp-port-xhdpi")
    fun offlineVerificationDoesNotOfferPurchase() = checkScreen(offline = true, wide = false)

    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-night-xhdpi")
    fun offlineVerificationDoesNotShowPurchaseQrCode() = checkScreen(offline = true, wide = true)

    @Test
    @Config(qualifiers = "w360dp-h720dp-port-xhdpi")
    fun confirmedMissingSubscriptionStillOffersPurchase() = checkScreen(offline = false, wide = false)

    @Test
    @Config(qualifiers = "w1024dp-h600dp-land-mdpi")
    fun confirmedMissingSubscriptionStillShowsPurchaseQrCode() = checkScreen(offline = false, wide = true)

    private fun checkScreen(offline: Boolean, wide: Boolean) {
        val app = RuntimeEnvironment.getApplication()
        var retries = 0
        compose.setContent {
            YandexMusicTheme {
                NoPlusScreen(
                    account = "test",
                    checking = false,
                    onCheck = { retries++ },
                    onOtherAccount = {},
                    onSignOut = {},
                    offlineExpired = offline,
                    checkOutcome = if (offline) PlusCheckOutcome.NetworkOrServerError else PlusCheckOutcome.ConfirmedMissing
                )
            }
        }
        val title = if (offline) R.string.plus_offline_title else R.string.plus_title
        compose.onNodeWithText(app.getString(title)).assertExists()
        compose.onNodeWithText(app.getString(R.string.plus_check)).assertExists()
        val purchase = compose.onNodeWithText(app.getString(R.string.plus_buy))
        val qrCode = compose.onNodeWithContentDescription(app.getString(R.string.plus_qr_cd))
        if (offline || wide) purchase.assertDoesNotExist() else purchase.assertExists()
        if (offline || !wide) qrCode.assertDoesNotExist() else qrCode.assertExists()
        compose.runOnIdle { assertEquals("Rendering a failed check must not start another one", 0, retries) }
        compose.onNodeWithText(app.getString(R.string.plus_check)).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, retries) }
    }
}
