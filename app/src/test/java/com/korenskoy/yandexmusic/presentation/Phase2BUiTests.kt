package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.dto.TrackAlbumDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.lyrics.LyricsAnswer
import com.korenskoy.yandexmusic.data.player.DeliveryLevel
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.domain.model.WaveMood
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import com.korenskoy.yandexmusic.presentation.car.CarScreen
import com.korenskoy.yandexmusic.presentation.car.LocalCarClock
import com.korenskoy.yandexmusic.presentation.hifi.ArtworkTint
import com.korenskoy.yandexmusic.presentation.hifi.HiFiFilterPill
import com.korenskoy.yandexmusic.presentation.hifi.LocalArtworkTint
import com.korenskoy.yandexmusic.presentation.hifi.LocalLinkState
import com.korenskoy.yandexmusic.presentation.hifi.LocalLyrics
import com.korenskoy.yandexmusic.presentation.hifi.LyricsUi
import com.korenskoy.yandexmusic.presentation.main.components.WaveTuneChoices
import com.korenskoy.yandexmusic.presentation.player.shareTrackUrl
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import com.korenskoy.yandexmusic.utils.LocalAppWindowSize
import com.korenskoy.yandexmusic.utils.clampExtraSafeInsetsPx
import com.korenskoy.yandexmusic.widget.playerSpec
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-mdpi", application = Application::class)
class Phase2BUiTests {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun clampExtraSafeInsetsPreservesLiAutoQuickBarAndProtectsSmallScreens() {
        val liAuto = clampExtraSafeInsetsPx(
            windowWidthPx = 2880,
            windowHeightPx = 1620,
            leftPx = 974,
            topPx = 0,
            rightPx = 0,
            bottomPx = 0,
            minUsablePx = 240
        )
        assertEquals(974, liAuto.left)
        assertEquals(0, liAuto.right)
        assertEquals(1906, 2880 - liAuto.left - liAuto.right)

        val smallPhone = clampExtraSafeInsetsPx(
            windowWidthPx = 360,
            windowHeightPx = 640,
            leftPx = 974,
            topPx = 500,
            rightPx = 200,
            bottomPx = 400,
            minUsablePx = 240
        )
        assertTrue("Usable width must stay >= 240px", 360 - smallPhone.left - smallPhone.right >= 240)
        assertTrue("Usable height must stay >= 240px", 640 - smallPhone.top - smallPhone.bottom >= 240)
    }

    @Test
    fun shareTrackUrlBuildsCanonicalLinks() {
        val withAlbum = TrackDetailsDto(
            id = JsonPrimitive("456"),
            title = "Группа крови",
            albums = listOf(TrackAlbumDto(id = JsonPrimitive("123"), title = "Группа крови"))
        )
        assertEquals("https://music.yandex.ru/album/123/track/456", shareTrackUrl(withAlbum))

        val withoutAlbum = TrackDetailsDto(
            id = JsonPrimitive("456:999"),
            title = "Группа крови"
        )
        assertEquals("https://music.yandex.ru/track/456", shareTrackUrl(withoutAlbum))
    }

    @Test
    fun customEqualizerFilterPillReceivesLongPressForDeletion() {
        var clicked = 0
        var longClicked = 0
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                HiFiFilterPill(
                    text = "Мой бас",
                    selected = false,
                    onClick = { clicked++ },
                    onLongClick = { longClicked++ },
                    onLongClickLabel = "Переименовать или удалить"
                )
            }
        }

        compose.onNodeWithText("Мой бас").performTouchInput { longClick() }
        compose.waitForIdle()
        assertEquals(1, longClicked)
        assertEquals(0, clicked)
    }

    @Test
    fun waveTuneChoicesRenderAndSwitchInLightTheme() {
        var latest = WaveTuning()
        compose.setContent {
            YandexMusicTheme(darkTheme = false) {
                var tuning by remember { mutableStateOf(WaveTuning()) }
                Column {
                    WaveTuneChoices(
                        tuning = tuning,
                        onChange = {
                            tuning = it
                            latest = it
                        },
                        segments = false
                    )
                }
            }
        }

        compose.onNodeWithText("Бодрое").assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(WaveMood.ACTIVE, latest.mood)
    }

    @Test
    fun playerWidgetSpecSupportsCompact4x2Heights() {
        val compact72 = playerSpec(w = 320f, h = 72f, fontScale = 1f, canReact = true, isRadio = false)
        assertTrue(compact72.knob in 36f..40f)
        assertTrue(compact72.showDislike && compact72.showLike)
        assertFalse(compact72.showCover)

        val compact88 = playerSpec(w = 320f, h = 88f, fontScale = 1f, canReact = true, isRadio = false)
        assertTrue(compact88.knob in 36f..40f)
        assertTrue(compact88.showCover)
        assertTrue(compact88.cover >= 32f)

        val compact110 = playerSpec(w = 320f, h = 110f, fontScale = 1f, canReact = true, isRadio = false)
        assertTrue(compact110.showCover)
        assertTrue(compact110.showBar)
        assertTrue(compact110.showArtist)
    }

    @Test
    fun carScreenStandingSplitKeepsControlsClearAndShareReachableThroughMenu() {
        val track = TrackDetailsDto(
            id = JsonPrimitive("77"),
            title = "Звезда по имени Солнце",
            artists = listOf(ArtistDto(name = "Кино")),
            durationMs = 225_000L
        )
        var shared: TrackDetailsDto? = null
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                CompositionLocalProvider(
                    LocalAppWindowSize provides IntSize(400, 626),
                    LocalArtworkTint provides ArtworkTint(Color(0xFF442222), Color(0xFF1A1010)),
                    LocalLyrics provides LyricsUi(known = { LyricsAnswer.Text("Белый снег") }, load = { LyricsAnswer.Text("Белый снег") }),
                    LocalCarClock provides { 1_792_567_800_000L },
                    LocalLinkState provides DeliveryLevel.GOOD
                ) {
                    Box(Modifier.size(400.dp, 626.dp)) {
                        CarScreen(
                            currentTrack = track,
                            isPlaying = true,
                            likedTrackIds = setOf("77"),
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
                            isLandscape = false,
                            durationMs = 225_000L,
                            source = PlaylistSource.VIBE,
                            onShareClick = { shared = it }
                        )
                    }
                }
            }
        }

        val playNode = compose.onNodeWithContentDescription("Воспроизведение или пауза").assertIsDisplayed()
        compose.onNodeWithContentDescription("Настроить волну").assertIsDisplayed()
        compose.onNodeWithContentDescription("Текст песни").assertDoesNotExist()
        compose.onNodeWithContentDescription("Поделиться").assertDoesNotExist()
        compose.onNodeWithText("Моя волна").assertIsDisplayed()

        val playBounds = playNode.fetchSemanticsNode().boundsInRoot
        val dockBounds = compose.onNodeWithText("Моя волна").fetchSemanticsNode().boundsInRoot
        assertTrue("Play knob (${playBounds.bottom}) must not overlap dock (${dockBounds.top})", playBounds.bottom <= dockBounds.top)

        compose.onNodeWithContentDescription("Меню").assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription("Текст песни").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Поделиться").performScrollTo().assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals("77", shared?.idString)
    }

    @Test
    fun carScreenShortLandscapeShrinksGaugeCleanlyWithoutOverflow() {
        val track = TrackDetailsDto(
            id = JsonPrimitive("88"),
            title = "Спокойная ночь",
            artists = listOf(ArtistDto(name = "Кино")),
            durationMs = 300_000L
        )
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                CompositionLocalProvider(
                    LocalAppWindowSize provides IntSize(1280, 480),
                    LocalArtworkTint provides ArtworkTint(Color(0xFF283A50), Color(0xFF101824)),
                    LocalLyrics provides LyricsUi(known = { LyricsAnswer.None }, load = { LyricsAnswer.None }),
                    LocalCarClock provides { 1_792_567_800_000L },
                    LocalLinkState provides DeliveryLevel.GOOD
                ) {
                    Box(Modifier.size(1280.dp, 480.dp)) {
                        CarScreen(
                            currentTrack = track,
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
                            durationMs = 300_000L,
                            source = PlaylistSource.VIBE,
                            onShareClick = {}
                        )
                    }
                }
            }
        }

        val playBounds = compose.onNodeWithContentDescription("Воспроизведение или пауза").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val dockBounds = compose.onNodeWithText("Моя волна").fetchSemanticsNode().boundsInRoot
        assertTrue("Play knob (${playBounds.bottom}) must stay above dock (${dockBounds.top}) at 1280x480", playBounds.bottom <= dockBounds.top + 1f)
    }
}
