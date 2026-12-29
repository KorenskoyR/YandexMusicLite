package com.korenskoy.yandexmusic

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.korenskoy.yandexmusic.data.player.DeliveryLevel
import com.korenskoy.yandexmusic.data.player.DeliverySnapshot
import com.korenskoy.yandexmusic.data.player.DeliverySource
import com.korenskoy.yandexmusic.data.player.DeliveryTransport
import com.korenskoy.yandexmusic.data.player.DeliveryWarning
import com.korenskoy.yandexmusic.data.player.SoundQuality
import com.korenskoy.yandexmusic.presentation.player.DeliveryDetailsDialog
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeliveryDetailsInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun cacheShowsAgeAndReasonThenLiveStreamReplacesBoth() {
        val cached = DeliverySnapshot(
            DeliveryLevel.WEAK, DeliveryTransport.WIFI, 99_900L, SoundQuality.AUTO, "FLAC · LOSSLESS",
            DeliverySource.CACHE, 1, 120_000L, DeliveryWarning.NETWORK_ERROR
        )
        var details by mutableStateOf(cached)
        var dark by mutableStateOf(true)
        compose.setContent {
            YandexMusicTheme(darkTheme = dark) { DeliveryDetailsDialog(readSnapshot = { details }, onDismiss = {}) }
        }
        fun node(text: String) = compose.onNodeWithText(text, useUnmergedTree = true)
        node("Последний замер").assertExists()
        node("99,9 Мбит/с · 2 мин назад").assertExists()
        node("Недавний сбой загрузки").assertExists()
        node("Скорость загрузки").assertDoesNotExist()
        compose.runOnIdle {
            dark = false
            details = cached.copy(level = DeliveryLevel.GOOD, source = DeliverySource.STREAM, speedAgeMs = 200, warning = null)
        }
        compose.mainClock.advanceTimeBy(1_600)
        node("Скорость загрузки").assertExists()
        node("99,9 Мбит/с").assertExists()
        node("Недавний сбой загрузки").assertDoesNotExist()
        node("Последний замер").assertDoesNotExist()
        compose.runOnIdle { details = cached.copy(speedKbps = null, speedAgeMs = null) }
        compose.mainClock.advanceTimeBy(1_600)
        node("99,9 Мбит/с").assertDoesNotExist()
        node(compose.activity.getString(R.string.delivery_no_measurement)).assertExists()
    }
}
