package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.DeliveryLevel
import com.korenskoy.yandexmusic.data.player.DeliverySnapshot
import com.korenskoy.yandexmusic.data.player.DeliverySource
import com.korenskoy.yandexmusic.data.player.DeliveryTransport
import com.korenskoy.yandexmusic.data.player.SoundQuality
import com.korenskoy.yandexmusic.presentation.car.CarScreen
import com.korenskoy.yandexmusic.presentation.hifi.LocalLinkState
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import com.korenskoy.yandexmusic.utils.LocalStreamQuality
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CarDeliveryTest {
    @get:Rule val compose = createComposeRule()

    @Test
    @Config(qualifiers = "ru-w360dp-h800dp-port-xhdpi")
    fun portrait() = checkDelivery(landscape = false, dark = true)

    @Test
    @Config(qualifiers = "ru-w960dp-h480dp-land-hdpi")
    fun landscape() = checkDelivery(landscape = true, dark = false)

    @Test
    @Config(qualifiers = "ru-w1280dp-h360dp-land-mdpi")
    fun lowStrip() = checkDelivery(landscape = true, dark = true)

    private fun checkDelivery(landscape: Boolean, dark: Boolean) {
        var qualityClicks = 0
        var reads = 0
        val offline = DeliverySnapshot(
            DeliveryLevel.NONE, DeliveryTransport.NONE, null, SoundQuality.AUTO, "FLAC", DeliverySource.CACHE, 2
        )
        var snapshot = offline
        val title = "Связь и воспроизведение"
        val quality = "FLAC"
        compose.setContent {
            YandexMusicTheme(darkTheme = dark) {
                CompositionLocalProvider(LocalLinkState provides DeliveryLevel.NONE, LocalStreamQuality provides quality) {
                    CarScreen(
                        currentTrack = TrackDetailsDto(id = JsonPrimitive("1"), title = "Трек", durationMs = 180_000),
                        isPlaying = true, likedTrackIds = emptySet(), isLandscape = landscape,
                        onPlayPauseClick = {}, onNextClick = {}, onPrevClick = {}, onToggleLike = {},
                        onDislikeClick = {}, onPlayMyVibe = {}, onPlayFavorites = {}, onPlayRadio = {}, onExit = {},
                        onOpenSettings = {}, onVoiceSearch = {}, onQualityClick = { qualityClicks++ },
                        readDelivery = {
                            reads++
                            snapshot
                        }
                    )
                }
            }
        }
        val badge = compose.onNode(hasContentDescription("Нет связи") or hasText("Нет связи"))
        compose.runOnIdle { assertEquals(0, reads) }
        badge.assertIsDisplayed().assertHasClickAction().performClick()
        compose.onNodeWithText(title).assertIsDisplayed()
        compose.onNodeWithText("Нет подключения").assertExists()
        compose.onNodeWithText("Кэш").assertExists()
        compose.runOnIdle {
            assertEquals(0, qualityClicks)
            snapshot = offline.copy(level = DeliveryLevel.GOOD, transport = DeliveryTransport.WIFI)
        }
        compose.mainClock.advanceTimeBy(1_600)
        compose.onNodeWithText("Wi-Fi").assertExists()
        compose.onNodeWithText("Понятно").assertIsDisplayed().performClick()
        compose.onNodeWithText(title).assertDoesNotExist()
        val readsAtDismiss = compose.runOnIdle { reads }
        compose.mainClock.advanceTimeBy(1_600)
        compose.runOnIdle { assertEquals(readsAtDismiss, reads) }
        badge.performTouchInput { click() }
        compose.onNodeWithText(title).assertIsDisplayed()
        compose.onNodeWithText("Wi-Fi").assertExists()
        compose.onNodeWithText("Понятно").performClick()
        compose.onNodeWithText(quality).performClick()
        compose.runOnIdle { assertEquals(1, qualityClicks) }
    }
}
