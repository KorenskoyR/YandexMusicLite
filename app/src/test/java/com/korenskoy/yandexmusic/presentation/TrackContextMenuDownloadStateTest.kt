package com.korenskoy.yandexmusic.presentation

import android.app.Application
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.download.TrackOfflineState
import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.presentation.main.components.TrackContextMenu
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class TrackContextMenuDownloadStateTest {

    @get:Rule
    val compose = createComposeRule()

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val sampleTrack = TrackDetailsDto(
        id = JsonPrimitive("100500"),
        title = "What's Left of Me",
        artists = listOf(ArtistDto(name = "Nick Lachey"))
    )

    private fun advanceFrames() {
        repeat(16) {
            compose.mainClock.advanceTimeBy(60)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun noneStateShowsDownloadLabelAndInvokesOnDownload() {
        var downloadClicks = 0
        var removeClicks = 0
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                TrackContextMenu(
                    track = sampleTrack,
                    inPlaylist = null,
                    playlists = emptyList(),
                    isLiked = false,
                    startWithPlaylists = false,
                    onDismiss = {},
                    onPlayNext = {},
                    onToggleLike = {},
                    onAddTo = {},
                    onCreatePlaylist = {},
                    onRemoveFromPlaylist = {},
                    offline = TrackOfflineState.NONE,
                    onDownload = { downloadClicks++ },
                    onRemoveDownload = { removeClicks++ }
                )
            }
        }
        advanceFrames()

        val downloadText = context.getString(R.string.track_download)
        compose.onNodeWithText(downloadText).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.track_download_stop)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.track_remove_from_device)).assertDoesNotExist()

        compose.onNodeWithText(downloadText).performClick()
        advanceFrames()
        assertEquals(1, downloadClicks)
        assertEquals(0, removeClicks)
    }

    @Test
    fun downloadingStateShowsStopLabelNotRemoveFromDevice() {
        var downloadClicks = 0
        var removeClicks = 0
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                TrackContextMenu(
                    track = sampleTrack,
                    inPlaylist = null,
                    playlists = emptyList(),
                    isLiked = false,
                    startWithPlaylists = false,
                    onDismiss = {},
                    onPlayNext = {},
                    onToggleLike = {},
                    onAddTo = {},
                    onCreatePlaylist = {},
                    onRemoveFromPlaylist = {},
                    offline = TrackOfflineState.DOWNLOADING,
                    onDownload = { downloadClicks++ },
                    onRemoveDownload = { removeClicks++ }
                )
            }
        }
        advanceFrames()

        val stopText = context.getString(R.string.track_download_stop)
        compose.onNodeWithText(stopText).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.track_remove_from_device)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.track_download)).assertDoesNotExist()

        compose.onNodeWithText(stopText).performClick()
        advanceFrames()
        assertEquals(0, downloadClicks)
        assertEquals(1, removeClicks)
    }

    @Test
    fun doneStateShowsRemoveFromDeviceLabelAndInvokesOnRemoveDownload() {
        var downloadClicks = 0
        var removeClicks = 0
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                TrackContextMenu(
                    track = sampleTrack,
                    inPlaylist = null,
                    playlists = emptyList(),
                    isLiked = false,
                    startWithPlaylists = false,
                    onDismiss = {},
                    onPlayNext = {},
                    onToggleLike = {},
                    onAddTo = {},
                    onCreatePlaylist = {},
                    onRemoveFromPlaylist = {},
                    offline = TrackOfflineState.DONE,
                    onDownload = { downloadClicks++ },
                    onRemoveDownload = { removeClicks++ }
                )
            }
        }
        advanceFrames()

        val removeText = context.getString(R.string.track_remove_from_device)
        compose.onNodeWithText(removeText).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.track_download)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.track_download_stop)).assertDoesNotExist()

        compose.onNodeWithText(removeText).performClick()
        advanceFrames()
        assertEquals(0, downloadClicks)
        assertEquals(1, removeClicks)
    }
}
