package com.korenskoy.yandexmusic.presentation

import android.app.Application
import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.DeliveryLevel
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import com.korenskoy.yandexmusic.presentation.car.CarScreen
import com.korenskoy.yandexmusic.presentation.car.LocalCarClock
import com.korenskoy.yandexmusic.presentation.hifi.ArtworkTint
import com.korenskoy.yandexmusic.presentation.hifi.LocalArtworkTint
import com.korenskoy.yandexmusic.presentation.hifi.LocalLinkState
import com.korenskoy.yandexmusic.presentation.main.components.SettingsActions
import com.korenskoy.yandexmusic.presentation.main.components.SettingsSheet
import com.korenskoy.yandexmusic.presentation.main.components.SettingsUiState
import com.korenskoy.yandexmusic.presentation.main.components.TrackContextMenu
import com.korenskoy.yandexmusic.presentation.main.components.WaveTuneSheet
import com.korenskoy.yandexmusic.presentation.player.QueueSheet
import com.korenskoy.yandexmusic.presentation.player.QueueSplit
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * Verifies unified centered compact modal windows across the app (no bottom slide-in or empty space)
 * and smooth size expansion when content grows.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class CenteredWindowCompactnessTest {

    @get:Rule
    val compose = createComposeRule()

    private fun advanceFrames() {
        repeat(16) {
            compose.mainClock.advanceTimeBy(60)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun assertCenteredCompact(tag: String, maxHeightFraction: Float) {
        val roots = compose.onAllNodes(isRoot()).fetchSemanticsNodes()
        val rootBounds = roots.last().boundsInRoot
        val card = compose.onNodeWithTag(tag, useUnmergedTree = true)
        card.assertIsDisplayed()
        val cardBounds = card.fetchSemanticsNode().boundsInRoot

        val rootCenterX = (rootBounds.left + rootBounds.right) / 2f
        val rootCenterY = (rootBounds.top + rootBounds.bottom) / 2f
        val cardCenterX = (cardBounds.left + cardBounds.right) / 2f
        val cardCenterY = (cardBounds.top + cardBounds.bottom) / 2f

        val rootW = rootBounds.width
        val rootH = rootBounds.height
        assertTrue("$tag must be horizontally centered (card=$cardCenterX, root=$rootCenterX)", abs(cardCenterX - rootCenterX) <= rootW * 0.08f)
        assertTrue("$tag must be vertically centered (card=$cardCenterY, root=$rootCenterY)", abs(cardCenterY - rootCenterY) <= rootH * 0.12f)
        assertTrue("$tag must leave top margin", cardBounds.top - rootBounds.top > 12f)
        assertTrue("$tag must leave bottom margin", rootBounds.bottom - cardBounds.bottom > 12f)
        assertTrue(
            "$tag height (${cardBounds.height}) must fit content compactly (< ${rootH * maxHeightFraction})",
            cardBounds.height < rootH * maxHeightFraction
        )
    }

    private fun checkWaveTune(qualifiers: String, maxFrac: Float) {
        RuntimeEnvironment.setQualifiers(qualifiers)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                WaveTuneSheet(tuning = WaveTuning(), onChange = {}, onDismiss = {})
            }
        }
        advanceFrames()
        assertCenteredCompact("wave_tune_window", maxFrac)
    }

    @Test
    fun waveTuneSheet_isCenteredAndCompactInPortrait() =
        checkWaveTune("w711dp-h1138dp-port-xhdpi", 0.70f)

    @Test
    fun waveTuneSheet_isCenteredAndCompactInLandscape() =
        checkWaveTune("w1138dp-h711dp-land-xhdpi", 0.90f)

    private fun checkCarWaveTune(qualifiers: String, maxFrac: Float) {
        val sampleTrack = TrackDetailsDto(
            id = JsonPrimitive("1"),
            title = "Test Track",
            artists = listOf(ArtistDto(name = "Artist")),
            durationMs = 200_000L
        )
        RuntimeEnvironment.setQualifiers(qualifiers)
        compose.mainClock.autoAdvance = false
        val isLandscape = qualifiers.contains("land")
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                CompositionLocalProvider(
                    LocalCarClock provides { 1_700_000_000_000L },
                    LocalArtworkTint provides ArtworkTint.Neutral,
                    LocalLinkState provides DeliveryLevel.GOOD
                ) {
                    CarScreen(
                        currentTrack = sampleTrack,
                        isPlaying = true,
                        likedTrackIds = emptySet(),
                        onPlayPauseClick = {},
                        onNextClick = {},
                        onPrevClick = {},
                        onToggleLike = {},
                        onDislikeClick = {},
                        onPlayMyVibe = {},
                        onPlayFavorites = {},
                        onPlayRadio = {},
                        onExit = {},
                        isLandscape = isLandscape,
                        source = PlaylistSource.VIBE,
                        initialTuneOpen = true
                    )
                }
            }
        }
        advanceFrames()
        assertCenteredCompact("car_tune_window", maxFrac)
    }

    @Test
    fun carScreenWaveTune_opensAsCenteredModalWindowInPortrait() =
        checkCarWaveTune("w711dp-h1138dp-port-xhdpi", 0.72f)

    @Test
    fun carScreenWaveTune_opensAsCenteredModalWindowInLandscape() =
        checkCarWaveTune("w1138dp-h711dp-land-xhdpi", 0.90f)

    @Test
    fun settingsSheet_startsCompactAndGrowsOnPlayback() {
        RuntimeEnvironment.setQualifiers("w711dp-h1138dp-port-xhdpi")
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                SettingsSheet(
                    state = SettingsUiState(accountName = "Test User"),
                    actions = SettingsActions(),
                    onDismiss = {},
                    initialPage = null
                )
            }
        }
        advanceFrames()
        assertCenteredCompact("settings_window", 0.65f)
        val initialHeight = compose.onNodeWithTag("settings_window", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.height

        compose.onNodeWithText("Воспроизведение").performClick()
        advanceFrames()
        val expandedHeight = compose.onNodeWithTag("settings_window", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.height
        assertTrue(
            "Settings window must grow when navigating to Playback ($initialHeight -> $expandedHeight)",
            expandedHeight > initialHeight + 100f
        )
        assertCenteredCompact("settings_window", 0.94f)
    }

    @Test
    fun queueSheet_twoTracksStayCompactAndCentered() {
        RuntimeEnvironment.setQualifiers("w711dp-h1138dp-port-xhdpi")
        compose.mainClock.autoAdvance = false
        val t1 = TrackDetailsDto(id = JsonPrimitive("1"), title = "First", artists = listOf(ArtistDto(name = "A")))
        val t2 = TrackDetailsDto(id = JsonPrimitive("2"), title = "Second", artists = listOf(ArtistDto(name = "B")))
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                QueueSheet(
                    visible = true,
                    split = QueueSplit(current = t1, next = listOf(t2)),
                    isPlaying = true,
                    sourceLabel = "Моя волна",
                    isFetchingMore = false,
                    fullHeight = false,
                    onDismiss = {},
                    onTrackSelect = {},
                    onRemove = {},
                    onMove = { _, _ -> },
                    onLoadMore = {}
                )
            }
        }
        advanceFrames()
        assertCenteredCompact("queue_window", 0.55f)
    }

    private fun checkTrackContextMenu(qualifiers: String, maxFrac: Float) {
        val track = TrackDetailsDto(
            id = JsonPrimitive("42"),
            title = "Midnight City",
            artists = listOf(ArtistDto(name = "M83"))
        )
        RuntimeEnvironment.setQualifiers(qualifiers)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                TrackContextMenu(
                    track = track,
                    inPlaylist = null,
                    playlists = emptyList(),
                    isLiked = false,
                    startWithPlaylists = false,
                    onDismiss = {},
                    onPlayNext = {},
                    onToggleLike = {},
                    onAddTo = {},
                    onCreatePlaylist = {},
                    onRemoveFromPlaylist = {}
                )
            }
        }
        advanceFrames()
        assertCenteredCompact("track_menu_window", maxFrac)
    }

    @Test
    fun trackContextMenu_isCenteredAndCompactInPortrait() =
        checkTrackContextMenu("w711dp-h1138dp-port-xhdpi", 0.72f)

    @Test
    fun trackContextMenu_isCenteredAndCompactInLandscape() =
        checkTrackContextMenu("w1138dp-h711dp-land-xhdpi", 0.90f)
}
