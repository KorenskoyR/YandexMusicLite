package com.korenskoy.yandexmusic.data.download

import android.app.Application
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import com.korenskoy.yandexmusic.presentation.main.LibraryScreen
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class OfflineArtworkScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun downloadsDoNotRequestALibraryRefreshButOrdinaryLikedMusicStillDoes() {
        val section = mutableStateOf("DOWNLOADED")
        var refreshes = 0
        compose.setContent {
            YandexMusicTheme {
                key(section.value) {
                    LibraryScreen(
                        tracks = emptyList(), isLoading = false, currentTrackId = null, isPlaying = false,
                        likedTrackIds = emptySet(), downloadedTrackIds = emptySet(), downloadProgress = null,
                        onTrackClick = {}, onPlayAllClick = {}, onShuffleClick = {}, onDownloadAllClick = {},
                        onCancelDownload = {}, onToggleLike = {}, initialSection = section.value,
                        onSectionShown = { refreshes++ }
                    )
                }
            }
        }
        compose.runOnIdle {
            assertEquals("Opening Downloads must not ask the server for the library", 0, refreshes)
            assertEquals(true, OfflineArtworkMode.localOnly)
            section.value = "LIKED"
        }
        compose.runOnIdle {
            assertEquals(false, OfflineArtworkMode.localOnly)
            assertEquals(1, refreshes)
        }
    }
}
