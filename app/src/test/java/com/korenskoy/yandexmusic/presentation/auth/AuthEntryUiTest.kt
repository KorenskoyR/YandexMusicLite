package com.korenskoy.yandexmusic.presentation.auth

import android.app.Application
import android.webkit.WebView
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.viewinterop.AndroidView
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AuthEntryUiTest {
    @Test
    @Config(qualifiers = "w320dp-h360dp-port-xhdpi")
    fun blockedPageOffersCodeAndBackOnly() {
        var code = 0
        compose.setContent {
            YandexMusicTheme(darkTheme = true) { WebSignInWarning(null, { code++ }, {}) }
        }
        compose.onNodeWithText("Открыть всё равно").assertDoesNotExist()
        compose.onNodeWithText("Назад").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Войти по коду").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, code) }
    }

    @get:Rule val compose = createComposeRule()

    @Test
    fun removingTheComposePageDestroysOneDetachedView() {
        val visible = mutableStateOf(true)
        val destroyed = mutableListOf<Boolean>()
        compose.setContent {
            if (visible.value) {
                AndroidView(
                    factory = { context ->
                        object : WebView(context) {
                            override fun destroy() {
                                destroyed.add(parent == null && !isAttachedToWindow)
                                super.destroy()
                            }
                        }
                    },
                    onRelease = { releasePage(it, rendererGone = false) }
                )
            }
        }
        compose.runOnIdle { visible.value = false }
        compose.runOnIdle { assertEquals(listOf(true), destroyed) }
    }

    @Test
    @Config(qualifiers = "w320dp-h360dp-port-xhdpi")
    fun warningKeepsManualEntryAvailableWhenCodesAreMissing() {
        var page = 0
        var back = 0
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                WebSignInWarning({ page++ }, null, { back++ })
            }
        }
        compose.onNodeWithText("Назад").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, back); assertEquals(0, page) }
        compose.onNodeWithText("Открыть всё равно").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, page) }
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-mdpi")
    fun warningPrefersCodeWithoutOpeningChromium() {
        var code = 0
        compose.setContent {
            YandexMusicTheme(darkTheme = false) {
                WebSignInWarning({ error("page") }, { code++ }, { error("back") })
            }
        }
        compose.onNodeWithText("Открыть всё равно").assertIsDisplayed()
        compose.onNodeWithText("Войти по коду").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, code) }
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-mdpi")
    fun phoneChoiceDoesNotOpenThePage() {
        var opens = 0
        val entry = AuthEntry()
        compose.setContent {
            YandexMusicTheme(darkTheme = false) {
                SignInChoice({ opens++ }, entry::phone, pageFailed = false, codeMisconfigured = false)
            }
        }
        compose.onNodeWithText("Открыть страницу Яндекса").assertIsDisplayed()
        compose.onNodeWithText("Войти по коду").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(0, opens)
            assertEquals(AuthEntry.Step.Phone, entry.step)
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h360dp-port-xhdpi")
    fun withoutCodeSignInTheOnlyPageActionIsStillExplicit() {
        var opens = 0
        compose.setContent {
            YandexMusicTheme {
                SignInChoice({ opens++ }, null, pageFailed = false, codeMisconfigured = true)
            }
        }
        compose.onNodeWithText("Войти по коду").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, opens) }
        compose.onNodeWithText("Открыть страницу Яндекса").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, opens) }
    }

    @Test
    @Config(qualifiers = "w760dp-h320dp-land-hdpi")
    fun unavailableProviderAllowsPhoneOrManualRetry() {
        var checks = 0
        var codes = 0
        compose.setContent {
            YandexMusicTheme {
                NoWebViewScreen(note = null, onRetry = { checks++ }, onCode = { codes++ })
            }
        }
        compose.onNodeWithText("Войти по коду").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(1, codes)
            assertEquals(0, checks)
        }
        compose.onNodeWithText("Проверить снова").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, checks) }
    }
}
