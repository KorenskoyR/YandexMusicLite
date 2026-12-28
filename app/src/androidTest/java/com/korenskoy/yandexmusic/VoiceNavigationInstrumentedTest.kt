package com.korenskoy.yandexmusic

import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.presentation.catalog.CatalogViewModel
import com.korenskoy.yandexmusic.presentation.main.MainViewModel
import com.korenskoy.yandexmusic.presentation.main.PlaylistsViewModel
import com.korenskoy.yandexmusic.presentation.main.SearchViewModel
import com.korenskoy.yandexmusic.presentation.main.components.MainTab
import com.korenskoy.yandexmusic.presentation.main.components.SettingsActions
import com.korenskoy.yandexmusic.presentation.main.components.SettingsUiState
import com.korenskoy.yandexmusic.presentation.radio.RadioViewModel
import com.korenskoy.yandexmusic.presentation.voice.AppVoice
import com.korenskoy.yandexmusic.presentation.voice.VoiceDialogue
import com.korenskoy.yandexmusic.presentation.voice.VoiceEnvironment
import com.korenskoy.yandexmusic.presentation.voice.VoiceExecutor
import com.korenskoy.yandexmusic.presentation.voice.VoiceOverlays
import com.korenskoy.yandexmusic.presentation.voice.VoicePage
import com.korenskoy.yandexmusic.presentation.voice.VoiceRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Drive the production dispatcher with final transcripts, independent of the installed speech provider. */
@RunWith(AndroidJUnit4::class)
class VoiceNavigationInstrumentedTest {
    private fun withEnvironment(tab: MainTab = MainTab.HOME, test: suspend (VoiceEnvironment) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        TestAuthSeed.seedVerifiedPlusAccount(context)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var activity: MainActivity
                scenario.onActivity { activity = it }
                runBlocking(Dispatchers.Main) {
                    val models = ViewModelProvider(activity)
                    val vm = models[MainViewModel::class.java]
                    val env = VoiceEnvironment(
                        activity, vm, models[SearchViewModel::class.java], models[PlaylistsViewModel::class.java],
                        models[CatalogViewModel::class.java], models[RadioViewModel::class.java],
                        SettingsUiState(profileKey = vm.activeAccount.value?.uid.orEmpty()), SettingsActions(),
                        tab, MainTab.HOME, {}, {}, {}, {}, {}, 150,
                        AppVoice(VoiceRoute.RECOGNIZER), VoiceOverlays()
                    )
                    test(env)
                }
            }
        } finally {
            TestAuthSeed.clearAccounts(context)
        }
    }

    @Test
    fun openingInterfaceSettingsDoesNotAskForAnotherCommand() = withEnvironment { env ->
        val dialogue = VoiceDialogue(env.uid, continuous = true)
        val executor = VoiceExecutor({ env }) { error("Opening settings needs no clarification") }
        assertTrue(dialogue.accept(dialogue.listen(), env.uid))
        val intent = executor.parse("Открой настройки интерфейса")
        val result = executor.execute(intent)
        assertEquals(VoicePage.INTERFACE, env.overlays.page)
        assertFalse("The recognizer must not cover the page that just opened", dialogue.advance(result.finish))
        assertTrue(dialogue.closed)
    }

    @Test
    fun searchMicrophoneEndsAfterAnExplicitScreenChangeOrHelp() = withEnvironment(MainTab.SEARCH) { env ->
        for (phrase in listOf(
            "Открой настройки интерфейса", "Открой историю", "Открой радио", "Открой поиск",
            "Открой В авто", "Ещё команды", "Назад"
        )) {
            val executor = VoiceExecutor({ env }, fromSearch = true) { error("Unexpected clarification") }
            val result = executor.execute(executor.parse(phrase))
            assertTrue(phrase, result.finish)
            assertFalse(phrase, result.playbackChanged)
            assertFalse(phrase, VoiceDialogue(env.uid, continuous = true).advance(result.finish))
        }
    }

    @Test
    fun inPlaceSettingsAndReadoutsAllowTwoOptionalFollowUps() = withEnvironment { env ->
        val dialogue = VoiceDialogue(env.uid, continuous = true)
        val executor = VoiceExecutor({ env }) { error("Unexpected clarification") }
        val phrases = listOf("Кроссфейд пять секунд", "Какой сейчас кроссфейд", "Отключи кроссфейд")
        for ((index, phrase) in phrases.withIndex()) {
            assertTrue(dialogue.accept(dialogue.listen(), env.uid))
            val result = executor.execute(executor.parse(phrase))
            assertFalse(phrase, result.finish)
            assertEquals(phrase, index < 2, dialogue.advance(result.finish))
        }
        assertTrue(dialogue.closed)
        assertEquals(3, dialogue.completed)
    }
}
