package com.korenskoy.yandexmusic.widget

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.LocalSize
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import com.korenskoy.yandexmusic.DeviceMatrixFiles
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Renders every widget size and state through [GlanceRemoteViews] and [android.widget.RemoteViews.apply]
 * to verify real pixel bounds, non-overlapping buttons, readable titles, visual harmony and Roborazzi snapshots.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28, 35], qualifiers = "w600dp-h600dp-mdpi", application = Application::class)
class WidgetRenderAuditTest {

    private data class Profile(val kind: String, val w: Int, val h: Int)
    private data class LeafBox(val view: View, val left: Int, val top: Int, val right: Int, val bottom: Int)

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val snapshotActivity: ComponentActivity? by lazy {
        if (android.os.Build.VERSION.SDK_INT == 35) {
            Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        } else {
            null
        }
    }

    private fun dummyBitmap(size: Int, color: Int): Bitmap =
        Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { Canvas(it).drawColor(color) }

    private fun playingNow(withCover: Boolean = true, isRadio: Boolean = false, isLight: Boolean = false): WidgetNow {
        val cover = if (withCover) dummyBitmap(64, Color.rgb(156, 44, 62)) else null
        val glow = if (withCover) dummyBitmap(32, Color.rgb(68, 22, 34)) else null
        return WidgetNow(
            title = "Группа крови — очень длинное название",
            artist = if (isRadio) "В эфире" else "Кино",
            isPlaying = true,
            isLiked = true,
            isRadio = isRadio,
            canReact = true,
            progress = if (isRadio) null else 0.42f,
            positionMs = if (isRadio) 0L else 82_000L,
            durationMs = if (isRadio) 0L else 285_000L,
            source = if (isRadio) "РАДИО" else "МОЯ ВОЛНА",
            cover = cover,
            glow = glow,
            isLightTheme = isLight
        )
    }

    private fun emptyNow(isLight: Boolean = false) = WidgetNow(
        title = null, artist = null, isPlaying = false, isLiked = false,
        isRadio = false, canReact = false, progress = null,
        positionMs = 0L, durationMs = 0L, source = null, cover = null, glow = null,
        isLightTheme = isLight
    )

    private fun collectLeaves(root: View, view: View, ox: Int, oy: Int, out: MutableList<LeafBox>) {
        if (view.visibility != View.VISIBLE) return
        val x = ox + view.left
        val y = oy + view.top
        if (view is ViewGroup) {
            if (view.contentDescription != null && view.width > 0 && view.height > 0 && view !== root) {
                out.add(LeafBox(view, x, y, x + view.width, y + view.height))
            }
            for (i in 0 until view.childCount) {
                collectLeaves(root, view.getChildAt(i), x - view.scrollX, y - view.scrollY, out)
            }
        } else if (view.width > 0 && view.height > 0) {
            val meaningful = view is ImageView ||
                (view is TextView && !view.text.isNullOrEmpty()) ||
                view.contentDescription != null
            if (meaningful) {
                out.add(LeafBox(view, x, y, x + view.width, y + view.height))
            }
        }
    }

    private fun intersects(a: LeafBox, b: LeafBox): Boolean {
        val tol = 1
        return a.left + tol < b.right && b.left + tol < a.right &&
            a.top + tol < b.bottom && b.top + tol < a.bottom
    }

    @OptIn(ExperimentalGlanceRemoteViewsApi::class)
    private fun renderAndAudit(
        profile: Profile,
        stateName: String,
        now: WidgetNow,
        expectTitle: Boolean,
        capture: Boolean,
        failures: MutableList<String>,
        renderContext: Context = context
    ) {
        val tag = "${profile.kind}_${profile.w}x${profile.h}_$stateName"
        val dpSize = DpSize(profile.w.dp, profile.h.dp)
        val density = renderContext.resources.displayMetrics.density
        val wPx = (profile.w * density).roundToInt()
        val hPx = (profile.h * density).roundToInt()

        val result = runBlocking {
            GlanceRemoteViews().compose(renderContext, dpSize) {
                CompositionLocalProvider(LocalSize provides dpSize) {
                    when (profile.kind) {
                        "line" -> LineWidget(now)
                        "player" -> PlayerWidgetContent(now)
                        else -> CoverWidgetContent(now)
                    }
                }
            }
        }

        val activity = if (renderContext === context) snapshotActivity else null
        val uiContext = activity ?: renderContext
        val host = FrameLayout(uiContext)
        val applied = result.remoteViews.apply(uiContext, host)
        host.addView(applied)
        activity?.setContentView(host, ViewGroup.LayoutParams(wPx, hPx))
        host.measure(
            MeasureSpec.makeMeasureSpec(wPx, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(hPx, MeasureSpec.EXACTLY)
        )
        host.layout(0, 0, wPx, hPx)

        val leaves = mutableListOf<LeafBox>()
        collectLeaves(host, host, 0, 0, leaves)
        if (leaves.isEmpty()) {
            failures.add("$tag: rendered zero visible leaves")
            return
        }

        val tol = 1
        for (leaf in leaves) {
            if (leaf.left < -tol || leaf.top < -tol || leaf.right > wPx + tol || leaf.bottom > hPx + tol) {
                val desc = leaf.view.contentDescription ?: (leaf.view as? TextView)?.text ?: leaf.view::class.java.simpleName
                failures.add("$tag: leaf [$desc] clipped (${leaf.left},${leaf.top}..${leaf.right},${leaf.bottom}) outside 0..$wPx x 0..$hPx")
            }
        }

        val buttonLabels = setOf(
            "Предыдущий", "Воспроизведение или пауза", "Следующий",
            "Нравится", "Не нравится", "Слушать Мою волну"
        )
        val buttons = leaves.filter { it.view.contentDescription?.toString() in buttonLabels }
        if (profile.kind == "line" && now.hasTrack &&
            buttons.none { it.view.contentDescription?.toString() == "Воспроизведение или пауза" }
        ) {
            failures.add("$tag: play/pause button missing")
        }
        for (i in buttons.indices) {
            for (j in i + 1 until buttons.size) {
                if (intersects(buttons[i], buttons[j])) {
                    failures.add("$tag: buttons overlap [${buttons[i].view.contentDescription}] and [${buttons[j].view.contentDescription}]")
                }
            }
        }

        if (expectTitle) {
            val minTitlePx = (48f * density).roundToInt()
            val expectedText = if (now.hasTrack) now.title else "Моя волна"
            val titleLeaf = leaves.firstOrNull {
                val tv = it.view as? TextView ?: return@firstOrNull false
                expectedText != null && tv.text.toString().startsWith(expectedText.take(6))
            }
            if (titleLeaf == null) {
                failures.add("$tag: expected title TextView [$expectedText] missing")
            } else if ((titleLeaf.right - titleLeaf.left) < minTitlePx) {
                failures.add("$tag: title width ${titleLeaf.right - titleLeaf.left}px < min $minTitlePx px")
            }
        }

        if (profile.kind == "cover" && now.cover != null) {
            val artLeaf = leaves.firstOrNull {
                it.view is ImageView && it.view.contentDescription?.toString() == now.title
            }
            if (artLeaf == null) {
                failures.add("$tag: cover ImageView missing")
            } else {
                val aw = (artLeaf.right - artLeaf.left).coerceAtLeast(1).toFloat()
                val ah = (artLeaf.bottom - artLeaf.top).coerceAtLeast(1).toFloat()
                val ratio = maxOf(aw / ah, ah / aw)
                if (ratio > 1.20f) {
                    val fmt = String.format(Locale.US, "%.2f", ratio)
                    failures.add("$tag: cover artwork cropped aspect=$fmt (${aw.toInt()}x${ah.toInt()}px)")
                }
            }
        }

        auditVisualHarmony(profile, stateName, now, leaves, buttonLabels, wPx, hPx, density, failures)

        if (capture && android.os.Build.VERSION.SDK_INT == 35) {
            host.captureRoboImage("src/test/screenshots/widget_${profile.kind}_${profile.w}x${profile.h}_${stateName}_sdk35.png")
        }
    }

    private fun auditVisualHarmony(
        profile: Profile,
        stateName: String,
        now: WidgetNow,
        leaves: List<LeafBox>,
        buttonLabels: Set<String>,
        wPx: Int,
        hPx: Int,
        density: Float,
        failures: MutableList<String>
    ) {
        if (!now.hasTrack) return
        val tag = "${profile.kind}_${profile.w}x${profile.h}_$stateName"
        val playLeaf = leaves.firstOrNull { it.view.contentDescription?.toString() == "Воспроизведение или пауза" }
        val artLeaf = if (now.cover != null) {
            leaves.firstOrNull { it.view is ImageView && it.view.contentDescription?.toString() == now.title }
        } else {
            null
        }
        val aspect = profile.w.toFloat() / profile.h.toFloat()

        if (playLeaf != null) {
            val playCenter = (playLeaf.left + playLeaf.right) * 0.5f
            if (profile.kind == "player" || (profile.kind == "cover" && aspect <= 1.18f)) {
                val diffDp = abs(playCenter - wPx * 0.5f) / density
                if (diffDp > 6f) {
                    failures.add("$tag: play button off-center by ${"%.1f".format(Locale.US, diffDp)}dp")
                }
            } else if (profile.kind == "cover" && aspect > 1.18f && artLeaf != null) {
                val rightCenter = (artLeaf.right + (wPx - 12f * density)) * 0.5f
                val diffDp = abs(playCenter - rightCenter) / density
                if (diffDp > 10f) {
                    failures.add("$tag: wide cover play button off-center in right pane by ${"%.1f".format(Locale.US, diffDp)}dp")
                }
            }
        }

        if (profile.kind == "line" && playLeaf != null) {
            val playHDp = (playLeaf.bottom - playLeaf.top) / density
            val maxPlayDp = minOf(52f, minOf(profile.h.toFloat(), 96f) * 0.76f)
            if (playHDp > maxPlayDp + 1f) {
                failures.add("$tag: line play button oversized ${"%.1f".format(Locale.US, playHDp)}dp > ${"%.1f".format(Locale.US, maxPlayDp)}dp")
            }
            if (profile.w >= 300) {
                val titleLeaf = leaves.firstOrNull {
                    it.view is TextView && it.view.text.toString().startsWith(now.title.orEmpty().take(6))
                }
                val titleW = ((titleLeaf?.right ?: 0) - (titleLeaf?.left ?: 0)) / density
                if (titleW < profile.w * 0.28f) {
                    failures.add("$tag: line title width ${"%.1f".format(Locale.US, titleW)}dp < 28% of ${profile.w}dp")
                }
            }
            if (profile.w >= 420 && now.canReact && leaves.none { it.view.contentDescription?.toString() == "Нравится" }) {
                failures.add("$tag: wide line missing heart button")
            }
            if (leaves.none { it.view.contentDescription?.toString() == "Следующий" }) {
                failures.add("$tag: line missing next button (check Glance 10-child Row limit)")
            }
        }

        if (profile.kind == "player" && now.cover != null) {
            if (profile.w >= 260 && profile.h >= 145 && artLeaf == null) {
                failures.add("$tag: player missing cover artwork at ${profile.w}x${profile.h}")
            }
            if (profile.h >= 220 && artLeaf != null) {
                val artDp = (artLeaf.bottom - artLeaf.top) / density
                val minArtDp = minOf(profile.h * 0.50f, profile.w * 0.40f)
                if (artDp < minArtDp) {
                    failures.add("$tag: large player cover too small ${"%.1f".format(Locale.US, artDp)}dp < ${"%.1f".format(Locale.US, minArtDp)}dp")
                }
            }
        }

        if (profile.kind == "cover" && now.cover != null && aspect < 0.85f && artLeaf != null) {
            val artWDp = (artLeaf.right - artLeaf.left) / density
            if (artWDp < profile.w * 0.68f) {
                failures.add("$tag: tall cover artwork too narrow ${"%.1f".format(Locale.US, artWDp)}dp < 68% of ${profile.w}dp")
            }
        }

        val isFramedCard = profile.kind == "player" || (profile.kind == "cover" && (aspect < 0.85f || aspect > 1.18f))
        if (isFramedCard && now.cover != null) {
            val fg = leaves.filter { leaf ->
                val isBtn = leaf.view.contentDescription?.toString() in buttonLabels
                val isText = leaf.view is TextView && !leaf.view.text.isNullOrEmpty()
                val isArt = leaf.view is ImageView && leaf.view.contentDescription?.toString() == now.title
                val hLeaf = leaf.bottom - leaf.top
                val wLeaf = leaf.right - leaf.left
                val isProgress = leaf.view is ImageView && leaf.view.contentDescription == null &&
                    hLeaf <= (10f * density).roundToInt() && wLeaf >= (40f * density).roundToInt()
                isBtn || isText || isArt || isProgress
            }
            val bands = mergeVerticalBands(fg)
            if (bands.isNotEmpty()) {
                val topMarginDp = bands.first().first / density
                val bottomMarginDp = (hPx - bands.last().second) / density
                val fillRatio = (bands.last().second - bands.first().first).toFloat() / hPx.toFloat()
                if (fillRatio < 0.72f) {
                    failures.add("$tag: low vertical fill ${"%.2f".format(Locale.US, fillRatio)} < 0.72")
                }
                if (topMarginDp > maxOf(24f, profile.h * 0.09f)) {
                    failures.add("$tag: excessive top margin ${"%.1f".format(Locale.US, topMarginDp)}dp")
                }
                if (abs(topMarginDp - bottomMarginDp) > 10f) {
                    failures.add("$tag: unbalanced vertical margins top=${"%.1f".format(Locale.US, topMarginDp)}dp bottom=${"%.1f".format(Locale.US, bottomMarginDp)}dp")
                }
                var maxGapDp = 0f
                for (i in 0 until bands.size - 1) {
                    val gapDp = (bands[i + 1].first - bands[i].second) / density
                    if (gapDp > maxGapDp) maxGapDp = gapDp
                }
                val allowedGapDp = maxOf(18f, profile.h * 0.065f)
                if (maxGapDp > allowedGapDp) {
                    failures.add("$tag: dead vertical gap ${"%.1f".format(Locale.US, maxGapDp)}dp > ${"%.1f".format(Locale.US, allowedGapDp)}dp")
                }
            }
        }
    }

    private fun mergeVerticalBands(leaves: List<LeafBox>): List<Pair<Int, Int>> {
        if (leaves.isEmpty()) return emptyList()
        val sorted = leaves.sortedBy { it.top }
        val bands = mutableListOf<Pair<Int, Int>>()
        var curTop = sorted[0].top
        var curBottom = sorted[0].bottom
        for (i in 1 until sorted.size) {
            val item = sorted[i]
            if (item.top <= curBottom + 2) {
                if (item.bottom > curBottom) curBottom = item.bottom
            } else {
                bands.add(curTop to curBottom)
                curTop = item.top
                curBottom = item.bottom
            }
        }
        bands.add(curTop to curBottom)
        return bands
    }

    private fun loadWidgetProfiles(): List<Profile> {
        val jsonFile = DeviceMatrixFiles.findDevicesJson()
        // A missing file is normal in CI. A partial or malformed local file must fail.
        val expected = fallbackGrids()
        val actual = if (jsonFile == null) expected else {
            val root = JSONObject(jsonFile.readText(Charsets.UTF_8))
            val grids = root.getJSONArray("widget_grids")
            check(grids.length() == root.getJSONObject("summary_stats").getInt("widget_grids"))
            val ids = mutableSetOf<String>()
            List(grids.length()) { index ->
                val grid = grids.getJSONObject(index)
                val id = grid.getString("id")
                check(id.isNotBlank() && ids.add(id)) { "Empty or duplicate grid ID $id at index $index" }
                listOf("line", "player", "cover").flatMap { kind ->
                    val pair = grid.getJSONArray(kind)
                    check(pair.length() == 2) { "$id: invalid $kind size" }
                    List(2) { axis ->
                        val dp = pair.get(axis)
                        check(dp is Int && dp > 0) { "$id: invalid $kind dimension $dp" }
                        dp
                    }
                }
            }
        }
        check(actual == expected && actual.size >= 84 && actual.distinct().size == actual.size) {
            "Widget grid sizes or order differ from CI, or a duplicate grid was found in $jsonFile"
        }
        return buildSet {
            for (g in actual) {
                add(Profile("line", g[0], g[1]))
                add(Profile("player", g[2], g[3]))
                add(Profile("cover", g[4], g[5]))
            }
            // Compact 4x2 Issue #44 regression profiles.
            add(Profile("player", 320, 88))
            add(Profile("player", 320, 110))
        }.toList()
    }

    private fun fallbackGrids(): List<List<Int>> {
        val grids = listOf(
            intArrayOf(472, 157, 472, 353, 216, 353),
            intArrayOf(540, 120, 540, 250, 260, 250),
            intArrayOf(340, 88, 340, 184, 172, 228),
            intArrayOf(320, 72, 320, 160, 160, 160),
            intArrayOf(360, 90, 360, 190, 180, 190),
            intArrayOf(520, 112, 520, 240, 250, 240),
            intArrayOf(250, 64, 250, 110, 110, 110),
            intArrayOf(320, 72, 320, 150, 150, 150),
            intArrayOf(420, 96, 420, 200, 200, 200),
            intArrayOf(460, 96, 460, 190, 220, 190),
            intArrayOf(340, 64, 340, 170, 340, 170),
            intArrayOf(180, 60, 180, 110, 180, 320),
            intArrayOf(540, 112, 540, 240, 240, 240),
            intArrayOf(320, 76, 320, 160, 160, 160),
            intArrayOf(520, 96, 520, 200, 220, 200),
            intArrayOf(360, 64, 360, 150, 150, 150),
            intArrayOf(480, 104, 480, 220, 220, 220),
            intArrayOf(300, 72, 300, 160, 160, 160),
            intArrayOf(296, 68, 296, 148, 144, 148),
            intArrayOf(384, 92, 384, 196, 192, 196),
            intArrayOf(280, 68, 280, 144, 136, 144),
            intArrayOf(580, 124, 580, 268, 268, 268),
            intArrayOf(500, 112, 500, 232, 232, 232),
            intArrayOf(420, 96, 420, 208, 200, 208),
            intArrayOf(250, 40, 250, 110, 110, 110),
            intArrayOf(280, 44, 280, 144, 136, 144),
            intArrayOf(320, 48, 320, 150, 150, 150),
            intArrayOf(320, 56, 320, 160, 160, 160),
            intArrayOf(360, 48, 360, 150, 150, 150),
            intArrayOf(180, 47, 250, 144, 150, 150),
            intArrayOf(180, 53, 250, 145, 151, 151),
            intArrayOf(180, 57, 250, 146, 152, 152),
            intArrayOf(180, 58, 250, 169, 153, 153),
            intArrayOf(180, 59, 250, 170, 154, 154),
            intArrayOf(220, 47, 250, 144, 155, 155),
            intArrayOf(220, 53, 250, 145, 156, 156),
            intArrayOf(220, 57, 250, 146, 157, 157),
            intArrayOf(220, 58, 250, 169, 158, 158),
            intArrayOf(220, 59, 250, 170, 159, 159),
            intArrayOf(249, 47, 250, 144, 160, 160),
            intArrayOf(249, 53, 250, 145, 161, 161),
            intArrayOf(249, 57, 250, 146, 162, 162),
            intArrayOf(249, 58, 250, 169, 163, 163),
            intArrayOf(249, 59, 250, 170, 164, 164),
            intArrayOf(250, 47, 250, 144, 165, 165),
            intArrayOf(250, 53, 250, 145, 166, 166),
            intArrayOf(250, 57, 250, 146, 167, 167),
            intArrayOf(250, 58, 250, 169, 168, 168),
            intArrayOf(250, 59, 250, 170, 169, 169),
            intArrayOf(259, 47, 259, 144, 170, 170),
            intArrayOf(259, 53, 259, 145, 171, 171),
            intArrayOf(259, 57, 259, 146, 172, 172),
            intArrayOf(259, 58, 259, 169, 173, 173),
            intArrayOf(259, 59, 259, 170, 174, 174),
            intArrayOf(260, 47, 260, 144, 175, 175),
            intArrayOf(260, 53, 260, 145, 176, 176),
            intArrayOf(260, 57, 260, 146, 177, 177),
            intArrayOf(260, 58, 260, 169, 178, 178),
            intArrayOf(260, 59, 260, 170, 179, 179),
            intArrayOf(280, 47, 280, 144, 180, 180),
            intArrayOf(280, 53, 280, 145, 181, 181),
            intArrayOf(280, 57, 280, 146, 182, 182),
            intArrayOf(280, 58, 280, 169, 183, 183),
            intArrayOf(280, 59, 280, 170, 184, 184),
            intArrayOf(300, 47, 300, 144, 185, 185),
            intArrayOf(300, 53, 300, 145, 186, 186),
            intArrayOf(300, 57, 300, 146, 187, 187),
            intArrayOf(300, 58, 300, 169, 188, 188),
            intArrayOf(300, 59, 300, 170, 189, 189),
            intArrayOf(320, 47, 320, 144, 190, 190),
            intArrayOf(320, 53, 320, 145, 191, 191),
            intArrayOf(320, 57, 320, 146, 192, 192),
            intArrayOf(320, 58, 320, 169, 193, 193),
            intArrayOf(320, 59, 320, 170, 194, 194),
            intArrayOf(340, 47, 340, 144, 195, 195),
            intArrayOf(340, 53, 340, 145, 196, 196),
            intArrayOf(340, 57, 340, 146, 197, 197),
            intArrayOf(340, 58, 340, 169, 198, 198),
            intArrayOf(340, 59, 340, 170, 199, 199),
            intArrayOf(420, 47, 420, 144, 200, 200),
            intArrayOf(420, 53, 420, 145, 201, 201),
            intArrayOf(420, 57, 420, 146, 202, 202),
            intArrayOf(420, 58, 420, 169, 203, 203),
            intArrayOf(420, 59, 420, 170, 204, 204)
        )
        return grids.map { it.toList() }
    }

    @Test
    fun compactLineTransitionSurvivesFontAndDensityChanges() {
        val failures = mutableListOf<String>()
        val now = playingNow()
        for (dpi in listOf(160, 420)) for (font in listOf(1f, 1.3f, 2f)) {
            val config = Configuration(context.resources.configuration).apply {
                densityDpi = dpi
                fontScale = font
            }
            val hostContext = context.createConfigurationContext(config)
            check(hostContext.resources.displayMetrics.densityDpi == dpi)
            check(hostContext.resources.configuration.fontScale == font)
            for (width in listOf(180, 250, 320)) for (height in 57..59) {
                renderAndAudit(
                    Profile("line", width, height), "dpi${dpi}_font$font", now,
                    expectTitle = true, capture = false, failures = failures, renderContext = hostContext
                )
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun allWidgetsFitWithoutClippingOrOverlap() {
        val profiles = loadWidgetProfiles()
        val captureTargets = setOf(
            Profile("line", 472, 157),
            Profile("line", 540, 120),
            Profile("line", 320, 72),
            Profile("line", 250, 64),
            Profile("line", 180, 60),
            Profile("line", 250, 40),
            Profile("line", 280, 44),
            Profile("line", 320, 48),
            Profile("line", 320, 56),
            Profile("line", 360, 48),
            Profile("player", 472, 353),
            Profile("player", 540, 250),
            Profile("player", 320, 160),
            Profile("player", 320, 110),
            Profile("player", 320, 88),
            Profile("player", 250, 110),
            Profile("player", 180, 110),
            Profile("cover", 216, 353),
            Profile("cover", 260, 250),
            Profile("cover", 172, 228),
            Profile("cover", 340, 170),
            Profile("cover", 180, 320),
            Profile("cover", 160, 160),
            Profile("cover", 150, 150),
            Profile("cover", 110, 110)
        )
        val lightCaptureTargets = setOf(
            Profile("line", 250, 40),
            Profile("line", 320, 48),
            Profile("line", 320, 72),
            Profile("line", 472, 157),
            Profile("player", 320, 160),
            Profile("player", 320, 110),
            Profile("player", 472, 353),
            Profile("cover", 160, 160),
            Profile("cover", 216, 353),
            Profile("cover", 340, 170)
        )
        val states = listOf(
            Triple("playing", playingNow(withCover = true, isRadio = false, isLight = false), true),
            Triple("radio", playingNow(withCover = true, isRadio = true, isLight = false), false),
            Triple("nothing", emptyNow(isLight = false), false),
            Triple("nocover", playingNow(withCover = false, isRadio = false, isLight = false), false),
            Triple("playing_light", playingNow(withCover = true, isRadio = false, isLight = true), true),
            Triple("radio_light", playingNow(withCover = true, isRadio = true, isLight = true), false),
            Triple("nothing_light", emptyNow(isLight = true), false),
            Triple("nocover_light", playingNow(withCover = false, isRadio = false, isLight = true), false)
        )

        val failures = mutableListOf<String>()
        for (p in profiles) {
            for ((stateName, now, doCapture) in states) {
                val expectTitle = when (p.kind) {
                    "line" -> p.w >= 220 && now.hasTrack
                    "player" -> true
                    else -> p.w >= 160 && p.h >= 160
                }
                val captureWave = (stateName == "nothing" || stateName == "nothing_light") &&
                    (p == Profile("player", 472, 353) || p == Profile("line", 250, 40))
                val targetSet = if (now.isLightTheme) lightCaptureTargets else captureTargets
                val capture = (doCapture || captureWave) && p in targetSet &&
                    !(stateName == "playing_light" && p !in lightCaptureTargets)
                renderAndAudit(p, stateName, now, expectTitle, capture, failures)
            }
        }
        assertTrue("Widget audit failures (${failures.size}):\n${failures.joinToString("\n")}", failures.isEmpty())
    }
}
