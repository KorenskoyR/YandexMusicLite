package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.dto.UserPlaylistDto
import com.korenskoy.yandexmusic.data.repository.UserPlaylistsRepository.ListStatus
import com.korenskoy.yandexmusic.presentation.car.CarPlaylistBrowser
import com.korenskoy.yandexmusic.presentation.car.CarScreen
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp-land-mdpi", application = Application::class)
class CarPlaylistBrowserTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun opensOwnAndSavedPlaylistsWithoutAnActiveTrack() {
        showCar()

        compose.onNodeWithContentDescription("Плейлисты").performClick()

        compose.onNodeWithText("Свой плейлист").assertIsDisplayed()
        compose.onNodeWithText("Сохранённый плейлист").assertIsDisplayed()
    }

    @Test
    fun selectingSavedPlaylistStartsItAndClosesTheDrawer() {
        val played = mutableListOf<UserPlaylistDto>()
        showCar { playlist ->
            played.add(playlist)
            null
        }
        compose.onNodeWithContentDescription("Плейлисты").performClick()

        compose.onNodeWithText("Сохранённый плейлист").performClick()

        compose.runOnIdle { assertEquals(listOf(saved), played) }
        compose.onNodeWithText("Плейлисты").assertDoesNotExist()
    }

    @Test
    fun failingToLoadTracksShowsTheirErrorInTheOpenDrawer() {
        showCar { R.string.playlist_load_failed }
        compose.onNodeWithContentDescription("Плейлисты").performClick()

        compose.onNodeWithText("Свой плейлист").performClick()

        compose.onNodeWithText("Не удалось загрузить плейлист").assertIsDisplayed()
    }

    @Test
    fun listLoadingDoesNotShowAnEmptyLibrary() {
        showCar(ownPlaylists = { emptyList() }, savedPlaylists = { emptyList() }, status = { ListStatus.LOADING })

        compose.onNodeWithContentDescription("Плейлисты").performClick()

        compose.onNodeWithText("Загружаем плейлисты").assertIsDisplayed()
        compose.onNodeWithText("Здесь появятся свои и сохранённые плейлисты").assertDoesNotExist()
    }

    @Test
    fun onlyAReadyEmptyListShowsTheEmptyLibrary() {
        showCar(ownPlaylists = { emptyList() }, savedPlaylists = { emptyList() })

        compose.onNodeWithContentDescription("Плейлисты").performClick()

        compose.onNodeWithText("Здесь появятся свои и сохранённые плейлисты").assertIsDisplayed()
        compose.onNodeWithText("Повторить").assertDoesNotExist()
    }

    @Test
    fun listFailureWithoutCacheOffersRetryInsteadOfShowingAnEmptyLibrary() {
        showCar(ownPlaylists = { emptyList() }, savedPlaylists = { emptyList() }, status = { ListStatus.FAILED })

        compose.onNodeWithContentDescription("Плейлисты").performClick()

        compose.onNodeWithText("Не удалось загрузить список плейлистов").assertIsDisplayed()
        compose.onNodeWithText("Повторить").assertIsDisplayed()
        compose.onNodeWithText("Здесь появятся свои и сохранённые плейлисты").assertDoesNotExist()
    }

    @Test
    fun retryRefreshesTheListInTheOpenPanel() {
        val status = mutableStateOf(ListStatus.FAILED)
        val retryCount = mutableStateOf(0)
        val playlists = mutableStateOf<List<UserPlaylistDto>>(emptyList())
        showCar(
            ownPlaylists = { playlists.value },
            savedPlaylists = { emptyList() },
            status = { status.value },
            onRetry = {
                retryCount.value++
                status.value = ListStatus.LOADING
            }
        )
        compose.onNodeWithContentDescription("Плейлисты").performClick()

        compose.onNodeWithText("Повторить").performClick()

        compose.runOnIdle { assertEquals(1, retryCount.value) }
        compose.onNodeWithText("Загружаем плейлисты").assertIsDisplayed()
        compose.runOnIdle {
            playlists.value = listOf(own)
            status.value = ListStatus.READY
        }
        compose.onNodeWithText("Свой плейлист").assertIsDisplayed()
        compose.onNodeWithText("Повторить").assertDoesNotExist()
    }

    @Test
    fun cachedPlaylistsRemainPlayableAfterAListRefreshFails() {
        val played = mutableListOf<UserPlaylistDto>()
        showCar(status = { ListStatus.FAILED }) { playlist ->
            played.add(playlist)
            null
        }
        compose.onNodeWithContentDescription("Плейлисты").performClick()

        compose.onNodeWithText("Повторить").assertIsDisplayed()
        compose.onNodeWithText("Свой плейлист").assertIsDisplayed()
        compose.onNodeWithText("Сохранённый плейлист").performClick()

        compose.runOnIdle { assertEquals(listOf(saved), played) }
    }

    private fun showCar(
        ownPlaylists: () -> List<UserPlaylistDto> = { listOf(own) },
        savedPlaylists: () -> List<UserPlaylistDto> = { listOf(saved) },
        status: () -> ListStatus = { ListStatus.READY },
        onRetry: () -> Unit = {},
        onPlay: suspend (UserPlaylistDto) -> Int? = { null }
    ) {
        compose.setContent {
            val browser = CarPlaylistBrowser(ownPlaylists(), savedPlaylists(), status(), onOpen = {}, onRetry = onRetry, onPlay = onPlay)
            YandexMusicTheme(darkTheme = true) {
                CarScreen(
                    currentTrack = null,
                    isPlaying = false,
                    likedTrackIds = emptySet(),
                    onPlayPauseClick = {},
                    onNextClick = {},
                    onPrevClick = {},
                    onToggleLike = {},
                    onDislikeClick = {},
                    onPlayMyVibe = {},
                    onPlayFavorites = {},
                    onPlayHits = {},
                    onPlayDownloaded = {},
                    onPlayRadio = {},
                    onExit = {},
                    isLandscape = true,
                    autoplayer = true,
                    playlistBrowser = browser
                )
            }
        }
    }

    private val own = UserPlaylistDto(kind = JsonPrimitive("3"), title = "Свой плейлист", trackCount = 8)
    private val saved = UserPlaylistDto(
        uid = JsonPrimitive("42"), kind = JsonPrimitive("3"), title = "Сохранённый плейлист", trackCount = 10
    )
}
