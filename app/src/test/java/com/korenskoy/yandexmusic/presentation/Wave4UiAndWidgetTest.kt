package com.korenskoy.yandexmusic.presentation

import android.graphics.Bitmap
import android.util.DisplayMetrics
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.domain.model.RepeatMode
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import com.korenskoy.yandexmusic.presentation.car.carLyingShape
import com.korenskoy.yandexmusic.presentation.hifi.HiFiBackdrop
import com.korenskoy.yandexmusic.presentation.hifi.HiFiSegmented
import com.korenskoy.yandexmusic.presentation.hifi.HiFiSlider
import com.korenskoy.yandexmusic.presentation.hifi.HiFiTimeline
import com.korenskoy.yandexmusic.presentation.hifi.LocalHiFiLite
import com.korenskoy.yandexmusic.presentation.hifi.ShrinkToFit
import com.korenskoy.yandexmusic.presentation.main.components.SettingsActions
import com.korenskoy.yandexmusic.presentation.main.components.TastesPage
import com.korenskoy.yandexmusic.presentation.main.components.TastesUiState
import com.korenskoy.yandexmusic.presentation.player.PlayerGesture
import com.korenskoy.yandexmusic.presentation.player.QueueSheet
import com.korenskoy.yandexmusic.presentation.player.QueueSplit
import com.korenskoy.yandexmusic.presentation.player.queueSplitOf
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import com.korenskoy.yandexmusic.utils.AutoScaleReason
import com.korenskoy.yandexmusic.utils.CoverSize
import com.korenskoy.yandexmusic.utils.DisplayScale
import com.korenskoy.yandexmusic.utils.toCoverUrl
import com.korenskoy.yandexmusic.widget.WidgetArtCache
import com.korenskoy.yandexmusic.widget.WidgetPresence
import com.korenskoy.yandexmusic.widget.calculateWidgetBitmapMaxSidePx
import com.korenskoy.yandexmusic.widget.fitWidgetBitmap
import com.korenskoy.yandexmusic.widget.playerSpec
import com.korenskoy.yandexmusic.widget.shouldRunProgressTicker
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class Wave4UiAndWidgetTest {

    @get:Rule
    val rule = createComposeRule()

    private fun track(id: String, title: String = "Track $id", explicit: Boolean = false) = TrackDetailsDto(
        id = JsonPrimitive(id),
        title = title,
        durationMs = 180_000L,
        contentWarning = if (explicit) "explicit" else null
    )

    @Test
    fun displayScaleGuardsZeroAndUsesRealScreenSizeInSplit() {
        assertEquals(SettingsRepository.DEFAULT_UI_SCALE, DisplayScale.largestFitting(0, 0, 0), 0.001f)
        assertEquals(SettingsRepository.DEFAULT_UI_SCALE, DisplayScale.largestFitting(-10, 720, 160), 0.001f)
        assertFalse(DisplayScale.plausible(reportedDpi = 300, diagonalIn = 2.3f))
        assertTrue(DisplayScale.plausible(reportedDpi = 300, diagonalIn = 5.5f))

        // 1920x720 10" head unit in 960x720 split: DisplayMetrics shrinks to 960x720 on API 30+,
        // passing the real 1920x720 display keeps the scale instead of dropping to IMPLAUSIBLE.
        val shrunkMetrics = DisplayMetrics().apply {
            widthPixels = 960
            heightPixels = 720
            densityDpi = 160
            xdpi = 200f
            ydpi = 200f
        }
        val wrong = DisplayScale.analyze(shrunkMetrics, 960, 720)
        assertEquals(AutoScaleReason.IMPLAUSIBLE, wrong.reason)

        val fixed = DisplayScale.analyze(shrunkMetrics, 1920, 720, 960, 720)
        assertEquals(AutoScaleReason.SCALED, fixed.reason)
        assertEquals(1.25f, fixed.autoScale, 0.001f)
        assertTrue(fixed.isSubWindow)
    }

    @Test
    fun coverUrlHelperHandlesHttpsTemplateSchemelessAndLegacyResource() {
        assertEquals(
            "https://avatars.yandex.net/get-music-content/1/200x200",
            "https://avatars.yandex.net/get-music-content/1/%%".toCoverUrl(CoverSize.Small)
        )
        assertEquals(
            "https://avatars.yandex.net/get-music-content/1/200x200",
            "avatars.yandex.net/get-music-content/1/200x200".toCoverUrl(CoverSize.Small)
        )
        val res = "android.resource://com.korenskoy.yandexmusic/drawable/ic_test".toCoverUrl(CoverSize.Small)
        assertNotNull(res)
        assertTrue(res!!.startsWith("android.resource://"))
        assertEquals(res, res.toCoverUrl(CoverSize.Small))
    }

    @Test
    fun queueSplitUsesCurrentIndexRepeatModeAndSkipFilter() {
        val q = listOf(track("a"), track("b"), track("a", title = "Second A"), track("c", explicit = true))
        val fromSecondA = queueSplitOf(
            queue = q,
            currentId = "a",
            currentIndex = 2,
            source = PlaylistSource.LIBRARY,
            repeatMode = RepeatMode.ALL,
            passOver = { it.isExplicit }
        )
        assertEquals("Second A", fromSecondA.current?.title)
        assertEquals(listOf("a", "b"), fromSecondA.next.map { it.idString })

        val offLast = queueSplitOf(
            queue = q,
            currentId = "c",
            currentIndex = 3,
            source = PlaylistSource.LIBRARY,
            repeatMode = RepeatMode.OFF
        )
        assertTrue(offLast.next.isEmpty())
    }

    @Test
    fun playerGestureVelocitySupportsDensityIndependentThreshold() {
        assertTrue(PlayerGesture.shouldClose(10f, 1000f, velocity = 700f, closeVelocityPx = 600f))
        assertFalse(PlayerGesture.shouldClose(10f, 1000f, velocity = 500f, closeVelocityPx = 600f))
    }

    @Test
    fun carLyingShapeUsesUsableAspectWhenKnown() {
        assertTrue(carLyingShape(windowLying = false, usableWidth = 580.dp, usableHeight = 464.dp))
        assertFalse(carLyingShape(windowLying = true, usableWidth = 400.dp, usableHeight = 500.dp))
        assertTrue(carLyingShape(windowLying = true, usableWidth = 0.dp, usableHeight = 0.dp))
        assertFalse(carLyingShape(windowLying = false, usableWidth = 0.dp, usableHeight = 0.dp))
    }

    @Test
    fun widgetBitmapBudgetFitCachePresenceAndNarrowSpec() {
        val huSide = calculateWidgetBitmapMaxSidePx(800, 480, sdkInt = 28, distinctImages = 2)
        val phoneSide = calculateWidgetBitmapMaxSidePx(1080, 2400, sdkInt = 35, distinctImages = 2)
        assertTrue(huSide in 96..240)
        assertTrue(phoneSide in 96..300)
        assertTrue(phoneSide * phoneSide * 2L <= 400_000L)

        val big = Bitmap.createBitmap(1000, 1000, Bitmap.Config.ARGB_8888)
        big.setHasAlpha(false)
        val fitted = fitWidgetBitmap(big, 300, preferRgb565 = true)
        assertEquals(300, fitted.width)
        assertEquals(300, fitted.height)
        assertEquals(Bitmap.Config.RGB_565, fitted.config)
        big.recycle()
        fitted.recycle()

        WidgetArtCache.clear()
        WidgetArtCache.put("miss_id", null to null)
        assertTrue(WidgetArtCache.isRecentMiss("miss_id"))
        assertNull(WidgetArtCache.get("miss_id"))
        WidgetArtCache.clear()
        assertFalse(WidgetArtCache.isRecentMiss("miss_id"))

        val coverOnly = WidgetPresence(hasLine = false, hasPlayer = false, hasCover = true)
        assertTrue(coverOnly.hasAny)
        assertFalse(coverOnly.hasProgress)
        assertFalse(shouldRunProgressTicker(true, true, false, isRadio = false, hasProgressWidget = coverOnly.hasProgress))

        val spec = playerSpec(220f, 260f, fontScale = 1f, canReact = true, isRadio = false)
        val innerW = 220f - 2f * spec.pad
        val headerLikeW = if (spec.headerLike) 46f else 0f
        val titleW = innerW - spec.cover - 14f - headerLikeW
        assertTrue("Expected title budget >= 72dp, got $titleW (cover=${spec.cover})", titleW >= 71.9f)
    }

    @Test
    fun zeroSizeDegenerateControlsAndDuplicateQueueDoNotCrash() {
        val dup = listOf(track("1"), track("1"), track("2"))
        var openedTastes = 0
        rule.setContent {
            YandexMusicTheme {
                CompositionLocalProvider(LocalHiFiLite provides true) {
                    Column {
                        Box(Modifier.size(0.dp)) { HiFiBackdrop(coverUrl = null) }
                        Box(Modifier.size(0.dp)) { HiFiTimeline({ 0L }, 1000L, true, {}) }
                        Box(Modifier.size(8.dp, 20.dp)) { HiFiTimeline({ 500L }, 1000L, false, {}) }
                        HiFiSlider(value = 1f, onValueChange = {}, valueRange = 1f..1f)
                        HiFiSegmented(options = emptyList(), selectedIndex = 0, onSelect = {})
                        Box(Modifier.size(2.dp, 20.dp)) { HiFiSegmented(options = listOf("A", "B"), selectedIndex = 0, onSelect = {}) }
                        Row(Modifier.horizontalScroll(rememberScrollState())) {
                            ShrinkToFit {}
                            ShrinkToFit {
                                Text("One")
                                Text("Two")
                            }
                        }
                        QueueSheet(
                            visible = true,
                            split = QueueSplit(dup[0], dup),
                            isPlaying = true,
                            sourceLabel = "",
                            isFetchingMore = false,
                            fullHeight = false,
                            onDismiss = {},
                            onTrackSelect = {},
                            onRemove = {},
                            onMove = { _, _ -> },
                            onLoadMore = {}
                        )
                        TastesPage(
                            tastes = TastesUiState(loaded = false, loading = false, error = true, genres = listOf(com.korenskoy.yandexmusic.presentation.main.components.GenreItem("rock", "Рок"))),
                            actions = SettingsActions(onOpenTastes = { openedTastes++ }),
                            onSaved = {}
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
        assertEquals(1, openedTastes)
        rule.onNodeWithText("Сохранить", substring = true, ignoreCase = true).assertIsNotEnabled()
    }
}
