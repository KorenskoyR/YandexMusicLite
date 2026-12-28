package com.korenskoy.yandexmusic.presentation

import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import com.korenskoy.yandexmusic.domain.model.CarLayout
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.domain.model.CarUnderCover
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import com.korenskoy.yandexmusic.presentation.car.CAR_CONTROLS_MAX
import com.korenskoy.yandexmusic.presentation.car.CarScreen
import com.korenskoy.yandexmusic.presentation.car.DRIVER_COLUMN
import com.korenskoy.yandexmusic.presentation.car.carControlsGrow
import com.korenskoy.yandexmusic.presentation.car.carDriverWidth
import com.korenskoy.yandexmusic.presentation.car.carStandingGaugeExtra
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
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
 * Bug-First & regression checks for Car Mode visual harmony (v1.14.12 large cover + NextRow card proportions
 * across CarUnderCover.NEXT and CarUnderCover.QUEUE, single-row controls on standard standing screens, and
 * two-row fallback reserved for narrow split windows).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], application = Application::class)
class CarHarmonyTest {

    @get:Rule
    val compose = createComposeRule()

    private fun track(id: String, title: String, artist: String = "Янка Дягилева") =
        TrackDetailsDto(
            id = JsonPrimitive(id),
            title = title,
            artists = listOf(ArtistDto(name = artist)),
            durationMs = 200_000,
            lyricsAvailable = false
        )

    private val current = track("0", "От большого ума")
    private val upcoming = listOf(
        track("1", "Первый следующий"),
        track("2", "Второй следующий"),
        track("3", "Третий следующий"),
        track("4", "Четвёртый следующий")
    )

    private fun renderCar(
        landscape: Boolean,
        underCover: CarUnderCover,
        scale: Float = 1f,
        onOpenSearch: (() -> Unit)? = {},
        layout: () -> CarLayout = { CarLayout.AUTO },
        sourceBar: () -> Boolean = { true },
        wheelLeft: () -> Boolean = { true },
        permanent: Boolean = false,
        onExit: () -> Unit = {},
        onExitPermanent: () -> Unit = onExit,
        track: () -> TrackDetailsDto? = { current },
        restored: () -> Boolean = { true },
        onPlayWave: () -> Unit = {},
        clock: () -> Long = System::currentTimeMillis
    ) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density * scale, baseDensity.fontScale),
                com.korenskoy.yandexmusic.utils.LocalInterfaceScale provides scale,
                com.korenskoy.yandexmusic.presentation.car.LocalCarClock provides clock
            ) {
                YandexMusicTheme {
                    Box(Modifier.fillMaxSize()) {
                        CarScreen(
                            currentTrack = track(),
                            sessionRestored = restored(),
                            isPlaying = false,
                            likedTrackIds = emptySet(),
                            onPlayPauseClick = {},
                            onNextClick = {},
                            onPrevClick = {},
                            onToggleLike = {},
                            onDislikeClick = {},
                            onPlayMyVibe = onPlayWave,
                            onPlayFavorites = {},
                            onPlayHits = {},
                            onPlayDownloaded = {},
                            onPlayRadio = {},
                            onExit = onExit,
                            onExitPermanent = onExitPermanent,
                            carOnlyMode = permanent,
                            carSourceBar = sourceBar(),
                            layout = layout(),
                            steeringWheelOnLeft = wheelLeft(),
                            isLandscape = landscape,
                            underCover = underCover,
                            upcoming = upcoming,
                            source = PlaylistSource.VIBE,
                            waveTuning = WaveTuning(),
                            onOpenSettings = {},
                            onVoiceSearch = {},
                            onOpenSearch = onOpenSearch
                        )
                    }
                }
            }
        }
        settle()
    }

    private fun settle() {
        // Publish pending state writes before stepping the paused clock, even after a long audit.
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        repeat(10) {
            compose.mainClock.advanceTimeBy(100)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun SemanticsNode.rect(): Rect = boundsInRoot

    @Test
    fun pureFormulasRestoreV11412AtDefaultScaleAndProtectFarColumn() {
        // Default 1.0x scale does not inflate controls with unconditional 1.3x boost
        assertEquals(1.0f, carControlsGrow(1.0f), 0.001f)
        assertEquals(1.0f, carControlsGrow(0.8f), 0.001f)
        assertEquals(1.5f, carControlsGrow(1.5f), 0.001f)
        assertEquals(CAR_CONTROLS_MAX, carControlsGrow(3.0f), 0.001f)

        // At 1280x720 (roomWidth = 1192f), driver column stays 652f, leaving 500f for the right cover column
        val room = 1192f
        assertEquals(DRIVER_COLUMN, carDriverWidth(room, 1.0f), 0.5f)
        // Even at 1.5x interface scale, right column keeps at least 400f (so 400 cover / 88 NextRow stay readable)
        assertEquals(room - 40f - 400f, carDriverWidth(room, 1.5f), 0.5f)
        // Narrower screens adapt proportionally and never shrink driver below 652f
        assertEquals(DRIVER_COLUMN, carDriverWidth(800f, 1.5f), 0.5f)

        // Standard phone/tablet portrait does not reserve extra two-row control height at 1.0x
        assertEquals(0f, carStandingGaugeExtra(600f, 1.0f), 0.1f)
        assertEquals(0f, carStandingGaugeExtra(393f, 1.0f), 0.1f)
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-mdpi")
    fun landscapeWithNextRowHasLargeCoverAndReadableCards() {
        renderCar(landscape = true, underCover = CarUnderCover.NEXT)
        val app = RuntimeEnvironment.getApplication()
        val coverBounds = compose.onNodeWithContentDescription("От большого ума").fetchSemanticsNode().rect()
        val nextCardBounds = compose.onNodeWithContentDescription(
            app.getString(R.string.car_next_play_cd, "Первый следующий")
        ).fetchSemanticsNode().rect()
        val settingsBounds = compose.onNodeWithContentDescription(app.getString(R.string.library_settings)).fetchSemanticsNode().rect()

        // In NEXT mode at 1280x720 (604 dp column height), 88 dp NextRow leaves 353x353 for the square cover
        // (up from crushed 304x304 in v1.16.0) while keeping 4 full-size NextCard thumbnails readable
        assertTrue("Expected large cover >= 350 dp in NEXT mode, got ${coverBounds.width}x${coverBounds.height}", coverBounds.width >= 350f)
        // NextRow cards should be full ~88 dp wide, not crushed to 64 dp
        assertTrue("Expected NextCard width >= 82 dp, got ${nextCardBounds.width}", nextCardBounds.width >= 82f)
        // Header settings button should not be bloated by 1.3x
        assertTrue("Expected compact header button ~56 dp (<= 62 dp), got ${settingsBounds.width}", settingsBounds.width <= 62f)
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-mdpi")
    fun landscapeWithQueueButtonHas500dpCover() {
        renderCar(landscape = true, underCover = CarUnderCover.QUEUE)
        val coverBounds = compose.onNodeWithContentDescription("От большого ума").fetchSemanticsNode().rect()
        assertTrue("Expected large cover >= 470 dp in QUEUE mode, got ${coverBounds.width}", coverBounds.width >= 470f)
    }

    @Test
    @Config(qualifiers = "w393dp-h873dp-port-xxhdpi")
    fun standingPhoneKeepsFiveButtonsInOneRowAndShowsNextRow() {
        val app = RuntimeEnvironment.getApplication()
        // Standard phone 393x873 portrait at 1.0x: Play, Prev, Next, Like, Dislike share the same horizontal centerline (1 row)
        renderCar(landscape = false, underCover = CarUnderCover.NEXT)
        val playPhone = compose.onNodeWithContentDescription(app.getString(R.string.cd_vosproizvedenie_ili_pauza)).fetchSemanticsNode().rect()
        val likePhone = compose.onNodeWithContentDescription(app.getString(R.string.cd_nravitsya)).fetchSemanticsNode().rect()
        val coverPhone = compose.onNodeWithContentDescription("От большого ума").fetchSemanticsNode().rect()
        val densityPhone = RuntimeEnvironment.getApplication().resources.displayMetrics.density
        assertTrue(
            "Standard phone should keep 5 controls in 1 row: playY=${playPhone.center.y} likeY=${likePhone.center.y}",
            abs(playPhone.center.y - likePhone.center.y) < 16f * densityPhone
        )
        assertTrue(
            "Standing phone cover should be large (>= 160 dp), got ${coverPhone.width / densityPhone}",
            coverPhone.width / densityPhone >= 160f
        )
        // NextRow header must be visible on standard phone when NEXT is chosen
        compose.onNodeWithText("ДАЛЕЕ В ВОЛНЕ").fetchSemanticsNode()
        compose.onNodeWithText("Очередь").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w426dp-h720dp-port-mdpi")
    fun scaledStandingSplitStacksReactionsBelowPlay() {
        val app = RuntimeEnvironment.getApplication()
        // Narrow split beside navigator (426x720 mdpi) at 1.5x interface scale: reactions move to second row cleanly below Play
        renderCar(landscape = false, underCover = CarUnderCover.QUEUE, scale = 1.5f)
        val playSplit = compose.onNodeWithContentDescription(app.getString(R.string.cd_vosproizvedenie_ili_pauza)).fetchSemanticsNode().rect()
        val likeSplit = compose.onNodeWithContentDescription(app.getString(R.string.cd_nravitsya)).fetchSemanticsNode().rect()
        assertTrue(
            "Narrow scaled split should stack reactions below Play: playY=${playSplit.center.y} likeY=${likeSplit.center.y}",
            likeSplit.center.y - playSplit.center.y > 40f
        )
    }

    @Test
    @Config(qualifiers = "w576dp-h720dp-port-mdpi")
    fun split7030StandingKeepsRichCoverOneRowControlsAndSearchButton() {
        val app = RuntimeEnvironment.getApplication()
        renderCar(landscape = false, underCover = CarUnderCover.QUEUE)
        val cover = compose.onNodeWithContentDescription("От большого ума").fetchSemanticsNode().rect()
        val play = compose.onNodeWithContentDescription(app.getString(R.string.cd_vosproizvedenie_ili_pauza)).fetchSemanticsNode().rect()
        val prev = compose.onNodeWithContentDescription(app.getString(R.string.cd_predyduschiy_trek)).fetchSemanticsNode().rect()
        val next = compose.onNodeWithContentDescription(app.getString(R.string.cd_sleduyuschiy_trek)).fetchSemanticsNode().rect()
        val like = compose.onNodeWithContentDescription(app.getString(R.string.cd_nravitsya)).fetchSemanticsNode().rect()
        val radioDock = compose.onNodeWithText(app.getString(R.string.car_source_radio)).fetchSemanticsNode().rect()
        compose.onNodeWithContentDescription(app.getString(R.string.search_title)).fetchSemanticsNode()

        assertTrue("70/30 split cover should stay large (~260 dp >= 220 dp), got ${cover.width}", cover.width >= 220f)
        assertTrue("70/30 split keeps controls in 1 row: playY=${play.center.y} likeY=${like.center.y}", abs(play.center.y - like.center.y) < 16f)
        assertTrue("Prev and Play must not overlap: prevRight=${prev.right} playLeft=${play.left}", play.left >= prev.right - 2f)
        assertTrue("Play and Next must not overlap: playRight=${play.right} nextLeft=${next.left}", next.left >= play.right - 2f)
        assertTrue("Bottom dock must fit inside 720 dp height: radioBottom=${radioDock.bottom}", radioDock.bottom <= 720f)
    }

    @Test
    @Config(qualifiers = "w1600dp-h420dp-land-mdpi")
    fun carStripShowsDockSearchAndHeaderControlsAndTriggersCallback() {
        val app = RuntimeEnvironment.getApplication()
        var opened = false
        renderCar(landscape = true, underCover = CarUnderCover.QUEUE, onOpenSearch = { opened = true })
        compose.onNodeWithContentDescription(app.getString(R.string.library_settings)).fetchSemanticsNode()
        compose.onNodeWithContentDescription(app.getString(R.string.voice_search)).fetchSemanticsNode()
        compose.onNodeWithContentDescription(app.getString(R.string.car_exit)).assertDoesNotExist()
        compose.onNodeWithContentDescription(app.getString(R.string.interface_menu)).assertIsDisplayed()
        compose.onNodeWithContentDescription(app.getString(R.string.wave_tune_title)).assertIsDisplayed()
        compose.onNodeWithContentDescription(app.getString(R.string.search_title)).performClick()
        assertTrue("Expected Car search button to invoke callback", opened)
    }

    @Test
    @Config(qualifiers = "w1920dp-h720dp-land-mdpi")
    fun layoutChangesMoveDockAndQueueAndKeepMirroredControlsReachable() {
        val app = RuntimeEnvironment.getApplication()
        val mode = mutableStateOf(CarLayout.TWO)
        val bar = mutableStateOf(true)
        val left = mutableStateOf(true)
        renderCar(true, CarUnderCover.QUEUE,
            layout = { mode.value }, sourceBar = { bar.value }, wheelLeft = { left.value })
        fun play() = compose.onNodeWithContentDescription(app.getString(R.string.cd_vosproizvedenie_ili_pauza)).fetchSemanticsNode().rect()
        fun cover() = compose.onNodeWithTag("carCover").assertIsDisplayed().fetchSemanticsNode().rect()
        fun queue() = compose.onNodeWithText(app.getString(R.string.car_queue)).assertIsDisplayed().fetchSemanticsNode().rect()
        fun dock() = compose.onNodeWithTag("carSources").assertIsDisplayed().fetchSemanticsNode().rect()
        assertTrue(queue().top >= cover().bottom)
        assertTrue(play().center.x in dock().left..dock().right)
        for (next in listOf(CarLayout.THREE, CarLayout.AUTO)) {
            compose.runOnIdle { mode.value = next }
            settle()
            assertTrue("Queue and dock must share the middle column for $next: ${queue()} / ${dock()}",
                queue().center.x in dock().left..dock().right)
            assertTrue(dock().left > play().right && dock().right < cover().left)
        }
        compose.runOnIdle { left.value = false; bar.value = false }
        settle()
        compose.onNodeWithTag("carSources").assertDoesNotExist()
        assertTrue(queue().center.x in cover().right..play().left)
        compose.onNodeWithContentDescription(app.getString(R.string.search_title)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.car_queue)).performClick()
        settle()
        compose.onNodeWithContentDescription(app.getString(R.string.cd_zakryt)).assertIsDisplayed()
        compose.runOnIdle { bar.value = true; mode.value = CarLayout.TWO }
        settle()
        compose.onNodeWithContentDescription(app.getString(R.string.cd_zakryt)).assertIsDisplayed()
        assertTrue(play().center.x in dock().left..dock().right)
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-mdpi")
    fun startingAnEmptyCarScreenAndRestoringTheSessionNeverStartsPlaybackOnItsOwn() {
        val app = RuntimeEnvironment.getApplication()
        val ready = mutableStateOf(false)
        var waveStarts = 0
        renderCar(true, CarUnderCover.QUEUE,
            permanent = true, track = { null }, restored = { ready.value }, onPlayWave = { waveStarts++ })
        assertEquals(0, waveStarts)
        compose.runOnIdle { ready.value = true }
        settle()
        assertEquals(0, waveStarts)
        compose.onNodeWithContentDescription(app.getString(R.string.cd_vosproizvedenie_ili_pauza)).performClick()
        assertEquals(1, waveStarts)
    }

    @Test
    @Config(qualifiers = "w600dp-h1200dp-port-mdpi")
    fun hiddenSourcesAndLongDateKeepTheStandingMenuAndWaveButtonsUsable() {
        val app = RuntimeEnvironment.getApplication()
        val monday = java.util.Calendar.getInstance().apply {
            set(2026, java.util.Calendar.SEPTEMBER, 28, 12, 45, 0)
        }.timeInMillis
        renderCar(false, CarUnderCover.QUEUE,
            scale = 1.5f, sourceBar = { false }, clock = { monday }
        )
        compose.onNodeWithText("12:45").assertIsDisplayed()
        compose.onNodeWithText("28 СЕНТЯБРЯ", substring = true).assertIsDisplayed()
        for (res in listOf(R.string.library_settings, R.string.voice_search, R.string.search_title,
            R.string.wave_tune_title, R.string.interface_menu)) {
            val label = app.getString(res)
            val bounds = compose.onNodeWithContentDescription(label).assertIsDisplayed().fetchSemanticsNode().rect()
            assertTrue("$label was squeezed to $bounds by the date", bounds.width >= 48f && bounds.height >= 48f)
        }
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-mdpi")
    fun permanentCarExitNeedsConfirmationAndHiddenDockMovesSearchToHeader() {
        var exited = 0
        var opened = 0
        renderCar(true, CarUnderCover.NEXT,
            sourceBar = { false }, permanent = true, onOpenSearch = { opened++ },
            onExit = { error("Unexpected temporary exit") }, onExitPermanent = { exited++ })
        compose.onNodeWithTag("carSources").assertDoesNotExist()
        compose.onNodeWithContentDescription("Поиск").assertIsDisplayed().performClick()
        assertEquals(1, opened)
        fun requestExit() {
            compose.onNodeWithContentDescription("Меню").assertIsDisplayed().performClick()
            settle()
            compose.onNodeWithText("Выйти из авто").assertIsDisplayed().performClick()
            settle()
            compose.onNodeWithText("Выйти из авто?").assertIsDisplayed()
        }
        requestExit()
        compose.onNodeWithText("Отмена").performClick()
        settle()
        assertEquals(0, exited)
        requestExit()
        compose.onNodeWithText("Выйти из авто").performClick()
        settle()
        assertEquals(1, exited)
    }
}
