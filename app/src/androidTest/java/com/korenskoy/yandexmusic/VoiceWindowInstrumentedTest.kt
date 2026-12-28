package com.korenskoy.yandexmusic

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.korenskoy.yandexmusic.presentation.hifi.HiFiPalette
import com.korenskoy.yandexmusic.presentation.hifi.LocalHiFiPalette
import com.korenskoy.yandexmusic.presentation.voice.AppVoice
import com.korenskoy.yandexmusic.presentation.voice.Listening
import com.korenskoy.yandexmusic.presentation.voice.LocalAppVoice
import com.korenskoy.yandexmusic.presentation.voice.SensitiveAction
import com.korenskoy.yandexmusic.presentation.voice.VoiceCarOverlayEffect
import com.korenskoy.yandexmusic.presentation.voice.VoiceCommandWindow
import com.korenskoy.yandexmusic.presentation.voice.VoiceDestination
import com.korenskoy.yandexmusic.presentation.voice.VoiceFeature
import com.korenskoy.yandexmusic.presentation.voice.VoiceGrammar
import com.korenskoy.yandexmusic.presentation.voice.VoiceIntent
import com.korenskoy.yandexmusic.presentation.voice.VoiceLibraryEffect
import com.korenskoy.yandexmusic.presentation.voice.VoicePrompt
import com.korenskoy.yandexmusic.presentation.voice.VoiceRoute
import com.korenskoy.yandexmusic.presentation.voice.VoiceVisit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real Compose windows with deterministic speech hypotheses. No speech engine or RECORD_AUDIO permission required. */
@RunWith(AndroidJUnit4::class)
class VoiceWindowInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun partialConfirmationDoesNotSubmitAndCarOffersTheCurrentPanelAction() {
        val sent = mutableListOf<VoiceIntent>()
        compose.setContent {
            CompositionLocalProvider(LocalHiFiPalette provides HiFiPalette.Light) {
                VoiceCommandWindow(
                    Listening.Hearing("Подтверждаю очистку кэша"), null, car = true, bar = false,
                    onPhrase = { sent += VoiceGrammar.parse(it) }, onClose = { }
                )
            }
        }
        compose.onNodeWithText("Ещё команды").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
        compose.onNodeWithText("Покажи панель источников").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(VoiceIntent.Switch(VoiceFeature.BAR, true)), sent) }
    }

    @Test
    fun confirmationShowsConsequencesAndOffersCancellation() {
        val sent = mutableListOf<String>()
        val action = SensitiveAction.HISTORY
        compose.setContent {
            VoiceCommandWindow(
                Listening.Hearing(), VoicePrompt.confirmation(action), car = false, bar = true,
                onPhrase = { sent += it }, onClose = { }
            )
        }
        compose.onNodeWithText(action.effect, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(action.response).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Отмена").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("Отмена"), sent) }
    }

    @Test
    fun aClosedCarSearchCannotStartAnotherTurnAfterReopening() {
        val voice = AppVoice(VoiceRoute.RECOGNIZER)
        val visible = mutableStateOf(true)
        var microphone: (() -> Unit)? = null
        compose.setContent {
            if (visible.value) microphone = voice.search
        }
        val first = compose.runOnIdle { checkNotNull(microphone) }
        val old = compose.runOnIdle {
            first()
            val pending = checkNotNull(voice.request)
            assertTrue(pending.canListen)
            voice.request = null
            pending
        }
        compose.runOnIdle { visible.value = false }
        compose.waitForIdle()
        compose.runOnIdle { visible.value = true }
        compose.waitForIdle()
        compose.runOnIdle {
            assertFalse(old.canListen)
            assertNull(old.retry())
            first()
            assertNull("A closed search must not restart listening", voice.request)
            checkNotNull(microphone).invoke()
            val fresh = checkNotNull(voice.request)
            assertTrue(fresh.fromSearch)
            assertTrue(fresh.canListen)
        }
    }

    @Test
    fun aCarLibraryRequestIsDeliveredToEachLayerExactlyOnce() {
        val voice = AppVoice(VoiceRoute.RECOGNIZER)
        val libraryVisible = mutableStateOf(false)
        val sections = mutableListOf<String?>()
        var opens = 0
        compose.setContent {
            CompositionLocalProvider(LocalAppVoice provides voice) {
                VoiceCarOverlayEffect { _, library -> opens++; libraryVisible.value = library }
                if (libraryVisible.value) VoiceLibraryEffect { sections += it }
            }
        }
        compose.runOnIdle { voice.visit = VoiceVisit(VoiceDestination.BOOKS, car = true) }
        compose.waitForIdle()
        compose.runOnIdle { libraryVisible.value = false }
        compose.waitForIdle()
        compose.runOnIdle { libraryVisible.value = true }
        compose.waitForIdle()
        assertEquals(1, opens)
        assertEquals(listOf("BOOKS"), sections)
    }
}
