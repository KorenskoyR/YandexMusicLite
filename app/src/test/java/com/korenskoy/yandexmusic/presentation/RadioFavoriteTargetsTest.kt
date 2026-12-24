package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.performClick
import com.korenskoy.yandexmusic.domain.model.RadioCategory
import com.korenskoy.yandexmusic.domain.model.RadioStation
import com.korenskoy.yandexmusic.presentation.radio.RadioScreen
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w600dp-h1100dp-port-mdpi", application = Application::class)
class RadioFavoriteTargetsTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun heroAndListAnnounceTheNextActionAfterEitherHeartIsPressed() {
        val station = RadioStation("1", "Альфа", "100.1 FM", "", "", RadioCategory.POPULAR)
        val favorite = mutableStateOf(false)
        compose.setContent {
            YandexMusicTheme(darkTheme = false) {
                RadioScreen(
                    stations = listOf(station),
                    allStations = listOf(station),
                    selectedCategory = RadioCategory.POPULAR,
                    onCategorySelect = {},
                    currentStationId = station.id,
                    isPlaying = false,
                    favoriteStationIds = if (favorite.value) setOf(station.id) else emptySet(),
                    onStationClick = { error("Unexpected station start") },
                    onToggleFavorite = { favorite.value = !favorite.value },
                    onPlayPause = { error("Unexpected playback toggle") }
                )
            }
        }
        val add = compose.onAllNodesWithContentDescription("В избранное")
        val remove = compose.onAllNodesWithContentDescription("Убрать станцию из избранного")
        add.assertCountEquals(2)[0].performClick()
        add.assertCountEquals(0)
        remove.assertCountEquals(2)[1].performClick()
        remove.assertCountEquals(0)
        add.assertCountEquals(2)
    }
}
