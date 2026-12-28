package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.korenskoy.yandexmusic.data.player.PlaybackJournal
import com.korenskoy.yandexmusic.data.player.PlaybackJournal.Event
import com.korenskoy.yandexmusic.data.player.PlaybackJournal.Kind
import com.korenskoy.yandexmusic.data.player.ProcessExits
import com.korenskoy.yandexmusic.data.player.Recovery
import com.korenskoy.yandexmusic.data.player.StopCause
import com.korenskoy.yandexmusic.presentation.main.components.PlaybackJournalDialog
import com.korenskoy.yandexmusic.presentation.main.components.lastInterruption
import com.korenskoy.yandexmusic.presentation.main.components.observedAt
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w400dp-h800dp-port-xhdpi")
class BackgroundJournal1178Test {
    @get:Rule val compose = createComposeRule()

    @Test
    fun manualPausesUpdatesAndRecoveredConnectionsAreNotUnexpectedStops() {
        val expected = listOf(
            Event(10, Kind.PAUSED, count = StopCause.USER_APP.ordinal),
            Event(11, Kind.PAUSED, count = StopCause.USER_DEVICE.ordinal),
            Event(12, Kind.PAUSED, count = StopCause.SLEEP_TIMER.ordinal),
            Event(13, Kind.KILLED, detail = ProcessExits.UPDATED),
            Event(14, Kind.KILLED, detail = ProcessExits.USER),
            Event(15, Kind.ERROR, count = Recovery.RESUME_FROM_COPY.ordinal)
        )
        assertNull(lastInterruption(PlaybackJournal.Snapshot(events = expected)))
        val exit = Event(100, Kind.KILLED, valueMs = 20, detail = ProcessExits.LOW_MEMORY)
        assertEquals(20L, exit.observedAt())
        val offline = Event(30, Kind.PAUSED, count = StopCause.OFFLINE.ordinal)
        assertEquals(offline, lastInterruption(PlaybackJournal.Snapshot(events = expected + offline + exit)))
    }

    @Test
    fun normalPowerPolicyIsShownWithoutWarningEvenWhenTheApplicationWasInterrupted() {
        show(restricted = false, snapshot = PlaybackJournal.Snapshot(events = listOf(
            Event(500, Kind.KILLED, valueMs = 100, detail = ProcessExits.UNKNOWN)
        )))
        compose.onNode(hasText("Обычная оптимизация") and hasAnyAncestor(hasTestTag("background_work"))).assertIsDisplayed()
        compose.onNodeWithText("ЕСТЬ ОГРАНИЧЕНИЕ").assertDoesNotExist()
        compose.onNodeWithText("Воспроизведение прервалось").assertIsDisplayed()
    }

    @Test
    fun confirmedRestrictionHasASettingsActionEvenBeforeTheFirstInterruption() {
        var requests = 0
        show(restricted = true, snapshot = PlaybackJournal.Snapshot()) { requests++ }
        compose.onNodeWithText("ЕСТЬ ОГРАНИЧЕНИЕ").assertIsDisplayed()
        compose.onNodeWithText("Без прерываний").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, requests) }
        compose.onNodeWithText("Открыть настройки Android").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, requests) }
    }

    private fun show(restricted: Boolean, snapshot: PlaybackJournal.Snapshot, onOpen: () -> Unit = {}) {
        compose.setContent {
            YandexMusicTheme(darkTheme = restricted) {
                PlaybackJournalDialog(
                    snapshot = snapshot, onShare = {}, onClear = {}, onDismiss = {},
                    backgroundRestricted = restricted, onAllowBackground = onOpen
                )
            }
        }
        compose.onNodeWithText("Работа в фоне").performScrollTo().performClick()
        compose.onNodeWithTag("background_work").assertIsDisplayed()
    }
}
