package com.korenskoy.yandexmusic.utils

import android.content.res.Configuration
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt

/** Extra physical-pixel insets configured by the user to avoid OEM car side panels (e.g., Li Auto QUICK_BAR). */
data class ExtraSafeInsetsPx(
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0
) {
    val isZero: Boolean get() = left == 0 && top == 0 && right == 0 && bottom == 0
}

val LocalExtraSafeInsets = compositionLocalOf { ExtraSafeInsetsPx() }
val LocalInterfaceScale = compositionLocalOf { 1f }

/**
 * Clamps manual safe-zone insets so extreme values cannot crush the usable UI area on smaller screens.
 * Pure; unit-tested.
 */
internal fun clampExtraSafeInsetsPx(
    windowWidthPx: Int,
    windowHeightPx: Int,
    leftPx: Int,
    topPx: Int,
    rightPx: Int,
    bottomPx: Int,
    minUsablePx: Int
): ExtraSafeInsetsPx {
    var l = leftPx.coerceAtLeast(0)
    var r = rightPx.coerceAtLeast(0)
    var t = topPx.coerceAtLeast(0)
    var b = bottomPx.coerceAtLeast(0)
    if (windowWidthPx > 0) {
        val sideCap = (windowWidthPx * 0.65f).roundToInt()
        l = l.coerceAtMost(sideCap)
        r = r.coerceAtMost(sideCap)
        val maxHoriz = (windowWidthPx - minUsablePx).coerceAtLeast(0)
        val sumH = l + r
        if (sumH > maxHoriz && sumH > 0) {
            val factor = maxHoriz.toFloat() / sumH
            l = (l * factor).toInt()
            r = (r * factor).toInt()
        }
    }
    if (windowHeightPx > 0) {
        val vertCap = (windowHeightPx * 0.50f).roundToInt()
        t = t.coerceAtMost(vertCap)
        b = b.coerceAtMost(vertCap)
        val maxVert = (windowHeightPx - minUsablePx).coerceAtLeast(0)
        val sumV = t + b
        if (sumV > maxVert && sumV > 0) {
            val factor = maxVert.toFloat() / sumV
            t = (t * factor).toInt()
            b = (b * factor).toInt()
        }
    }
    return ExtraSafeInsetsPx(left = l, top = t, right = r, bottom = b)
}

/** Applies the portion of user-defined [LocalExtraSafeInsets] that exceeds system bars / cutouts (max, not sum). */
@Composable
fun Modifier.extraSafeInsetsPadding(): Modifier {
    val extra = LocalExtraSafeInsets.current
    if (extra.isZero) return this
    val density = LocalDensity.current
    val sys = androidx.compose.foundation.layout.WindowInsets.systemBars
        .union(androidx.compose.foundation.layout.WindowInsets.displayCutout)
    val ltr = androidx.compose.ui.unit.LayoutDirection.Ltr
    val addL = (extra.left - sys.getLeft(density, ltr)).coerceAtLeast(0)
    val addT = (extra.top - sys.getTop(density)).coerceAtLeast(0)
    val addR = (extra.right - sys.getRight(density, ltr)).coerceAtLeast(0)
    val addB = (extra.bottom - sys.getBottom(density)).coerceAtLeast(0)
    if (addL + addT + addR + addB == 0) return this
    return with(density) {
        absolutePadding(
            left = addL.toDp(),
            top = addT.toDp(),
            right = addR.toDp(),
            bottom = addB.toDp()
        )
    }
}

/** Size of the app window in dp (multi-window and foldable aware, unlike Configuration.screenWidthDp). */
data class WindowSizeDp(val widthDp: Int, val heightDp: Int)

/**
 * The size the app really draws in, in pixels, measured at its root (MainActivity); [IntSize.Zero] where there is
 * no such root (a test of one screen). What the system says of the window can be stale: a VW Golf unit (Q8MAX,
 * Android 15) showing the app in its launcher's small standing card reported that card again a second after the
 * app was opened full screen, and every page took the standing layout on the lying screen (1.15, left-hand drive).
 */
val LocalAppWindowSize = compositionLocalOf { IntSize.Zero }

/** The app's window in pixels: as drawn where known, else as the system says. */
@Composable
fun currentWindowSizePx(): IntSize {
    val drawn = LocalAppWindowSize.current
    if (drawn.width > 0 && drawn.height > 0) return drawn
    return LocalWindowInfo.current.containerSize
}

@Composable
fun currentWindowSizeDp(): WindowSizeDp {
    val size = currentWindowSizePx()
    val density = LocalDensity.current.density
    return WindowSizeDp((size.width / density).toInt(), (size.height / density).toInt())
}

/**
 * Lying or standing by the window itself, not by the system's configuration: a head unit that turns a third of the
 * screen into the whole of it does not always send the new configuration, and the car screen stayed in its standing
 * layout on a lying screen (1.14.10, a VW Golf unit). The configuration only before the window has a size.
 */
@Composable
fun isLandscapeWindow(): Boolean {
    val size = currentWindowSizePx()
    return if (size.width > 0 && size.height > 0) size.width > size.height
    else LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
}
