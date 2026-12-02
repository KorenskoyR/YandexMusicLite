package com.korenskoy.yandexmusic.presentation

import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.download.TrackOfflineState
import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.lyrics.LyricsAnswer
import com.korenskoy.yandexmusic.data.player.LinkState
import com.korenskoy.yandexmusic.data.repository.PlayerRepositoryImpl
import com.korenskoy.yandexmusic.domain.model.RepeatMode
import com.korenskoy.yandexmusic.presentation.hifi.ArtworkTint
import com.korenskoy.yandexmusic.presentation.hifi.LocalArtworkTint
import com.korenskoy.yandexmusic.presentation.hifi.LocalLinkState
import com.korenskoy.yandexmusic.presentation.hifi.LocalLyrics
import com.korenskoy.yandexmusic.presentation.hifi.LyricsUi
import com.korenskoy.yandexmusic.presentation.player.FullScreenPlayer
import com.korenskoy.yandexmusic.presentation.player.computeTitleRowLayout
import com.korenskoy.yandexmusic.presentation.player.resolveOriginalChips
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import com.korenskoy.yandexmusic.utils.LocalStreamQuality
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-port-xhdpi", application = Application::class)
class TitleRowLayoutTest {

    @get:Rule
    val compose = createComposeRule()

    private val context: Application get() = ApplicationProvider.getApplicationContext()

    private fun renderPlayer(
        withLyrics: Boolean,
        showRepeatAndShuffle: Boolean,
        streamQuality: String?,
        isOriginalVersion: Boolean
    ) {
        val track = TrackDetailsDto(
            id = JsonPrimitive("100"),
            title = "DARE",
            artists = listOf(ArtistDto(name = "Gorillaz")),
            durationMs = 210_000,
            lyricsAvailable = withLyrics
        )
        val lyrics = if (withLyrics) {
            LyricsUi(known = { LyricsAnswer.Text("It's coming up") }, load = { LyricsAnswer.Text("It's coming up") })
        } else {
            LyricsUi()
        }
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                CompositionLocalProvider(
                    LocalArtworkTint provides ArtworkTint(Color(0xFF3F6FC4), Color(0xFF1B2A6B)),
                    LocalLyrics provides lyrics,
                    LocalLinkState provides LinkState.GOOD,
                    LocalStreamQuality provides streamQuality
                ) {
                    Box(Modifier.fillMaxSize()) {
                        FullScreenPlayer(
                            track = track,
                            isPlaying = true,
                            isLiked = false,
                            progress = { 10_000L },
                            queue = listOf(track),
                            onPlayPauseClick = {},
                            onToggleLike = {},
                            onNextClick = {},
                            onPrevClick = {},
                            onSeekTo = {},
                            onTrackSelect = {},
                            onRemoveFromQueue = {},
                            onCollapse = {},
                            onCloseAndClear = {},
                            onDislikeClick = {},
                            sourceLabel = if (showRepeatAndShuffle) "Мне нравится" else "Моя волна",
                            onTrackWave = {},
                            offline = TrackOfflineState.NONE,
                            repeatMode = RepeatMode.OFF,
                            onCycleRepeat = {},
                            shuffled = false,
                            onToggleShuffle = {},
                            showRepeatAndShuffle = showRepeatAndShuffle,
                            isOriginalVersion = isOriginalVersion
                        )
                    }
                }
            }
        }
        repeat(15) {
            compose.mainClock.advanceTimeBy(100)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun fourActionButtonsStayToTheRightOfTitleOn360dpPhone() {
        renderPlayer(
            withLyrics = true,
            showRepeatAndShuffle = false,
            streamQuality = "FLAC · LOSSLESS",
            isOriginalVersion = false
        )
        val titleBounds = compose.onNodeWithText("DARE").getUnclippedBoundsInRoot()
        val lyricsBounds = compose.onNodeWithContentDescription(context.getString(R.string.lyrics_show)).getUnclippedBoundsInRoot()
        val waveBounds = compose.onNodeWithContentDescription(context.getString(R.string.wave_by_track_cd)).getUnclippedBoundsInRoot()

        assertTrue(
            "4 buttons must sit to the right of the title (lyrics.left=${lyricsBounds.left} vs title.right=${titleBounds.right})",
            lyricsBounds.left >= titleBounds.right
        )
        assertTrue(
            "4 buttons must stay on the title row, not drop below (lyrics.top=${lyricsBounds.top} vs title.top=${titleBounds.top})",
            abs(lyricsBounds.top.value - titleBounds.top.value) < 12f
        )
        assertTrue(
            "Wave button must align horizontally with lyrics button",
            abs(waveBounds.top.value - lyricsBounds.top.value) < 4f
        )
    }

    @Test
    fun playlistRepeatAndShuffleStayInQualityRowWhileTrackActionsStayRight() {
        renderPlayer(
            withLyrics = true,
            showRepeatAndShuffle = true,
            streamQuality = "MP3 · 320 КБИТ/С",
            isOriginalVersion = true
        )
        val titleBounds = compose.onNodeWithText("DARE").getUnclippedBoundsInRoot()
        val downloadBounds = compose.onNodeWithContentDescription(context.getString(R.string.track_download)).getUnclippedBoundsInRoot()
        val repeatBounds = compose.onNodeWithContentDescription(context.getString(R.string.cd_repeat)).getUnclippedBoundsInRoot()
        val qualityBounds = compose.onNodeWithText("MP3 · 320 КБИТ/С").getUnclippedBoundsInRoot()

        assertTrue(
            "Track actions stay right of title even with repeat+shuffle active",
            abs(downloadBounds.top.value - titleBounds.top.value) < 12f
        )
        assertTrue(
            "Repeat/Shuffle sit in the quality chip row below title",
            repeatBounds.top > titleBounds.bottom && abs(repeatBounds.top.value - qualityBounds.top.value) < 20f
        )
        compose.onAllNodesWithText("Оригинал", ignoreCase = true).assertCountEquals(1)
    }

    @Test
    fun originalBadgeAppearsOnlyOnceWhenBitrateIsUnknown() {
        renderPlayer(
            withLyrics = true,
            showRepeatAndShuffle = false,
            streamQuality = null,
            isOriginalVersion = true
        )
        compose.onAllNodesWithText("Оригинал", ignoreCase = true).assertCountEquals(1)
    }

    @Test
    fun computeTitleRowLayoutCoversAllBreakpoints() {
        for (widthDp in listOf(320f, 360f, 384f, 393f, 412f, 426f, 512f, 600f, 1024f)) {
            val contentWidthDp = widthDp - 40f
            val layout = computeTitleRowLayout(maxWidthDp = contentWidthDp, trackActionCount = 4, strip = false)
            if (widthDp >= 350f) {
                assertFalse("Width $widthDp dp must keep 4 buttons beside title", layout.stackActionsBelow)
            } else {
                assertTrue("Ultra-narrow $widthDp dp must wrap to preserve title legibility", layout.stackActionsBelow)
            }
        }
        assertFalse(computeTitleRowLayout(maxWidthDp = 280f, trackActionCount = 3, strip = false).stackActionsBelow)
        assertEquals(34f, computeTitleRowLayout(maxWidthDp = 300f, trackActionCount = 6, strip = true).buttonDp, 0.01f)
    }

    @Test
    fun resolveOriginalChipsAndDetectAudioFormatContracts() {
        val withQuality = resolveOriginalChips("MP3 · 320 кбит/с", isOriginalVersion = true, isRadio = false, isLocal = false, originalLabel = "Оригинал")
        assertEquals("MP3 · 320 кбит/с", withQuality.first)
        assertTrue(withQuality.second)

        val legacyDup = resolveOriginalChips("Оригинал", isOriginalVersion = true, isRadio = false, isLocal = false, originalLabel = "Оригинал")
        assertNull(legacyDup.first)
        assertTrue(legacyDup.second)

        val vbr = PlayerRepositoryImpl.detectAudioFormat("1", "audio/mpeg", -1, 317_400)
        assertEquals("MP3", vbr?.codec)
        assertEquals(320, vbr?.bitrateKbps)

        val fallback = PlayerRepositoryImpl.detectAudioFormat("2", "audio/mpeg", -1, -1, bytesLoaded = 7_200_000L, durationMs = 180_000L)
        assertEquals("MP3", fallback?.codec)
        assertEquals(320, fallback?.bitrateKbps)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [35], qualifiers = "w320dp-h240dp-land-mdpi", application = Application::class)
    fun narrowLandscape320x240AuditWithRepeatAndOriginal() {
        verifyUltraNarrowLandscape(qualifiers = "w320dp-h240dp-land-mdpi", fontScale = 1.0f, streamQuality = null)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [35], qualifiers = "w320dp-h240dp-land-mdpi", application = Application::class)
    fun narrowLandscape320x240AuditWithLargeFontAndQuality() {
        verifyUltraNarrowLandscape(qualifiers = "w320dp-h240dp-land-mdpi", fontScale = 1.15f, streamQuality = "FLAC · LOSSLESS")
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [35], qualifiers = "w386dp-h352dp-land-xhdpi", application = Application::class)
    fun narrowLandscape386x352AuditWithRepeatAndOriginal() {
        verifyUltraNarrowLandscape(qualifiers = "w386dp-h352dp-land-xhdpi", fontScale = 1.0f, streamQuality = null)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [35], qualifiers = "w386dp-h352dp-land-xhdpi", application = Application::class)
    fun narrowLandscape386x352AuditWithLargeFontAndQuality() {
        verifyUltraNarrowLandscape(qualifiers = "w386dp-h352dp-land-xhdpi", fontScale = 1.15f, streamQuality = "FLAC · LOSSLESS")
    }

    private fun verifyUltraNarrowLandscape(qualifiers: String, fontScale: Float, streamQuality: String?) {
        val track = TrackDetailsDto(
            id = JsonPrimitive("2"),
            title = "Очень длинное название трека, которое не помещается в одну строку",
            artists = listOf(ArtistDto(name = "Исполнитель с длинным именем")),
            durationMs = 215_000,
            lyricsAvailable = true
        )
        val lyrics = LyricsUi(known = { LyricsAnswer.Text("Слова") }, load = { LyricsAnswer.Text("Слова") })
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val baseDensity = androidx.compose.ui.platform.LocalDensity.current
            CompositionLocalProvider(
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(baseDensity.density, baseDensity.fontScale * fontScale),
                LocalArtworkTint provides ArtworkTint(Color(0xFF3F6FC4), Color(0xFF1B2A6B)),
                LocalLyrics provides lyrics,
                LocalLinkState provides LinkState.GOOD,
                LocalStreamQuality provides streamQuality
            ) {
                YandexMusicTheme(darkTheme = true) {
                    Box(Modifier.fillMaxSize()) {
                        FullScreenPlayer(
                            track = track,
                            isPlaying = true,
                            isLiked = false,
                            progress = { 61_000L },
                            queue = listOf(track),
                            onPlayPauseClick = {},
                            onToggleLike = {},
                            onNextClick = {},
                            onPrevClick = {},
                            onSeekTo = {},
                            onTrackSelect = {},
                            onRemoveFromQueue = {},
                            onCollapse = {},
                            onCloseAndClear = {},
                            onDislikeClick = {},
                            sourceLabel = "Мне нравится",
                            onTrackWave = {},
                            offline = TrackOfflineState.NONE,
                            repeatMode = RepeatMode.ONE,
                            onCycleRepeat = {},
                            shuffled = true,
                            onToggleShuffle = {},
                            showRepeatAndShuffle = true,
                            isOriginalVersion = true
                        )
                    }
                }
            }
        }
        repeat(20) {
            compose.mainClock.advanceTimeBy(100)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
        compose.onAllNodesWithText("Оригинал", ignoreCase = true).assertCountEquals(1)
        val c = org.robolectric.RuntimeEnvironment.getApplication().resources.configuration
        val d = org.robolectric.RuntimeEnvironment.getApplication().resources.displayMetrics.density
        val window = androidx.compose.ui.geometry.Rect(0f, 0f, c.screenWidthDp * d, c.screenHeightDp * d)
        val allNodes = compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher("all") { true }).fetchSemanticsNodes()
        val problems = LayoutAudit.of(allNodes, window, 1f)
        assertTrue("Problems at $qualifiers fontScale=$fontScale q=$streamQuality:\n${problems.joinToString("\n")}", problems.isEmpty())
    }
}
