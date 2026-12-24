package com.korenskoy.yandexmusic.presentation

import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.download.TrackOfflineState
import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.lyrics.LyricsAnswer
import com.korenskoy.yandexmusic.data.player.DeliveryLevel
import com.korenskoy.yandexmusic.data.player.DeliverySnapshot
import com.korenskoy.yandexmusic.data.player.DeliverySource
import com.korenskoy.yandexmusic.data.player.DeliveryTransport
import com.korenskoy.yandexmusic.data.player.SoundQuality
import com.korenskoy.yandexmusic.data.repository.PlayerRepositoryImpl
import com.korenskoy.yandexmusic.domain.model.RepeatMode
import com.korenskoy.yandexmusic.presentation.hifi.ArtworkTint
import com.korenskoy.yandexmusic.presentation.hifi.LocalArtworkTint
import com.korenskoy.yandexmusic.presentation.hifi.LocalLinkState
import com.korenskoy.yandexmusic.presentation.hifi.LocalLyrics
import com.korenskoy.yandexmusic.presentation.hifi.LocalTrackLinks
import com.korenskoy.yandexmusic.presentation.hifi.LyricsUi
import com.korenskoy.yandexmusic.presentation.hifi.TrackLinks
import com.korenskoy.yandexmusic.presentation.hifi.remoteFocus
import com.korenskoy.yandexmusic.presentation.player.FullScreenPlayer
import com.korenskoy.yandexmusic.presentation.player.DeliveryDetailsDialog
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

    // Robolectric's window can stay in touch mode even after requestInputMode(Keyboard).
    // Give Compose a D-pad input source. Actual focus search and key dispatch stay intact.
    private object RemoteInput : InputModeManager {
        override val inputMode = InputMode.Keyboard
        override fun requestInputMode(inputMode: InputMode) = inputMode == this.inputMode
    }

    private fun renderPlayer(
        withLyrics: Boolean,
        showRepeatAndShuffle: Boolean,
        streamQuality: String?,
        isOriginalVersion: Boolean,
        dark: Boolean = true,
        isRadio: Boolean = false,
        link: () -> DeliveryLevel = { DeliveryLevel.GOOD },
        readSnapshot: (() -> DeliverySnapshot)? = null,
        artist: String = "Gorillaz",
        actions: MutableList<String>? = null,
        remote: Boolean = false
    ) {
        val showDelivery = mutableStateOf(false)
        val links = actions?.let { events -> TrackLinks(onArtist = { events += "artist" }, onAlbum = {}) }
        val track = TrackDetailsDto(
            id = JsonPrimitive("100"),
            title = "DARE",
            isRadio = isRadio,
            artists = listOf(ArtistDto(id = JsonPrimitive("11"), name = artist)),
            durationMs = 210_000,
            lyricsAvailable = withLyrics
        )
        val lyrics = if (withLyrics) {
            LyricsUi(known = { LyricsAnswer.Text("It's coming up") }, load = { LyricsAnswer.Text("It's coming up") })
        } else {
            LyricsUi()
        }
        compose.mainClock.autoAdvance = remote
        compose.setContent {
            YandexMusicTheme(darkTheme = dark) {
                CompositionLocalProvider(
                    LocalInputModeManager provides if (remote) RemoteInput else LocalInputModeManager.current,
                    LocalArtworkTint provides ArtworkTint(Color(0xFF3F6FC4), Color(0xFF1B2A6B)),
                    LocalLyrics provides lyrics,
                    LocalTrackLinks provides links,
                    LocalLinkState provides link(),
                    LocalStreamQuality provides streamQuality
                ) {
                    // MainScreen hosts the full player inside a remoteFocus window.
                    Box(Modifier.fillMaxSize().remoteFocus()) {
                        if (showDelivery.value && readSnapshot != null) {
                            DeliveryDetailsDialog(readSnapshot) { showDelivery.value = false }
                        }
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
                            onDeliveryClick = {
                                actions?.add("network")
                                showDelivery.value = true
                            },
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
    @Config(qualifiers = "w711dp-h711dp-port-180dpi")
    fun artistAndNetworkOwnSeparateTouchTargetsBeforeFormatIsKnown() {
        val actions = mutableListOf<String>()
        renderPlayer(false, true, null, false, artist = "Tester", actions = actions)
        val artist = compose.onNodeWithText("Tester").assertHasClickAction()
        val signal = compose.onNodeWithContentDescription("Хорошая связь")
        val name = artist.fetchSemanticsNode().touchBoundsInRoot
        val bars = signal.fetchSemanticsNode().touchBoundsInRoot
        val minimum = with(compose.density) { 48.dp.roundToPx() }
        assertTrue("artist=$name signal=$bars", name.bottom <= bars.top)
        assertTrue(name.height >= minimum && bars.height >= minimum)
        artist.performTouchInput { click(Offset(center.x, height - 1f)) }
        signal.performTouchInput { click(Offset(center.x, 1f)) }
        compose.runOnIdle { assertEquals(listOf("artist", "network"), actions) }
    }

    @Test
    @Config(qualifiers = "w900dp-h280dp-land-mdpi")
    fun remoteMovesFromArtistToNetworkAndBackInLightStrip() {
        val actions = mutableListOf<String>()
        renderPlayer(false, false, null, false, dark = false, artist = "Tester", actions = actions, remote = true)
        val artist = compose.onNodeWithText("Tester")
        val signal = compose.onNodeWithContentDescription("Хорошая связь")
        assertTrue(artist.fetchSemanticsNode().touchBoundsInRoot.bottom <= signal.fetchSemanticsNode().touchBoundsInRoot.top)
        artist.requestFocus().assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
        signal.assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        signal.performKeyInput { pressKey(Key.DirectionUp) }
        artist.assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        compose.runOnIdle { assertEquals(listOf("network", "artist"), actions) }
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-port-xhdpi")
    fun longArtistNameLeavesQualityAndNetworkReachableOnPhone() {
        val artist = "Длинное имя исполнителя ".repeat(5)
        renderPlayer(false, true, "MP3 · 320", false, artist = artist, actions = mutableListOf())
        val name = compose.onNodeWithText(artist).fetchSemanticsNode().touchBoundsInRoot
        val quality = compose.onNodeWithText("MP3 · 320").fetchSemanticsNode().touchBoundsInRoot
        val bars = compose.onNodeWithContentDescription("Хорошая связь").fetchSemanticsNode().touchBoundsInRoot
        assertTrue(name.bottom <= minOf(quality.top, bars.top))
        assertTrue(quality.right <= bars.left)
    }

    @Test
    fun playerHasOneNetworkButtonRightOfTheFormatEvenWhenConnectionIsHealthy() {
        renderPlayer(
            withLyrics = false,
            showRepeatAndShuffle = true,
            streamQuality = "FLAC · LOSSLESS",
            isOriginalVersion = true
        )
        val format = compose.onNodeWithText("FLAC · LOSSLESS").getUnclippedBoundsInRoot()
        val network = compose.onNodeWithContentDescription("Хорошая связь").assertHasClickAction().getUnclippedBoundsInRoot()
        val repeat = compose.onNodeWithContentDescription(context.getString(R.string.cd_repeat)).getUnclippedBoundsInRoot()
        assertTrue(network.left >= format.right && network.right <= repeat.left)
        assertTrue(network.top <= format.top && network.bottom >= format.bottom)
        compose.onAllNodesWithText("Оригинал", ignoreCase = true).assertCountEquals(1)
    }

    @Test
    fun playerKeepsNetworkButtonBeforeFormatIsKnown() {
        renderPlayer(withLyrics = false, showRepeatAndShuffle = false, streamQuality = null, isOriginalVersion = false)
        compose.onNodeWithContentDescription("Хорошая связь").assertHasClickAction()
    }

    @Test
    @Config(qualifiers = "w900dp-h280dp-land-mdpi")
    fun lightStripNetworkStaysBesideRadioWithoutInventingABitrateOrCoverWarning() {
        val signal = mutableStateOf(DeliveryLevel.CHECKING)
        renderPlayer(
            withLyrics = false, showRepeatAndShuffle = false, streamQuality = null,
            isOriginalVersion = false, dark = false, isRadio = true, link = { signal.value }
        )
        val format = compose.onNodeWithText("РАДИО").getUnclippedBoundsInRoot()
        val network = compose.onNodeWithContentDescription("Проверка связи").assertHasClickAction().getUnclippedBoundsInRoot()
        // Radio's non-clickable chip exposes the text bounds, not the whole background.
        val offset = (network.top + network.bottom - format.top - format.bottom).value / 2f
        assertTrue("format=$format, network=$network", network.left >= format.right && abs(offset) <= 1f)
        for ((level, label) in listOf(
            DeliveryLevel.NONE to "Нет связи",
            DeliveryLevel.WEAK to "Слабая связь",
            DeliveryLevel.EXCELLENT to "Отличная связь"
        )) {
            compose.runOnIdle { signal.value = level }
            compose.mainClock.advanceTimeBy(500)
            compose.onAllNodesWithText(label).assertCountEquals(0)
            assertEquals(network, compose.onNodeWithContentDescription(label).assertHasClickAction().getUnclippedBoundsInRoot())
        }
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-xhdpi")
    fun networkDialogReadsTheCurrentSourceOnlyWhileOpenAndClearsUnavailableData() {
        var calls = 0
        var snapshot = DeliverySnapshot(
            DeliveryLevel.GOOD, DeliveryTransport.WIFI, 2_450, SoundQuality.OPTIMAL,
            "AAC · 192 кбит/с", DeliverySource.STREAM, 3
        )
        renderPlayer(
            withLyrics = false, showRepeatAndShuffle = true, streamQuality = "AAC · 192 кбит/с",
            isOriginalVersion = false, dark = false, readSnapshot = { calls++; snapshot }
        )
        assertEquals(0, calls)
        compose.onNodeWithContentDescription("Хорошая связь").performClick()
        compose.mainClock.advanceTimeBy(550)
        assertEquals(1, calls)
        for (text in listOf("Связь и воспроизведение", "Хорошая связь", "Wi-Fi", "2,5 Мбит/с", "Оптимальное", "AAC · 192 кбит/с", "Поток", "3")) {
            compose.onNodeWithText(text).assertIsDisplayed()
        }
        snapshot = snapshot.copy(level = DeliveryLevel.WEAK, transport = DeliveryTransport.CELLULAR, speedKbps = 477, source = DeliverySource.CACHE)
        compose.mainClock.advanceTimeBy(1_500)
        for (text in listOf("Слабая связь", "Мобильная сеть", "477 кбит/с", "Кэш")) {
            compose.onNodeWithText(text).assertIsDisplayed()
        }
        snapshot = snapshot.copy(
            level = DeliveryLevel.NONE, transport = DeliveryTransport.NONE,
            speedKbps = null, format = null, source = DeliverySource.UNKNOWN, readyTracks = 0
        )
        compose.mainClock.advanceTimeBy(1_500)
        compose.onNodeWithText("Нет замера").assertIsDisplayed()
        compose.onNodeWithText("Нет подключения").assertIsDisplayed()
        compose.onAllNodesWithText("—").assertCountEquals(2)
        compose.onAllNodesWithText("477 кбит/с").assertCountEquals(0)
        compose.onNodeWithText("Понятно").performClick()
        compose.mainClock.advanceTimeBy(2_000)
        compose.onAllNodesWithText("Связь и воспроизведение").assertCountEquals(0)
        assertEquals(3, calls)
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
                LocalLinkState provides DeliveryLevel.GOOD,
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
        compose.onNodeWithContentDescription("Хорошая связь").assertHasClickAction()
        val c = org.robolectric.RuntimeEnvironment.getApplication().resources.configuration
        val d = org.robolectric.RuntimeEnvironment.getApplication().resources.displayMetrics.density
        val window = androidx.compose.ui.geometry.Rect(0f, 0f, c.screenWidthDp * d, c.screenHeightDp * d)
        val allNodes = compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher("all") { true }).fetchSemanticsNodes()
        val problems = LayoutAudit.of(allNodes, window, 1f)
        assertTrue("Problems at $qualifiers fontScale=$fontScale q=$streamQuality:\n${problems.joinToString("\n")}", problems.isEmpty())
    }
}
