package com.korenskoy.yandexmusic.presentation

import android.app.Application
import android.view.View
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.presentation.hifi.ActionWindow
import com.korenskoy.yandexmusic.presentation.hifi.HiFiMotion
import com.korenskoy.yandexmusic.presentation.hifi.LocalFullscreenMode
import com.korenskoy.yandexmusic.presentation.hifi.LocalHiFiLite
import com.korenskoy.yandexmusic.presentation.main.components.TrackContextMenu
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import com.korenskoy.yandexmusic.utils.LocalInterfaceScale
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w1280dp-h720dp-land-mdpi")
class WindowMotion1178Test {
    private val motion = object : MotionDurationScale {
        override var scaleFactor by mutableFloatStateOf(1f)
    }
    @get:Rule val compose = createComposeRule(effectContext = motion)

    @Test
    fun minimumUsesAShortFadeWithoutScalingAndAQuickerResize() {
        compose.setContent {
            YandexMusicTheme {
                CompositionLocalProvider(LocalHiFiLite provides true) {
                    assertEquals(fadeIn(HiFiMotion.quick()), HiFiMotion.windowEnter())
                    assertEquals(fadeIn(HiFiMotion.quick()), HiFiMotion.scrimEnter())
                    assertTrue(HiFiMotion.windowSize<IntSize>().durationMillis in 1..140)
                }
                CompositionLocalProvider(LocalHiFiLite provides false) {
                    assertEquals(fadeIn(HiFiMotion.standard()) + scaleIn(HiFiMotion.standard(), initialScale = 0.96f), HiFiMotion.windowEnter())
                    assertEquals(fadeIn(HiFiMotion.standard()), HiFiMotion.scrimEnter())
                    assertEquals(220, HiFiMotion.windowSize<IntSize>().durationMillis)
                }
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun systemMotionOffTakesPrecedenceOverFullAndMinimum() {
        motion.scaleFactor = 0f
        compose.setContent {
            YandexMusicTheme {
                listOf(true, false).forEach { lite ->
                    CompositionLocalProvider(LocalHiFiLite provides lite) {
                        assertEquals(EnterTransition.None, HiFiMotion.windowEnter())
                        assertEquals(ExitTransition.None, HiFiMotion.windowExit())
                        assertEquals(EnterTransition.None, HiFiMotion.scrimEnter())
                        assertEquals(ExitTransition.None, HiFiMotion.scrimExit())
                        assertEquals(0, HiFiMotion.windowSize<IntSize>().durationMillis)
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun changingSystemScaleUpdatesTheOpenDialogWithoutResizingIt() {
        var resizeMillis = -1
        compose.setContent {
            YandexMusicTheme(darkTheme = false) {
                ActionWindow("Настройки", "window", {}) {
                    resizeMillis = HiFiMotion.windowSize<IntSize>().durationMillis
                    Box(Modifier.size(80.dp))
                }
            }
        }
        val panel = compose.onNodeWithTag("window").assertIsDisplayed()
        val before = panel.fetchSemanticsNode().boundsInRoot
        compose.runOnIdle {
            assertEquals(220, resizeMillis)
            motion.scaleFactor = 0f
        }
        compose.runOnIdle {
            assertEquals(0, resizeMillis)
            motion.scaleFactor = 1f
        }
        compose.runOnIdle { assertEquals(220, resizeMillis) }
        assertEquals(before, panel.fetchSemanticsNode().boundsInRoot)
    }

    @Test
    fun firstNestedAndLaterIndependentDialogsRetainTheNormalEntrance() {
        var parent by mutableStateOf(true)
        var nested by mutableStateOf(false)
        var later by mutableStateOf(false)
        val ordinary = fadeIn(HiFiMotion.standard()) + scaleIn(HiFiMotion.standard(), initialScale = 0.96f)
        val entrances = mutableMapOf<String, EnterTransition>()
        compose.setContent {
            YandexMusicTheme {
                if (parent) ActionWindow("Родительское", "outer", {}) {
                    entrances["outer"] = HiFiMotion.windowEnter()
                }
                if (nested) ActionWindow("Вложенное", "child", {}) {
                    entrances["child"] = HiFiMotion.windowEnter()
                }
                if (later) ActionWindow("Следующее", "later", {}) {
                    entrances["later"] = HiFiMotion.windowEnter()
                }
            }
        }
        compose.onNodeWithTag("outer").assertIsDisplayed()
        compose.runOnIdle { nested = true }
        compose.onNodeWithTag("child").assertIsDisplayed()
        compose.runOnIdle { parent = false }
        compose.onNodeWithTag("child").assertIsDisplayed()
        compose.runOnIdle { nested = false }
        compose.onNodeWithTag("child").assertDoesNotExist()
        compose.runOnIdle { later = true }
        compose.onNodeWithTag("later").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(mapOf("outer" to ordinary, "child" to ordinary, "later" to ordinary), entrances)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun replacingOneActionDialogWithAnotherKeepsAnOpaqueCardOnTheFirstFrame() {
        var switched by mutableStateOf(false)
        var firstEnter: EnterTransition? = null
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                if (switched) {
                    ActionWindow("Второе окно", "second", {}) {
                        val enter = HiFiMotion.windowEnter()
                        if (firstEnter == null) firstEnter = enter
                        Box(Modifier.size(80.dp).background(Color.Red).testTag("secondMarker"))
                    }
                } else {
                    ActionWindow("Первое окно", "first", {}) {
                        Box(Modifier.size(80.dp).background(Color.Red).testTag("firstMarker"))
                    }
                }
            }
        }
        fun checkMarker(tag: String) {
            val pixels = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
            val color = pixels[pixels.width / 2, pixels.height / 2]
            assertTrue("$tag was transparent or obscured: $color", color.red > 0.96f && color.alpha > 0.96f)
        }
        checkMarker("firstMarker")
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { switched = true }
            repeat(3) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }
            // The new window needs a layout pass before Android can capture its pixels.
            // Verify its first composition separately, before any subsequent recomposition.
            assertEquals(scaleIn(HiFiMotion.standard(), initialScale = 0.96f), firstEnter)
            checkMarker("secondMarker")
        } finally {
            compose.mainClock.autoAdvance = true
        }
        checkMarker("secondMarker")
    }

    @Test
    fun trackPickerUsesAppDensityOnceOnWideDisplay() {
        showPicker()
        val panel = compose.onNodeWithTag("track_menu_window").assertIsDisplayed()
        assertEquals(460f * 0.92f * 1.25f, panel.fetchSemanticsNode().boundsInRoot.width, 1f)
    }

    @Test
    @Config(sdk = [28])
    @Suppress("DEPRECATION")
    fun scaledTrackPickerFollowsSystemBarsAndThemeOnTheSameWindow() {
        var fullscreen by mutableStateOf(true)
        var dark by mutableStateOf(false)
        showPicker(fullscreen = { fullscreen }, darkTheme = { dark })
        val panel = compose.onNodeWithTag("track_menu_window").assertIsDisplayed()
        val window = compose.runOnIdle { requireNotNull(requireNotNull(ShadowDialog.getLatestDialog()).window) }
        val hide = View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        val light = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        compose.runOnIdle {
            assertEquals(hide or light, window.decorView.systemUiVisibility and (hide or light))
            fullscreen = false
            dark = true
        }
        panel.assertIsDisplayed()
        compose.runOnIdle {
            assertSame(window, requireNotNull(ShadowDialog.getLatestDialog()).window)
            assertEquals(0, window.decorView.systemUiVisibility and (hide or light))
        }
        assertEquals(460f * 0.92f * 1.25f, panel.fetchSemanticsNode().boundsInRoot.width, 1f)
    }

    private fun showPicker(fullscreen: () -> Boolean = { false }, darkTheme: () -> Boolean = { false }) {
        compose.setContent {
            YandexMusicTheme(darkTheme = darkTheme()) {
                CompositionLocalProvider(
                    LocalDensity provides Density(1.25f),
                    LocalInterfaceScale provides 1.25f,
                    LocalFullscreenMode provides fullscreen()
                ) {
                    TrackContextMenu(
                        track = TrackDetailsDto(id = JsonPrimitive("42"), title = "Трек"),
                        inPlaylist = null, playlists = emptyList(), isLiked = false, startWithPlaylists = true,
                        onDismiss = {}, onPlayNext = {}, onToggleLike = {}, onAddTo = {},
                        onCreatePlaylist = {}, onRemoveFromPlaylist = {}
                    )
                }
            }
        }
    }
}
