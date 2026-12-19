package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.korenskoy.yandexmusic.presentation.main.LibraryScreen
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "ru-rRU-w412dp-h950dp")
class PublicPodcastLibraryEntryTest {
    @get:Rule val ui = createComposeRule()

    @Test fun podcastEntryIsOnlyAnExplicitLibraryAction() {
        var opened = 0
        showLibrary(false) { opened++ }
        ui.onNodeWithText("Подкасты").assertIsDisplayed()
        ui.runOnIdle { assertEquals(0, opened) }
        ui.onNodeWithText("Подкасты").performClick()
        ui.runOnIdle { assertEquals(1, opened) }
    }

    @Test fun carLibraryNeverPresentItsOptionalPodcastAction() {
        showLibrary(true) { error("Car UI must not expose the new action") }
        ui.onNodeWithText("Подкасты").assertDoesNotExist()
    }

    private fun showLibrary(car: Boolean, onOpen: () -> Unit) {
        ui.setContent { YandexMusicTheme {
            LibraryScreen(tracks = emptyList(), isLoading = false, currentTrackId = null, isPlaying = false,
                likedTrackIds = emptySet(), downloadedTrackIds = emptySet(), downloadProgress = null,
                onTrackClick = {}, onPlayAllClick = {}, onShuffleClick = {}, onDownloadAllClick = {},
                onCancelDownload = {}, onToggleLike = {}, carModalMode = car, onOpenPublicPodcasts = onOpen)
        } }
    }
}
