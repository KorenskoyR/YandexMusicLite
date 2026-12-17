package com.korenskoy.yandexmusic.presentation.hifi

import java.util.Locale
import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import com.korenskoy.yandexmusic.R
import kotlinx.coroutines.launch
import kotlin.math.abs

/** Timeline arithmetic shared by the player and the car screen. Pure; unit-tested. */
object TimelineMath {
    /** Played part 0..1; 0 for an unknown duration. */
    fun fraction(positionMs: Long, durationMs: Long): Float =
        if (durationMs <= 0L) 0f else (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)

    /** The finger at [x] on a track [width] wide → fraction 0..1. */
    fun fractionAt(x: Float, width: Float): Float = if (width <= 0f) 0f else (x / width).coerceIn(0f, 1f)

    /** Where the track is sought to when the finger is lifted at [fraction]. */
    fun seekPosition(fraction: Float, durationMs: Long): Long =
        if (durationMs <= 0L) 0L else (fraction.coerceIn(0f, 1f) * durationMs).toLong()

    /** A change of the position larger than this is a jump (new track, seek), not playback. */
    const val JUMP = 0.03f

    /** "1:22" — minutes without a leading zero, as on the player. */
    fun clock(ms: Long): String {
        val total = (ms / 1000L).coerceAtLeast(0L)
        val hours = total / 3600
        val minutes = (total % 3600) / 60
        val seconds = total % 60
        return if (hours > 0) String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
        else String.format(Locale.ROOT, "%d:%02d", minutes, seconds)
    }

    /** The two labels under the player timeline: elapsed and "−remaining". */
    fun readout(positionMs: Long, durationMs: Long): Pair<String, String> {
        val pos = positionMs.coerceIn(0L, durationMs.coerceAtLeast(0L))
        return clock(pos) to "−" + clock((durationMs - pos).coerceAtLeast(0L))
    }
}

/**
 * The Hi-Fi timeline. At rest a thin recessed groove with a white played part (a highlight runs along
 * it while music plays) and a small metal bead; under the finger the groove thickens and the bead grows
 * on a spring, the track is sought where the finger is lifted. A new track or a seek glides instead of
 * jumping. Everything is read and drawn in the draw phase: nothing recomposes while it moves.
 * Sizes are in "units" ([unit] each): 48 tall, groove 6→12, bead 18→32 — the car scales them up.
 * [onScrub] gets the finger position while it is down and null when it is lifted.
 */
@Composable
fun HiFiTimeline(
    progress: () -> Long,
    durationMs: Long,
    isPlaying: Boolean,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
    unit: Dp = 1.dp,
    height: Float = 48f,
    onScrub: (Float?) -> Unit = {}
) {
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val lite = LocalHiFiLite.current
    val latestProgress by rememberUpdatedState(progress)
    val duration by rememberUpdatedState(durationMs)
    val seek by rememberUpdatedState(onSeek)
    val scrub by rememberUpdatedState(onScrub)
    fun u(v: Float): Dp = unit * v

    var touching by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }
    var pendingSeek by remember { mutableStateOf<Float?>(null) }
    var pendingSeekUntilMs by remember { androidx.compose.runtime.mutableLongStateOf(0L) }
    var glideJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    LaunchedEffect(durationMs) {
        pendingSeek = null
        pendingSeekUntilMs = 0L
    }
    // A jump (new track, seek) glides: the offset from the old position springs back to 0
    val glide = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        var last = TimelineMath.fraction(latestProgress(), duration)
        snapshotFlow { TimelineMath.fraction(latestProgress(), duration) }.collect { now ->
            val pending = pendingSeek
            if (pending != null) {
                val expired = android.os.SystemClock.elapsedRealtime() >= pendingSeekUntilMs
                if (abs(now - pending) <= 0.02f || expired) {
                    pendingSeek = null
                    last = now
                }
                return@collect
            }
            val jump = last - now
            last = now
            if (!touching && abs(jump) > TimelineMath.JUMP) {
                glideJob?.cancel()
                glideJob = launch {
                    glide.snapTo((glide.value + jump).coerceIn(-1f, 1f))
                    glide.animateTo(0f, spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessLow))
                }
            }
        }
    }

    val groove by animateFloatAsState(if (touching) 12f else 6f, spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMediumLow), label = "tl_groove")
    val bead by animateFloatAsState(if (touching) 32f else 18f, spring(dampingRatio = 0.6f, stiffness = Spring.StiffnessMediumLow), label = "tl_bead")
    // The running highlight: only while music plays and effects are on
    val sheen: State<Float>? = if (isPlaying && !lite) {
        rememberInfiniteTransition(label = "tl_sheen").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(2800, easing = LinearEasing), RepeatMode.Restart),
            label = "tl_sheen_phase"
        )
    } else null

    val shown = {
        when {
            touching -> dragFraction
            pendingSeek != null && android.os.SystemClock.elapsedRealtime() < pendingSeekUntilMs -> pendingSeek!!
            else -> (TimelineMath.fraction(latestProgress(), duration) + glide.value).coerceIn(0f, 1f)
        }
    }
    val percent by remember { derivedStateOf { (shown() * 100).toInt() } }
    val description = stringResource(R.string.car_timeline)

    val palette = HiFi.palette
    val boxDescription = description
    val isDark = palette.isDark
    Box(
        modifier
            .fillMaxWidth()
            .height(u(height))
            .semantics {
                contentDescription = boxDescription
                progressBarRangeInfo = ProgressBarRangeInfo(percent / 100f, 0f..1f)
                setProgress { target ->
                    seek(TimelineMath.seekPosition(target, duration))
                    true
                }
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    if (duration <= 0L) return@awaitEachGesture
                    glideJob?.cancel()
                    scope.launch { glide.snapTo(0f) }
                    touching = true
                    dragFraction = TimelineMath.fractionAt(down.position.x, size.width.toFloat())
                    scrub(dragFraction)
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    var lastTick = (dragFraction * 20).toInt()
                    var completed = false
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (change.isConsumed) break
                            change.consume()
                            if (!change.pressed) {
                                completed = true
                                break
                            }
                            dragFraction = TimelineMath.fractionAt(change.position.x, size.width.toFloat())
                            scrub(dragFraction)
                            val tick = (dragFraction * 20).toInt()
                            if (tick != lastTick) {
                                lastTick = tick
                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                        }
                        if (completed) {
                            val target = dragFraction
                            pendingSeek = target
                            pendingSeekUntilMs = android.os.SystemClock.elapsedRealtime() + 800L
                            seek(TimelineMath.seekPosition(target, duration))
                            view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        }
                    } finally {
                        touching = false
                        scrub(null)
                    }
                }
            }
            .drawWithCache {
                if (size.width <= 0f || size.height <= 0f) return@drawWithCache onDrawBehind {}
                val rest = if (isDark) {
                    Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.55f), Color.White.copy(alpha = 0.10f)))
                } else {
                    Brush.verticalGradient(listOf(Color(0xFF11141C).copy(alpha = 0.16f), Color(0xFF11141C).copy(alpha = 0.08f)))
                }
                val restStroke = if (isDark) Color.Black.copy(alpha = 0.55f) else Color(0xFF11141C).copy(alpha = 0.14f)
                val playedFill = if (isDark) {
                    Brush.horizontalGradient(listOf(Color.White.copy(alpha = 0.55f), Color.White))
                } else {
                    Brush.horizontalGradient(listOf(Color(0xFF11131A).copy(alpha = 0.70f), Color(0xFF11131A)))
                }
                val beadCenterCol = if (isDark) listOf(Color(0xFF3A3F4B), palette.anodizedDark) else listOf(Color.White, Color(0xFFCBD2DF))
                val sheenWidth = u(120f).toPx().coerceAtLeast(1f)
                val sheenBrush = Brush.horizontalGradient(
                    listOf(Color.White.copy(alpha = 0f), Color.White.copy(alpha = if (isDark) 0.85f else 0.50f), Color.White.copy(alpha = 0f)),
                    startX = 0f,
                    endX = sheenWidth
                )
                val baseBeadR = u(16f).toPx().coerceAtLeast(1f)
                val beadSweep = Brush.sweepGradient(palette.metalSweep, center = Offset.Zero)
                val beadCenter = Brush.radialGradient(
                    beadCenterCol,
                    center = Offset(0f, -baseBeadR * 0.4f),
                    radius = (baseBeadR * 1.3f).coerceAtLeast(1f)
                )
                val rimPx = u(1.5f).toPx()
                val shadowPadPx = u(3f).toPx()
                val shadowCol = Color.Black.copy(alpha = if (isDark) 0.45f else 0.22f)
                onDrawBehind {
                    if (size.width <= 0f || size.height <= 0f) return@onDrawBehind
                    val h = u(groove).toPx().coerceIn(0f, size.height)
                    val top = (size.height - h) / 2f
                    val r = CornerRadius(h / 2f)
                    val f = shown().coerceIn(0f, 1f)
                    val playedW = (size.width * f).coerceIn(h.coerceAtMost(size.width), size.width)
                    // Groove
                    drawRoundRect(rest, Offset(0f, top), Size(size.width, h), r)
                    drawRoundRect(restStroke, Offset(0f, top), Size(size.width, h), r, style = Stroke(1f))
                    // Played part with the running highlight
                    if (playedW > 0f && h > 0f) {
                        drawRoundRect(playedFill, Offset(0f, top), Size(playedW, h), r)
                        sheen?.value?.let { p ->
                            val x = -sheenWidth + p * (playedW + sheenWidth)
                            clipRect(0f, top, playedW, top + h) {
                                translate(left = x, top = top) {
                                    drawRect(sheenBrush, Offset.Zero, Size(sheenWidth, h))
                                }
                            }
                        }
                    }
                    // Metal bead (unit brushes cached above, scaled in draw phase without allocations)
                    val rawBeadR = (u(bead).toPx() / 2f).coerceAtMost(size.width / 2f)
                    if (rawBeadR >= 0.5f) {
                        val minX = rawBeadR
                        val maxX = (size.width - rawBeadR).coerceAtLeast(minX)
                        val cx = (size.width * f).coerceIn(minX, maxX)
                        val cy = size.height / 2f
                        drawCircle(shadowCol, rawBeadR + shadowPadPx, Offset(cx, cy + shadowPadPx))
                        val scaleFactor = rawBeadR / baseBeadR
                        withTransform({
                            translate(left = cx, top = cy)
                            scale(scaleX = scaleFactor, scaleY = scaleFactor, pivot = Offset.Zero)
                        }) {
                            drawCircle(beadSweep, baseBeadR, Offset.Zero)
                            val innerBase = (baseBeadR - rimPx / scaleFactor).coerceAtLeast(0.5f)
                            drawCircle(beadCenter, innerBase, Offset.Zero)
                        }
                    }
                }
            }
    )
}

/** A live stream has no timeline: a quiet line with the blinking on-air mark in the middle. */
@Composable
fun HiFiLiveLine(modifier: Modifier = Modifier, unit: Dp = 1.dp, height: Float = 48f, isPlaying: Boolean = true) {
    val lite = LocalHiFiLite.current
    val palette = HiFi.palette
    val blink: State<Float>? = if (isPlaying && !lite) {
        rememberInfiniteTransition(label = "live").animateFloat(
            initialValue = 1f,
            targetValue = 0.35f,
            animationSpec = infiniteRepeatable(tween(800), RepeatMode.Reverse),
            label = "live_alpha"
        )
    } else null
    Row(
        modifier.fillMaxWidth().height(unit * height),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(unit * 14f)
    ) {
        LiveGroove(Modifier.weight(1f).height(unit * 6f), fadeToRight = false)
        Box(
            Modifier.size(unit * 9f).drawWithCache {
                onDrawBehind { drawCircle(palette.live.copy(alpha = blink?.value ?: 1f)) }
            }
        )
        Text(
            stringResource(R.string.radio_on_air),
            color = palette.textPrimary,
            fontSize = (13f * unit.value).sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 0.14.em
        )
        LiveGroove(Modifier.weight(1f).height(unit * 6f), fadeToRight = true)
    }
}

@Composable
private fun LiveGroove(modifier: Modifier, fadeToRight: Boolean) {
    val base = if (HiFi.palette.isDark) Color.White else Color(0xFF11141C)
    Spacer(
        modifier.drawWithCache {
            val colors = listOf(base.copy(alpha = 0.06f), base.copy(alpha = 0.30f))
            val brush = Brush.horizontalGradient(if (fadeToRight) colors.reversed() else colors)
            onDrawBehind { drawRoundRect(brush, cornerRadius = CornerRadius(size.height / 2f)) }
        }
    )
}
