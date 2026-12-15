package com.korenskoy.yandexmusic.presentation.hifi

import androidx.compose.ui.geometry.Size
import kotlin.math.floor
import android.view.HapticFeedbackConstants
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * The "knob": a black anodized disc with a metal rim and fine concentric grooves, like the controls of
 * premium audio hardware. Presses in to 0.96, springs back and gives a short haptic tick.
 * Everything static is cached (drawWithCache); the press only changes a layer scale — no redraw.
 */
@Composable
fun HiFiKnob(
    onClick: () -> Unit,
    contentDescription: String,
    size: Dp,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.96f else 1f,
        animationSpec = if (pressed) tween(80, easing = HiFiMotion.Easing) else HiFiMotion.spring(),
        label = "knob_press"
    )
    val view = LocalView.current
    val palette = HiFi.palette
    val grooves = size >= 56.dp
    Box(
        modifier = modifier
            .size(size)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .drawWithCache {
                val r = this.size.minDimension / 2f
                val c = Offset(this.size.width / 2f, this.size.height / 2f)
                val rimWidth = max(1.5.dp.toPx(), r * 0.032f)
                // Squeezed to almost nothing for a moment (a window dragged down to its smallest): nothing to
                // draw, and a gradient of no radius is a crash (Android 15, a free window of 386×352)
                if (r <= rimWidth + 1f) return@drawWithCache onDrawBehind { }
                val faceR = r - rimWidth
                val shadow = Brush.radialGradient(
                    colors = listOf(Color.Black.copy(alpha = if (palette.isDark) 0.6f else 0.22f), Color.Transparent),
                    center = c + Offset(0f, r * 0.22f),
                    radius = r * 1.32f
                )
                val rim = Brush.sweepGradient(palette.metalSweep, center = c)
                val face = Brush.radialGradient(
                    colors = palette.knobFace,
                    center = c - Offset(0f, faceR * 0.44f),
                    radius = faceR * 1.4f
                )
                val bottomShade = Brush.verticalGradient(
                    0f to Color.Transparent, 0.6f to Color.Transparent, 1f to Color.Black.copy(alpha = if (palette.isDark) 0.45f else 0.10f),
                    startY = c.y - faceR, endY = c.y + faceR
                )
                val grooveStep = 3.dp.toPx()
                val grooveStroke = Stroke(width = 1f)
                val grooveCol = if (palette.isDark) Color.White.copy(alpha = 0.03f) else Color(0xFF11141C).copy(alpha = 0.03f)
                val arcCol = if (palette.isDark) Color.White.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.90f)
                onDrawBehind {
                    drawCircle(shadow, radius = r * 1.32f, center = c + Offset(0f, r * 0.22f))
                    drawCircle(rim, radius = r, center = c)
                    drawCircle(face, radius = faceR, center = c)
                    if (grooves) {
                        var gr = faceR * 0.2f
                        while (gr < faceR) {
                            drawCircle(grooveCol, radius = gr, center = c, style = grooveStroke)
                            gr += grooveStep
                        }
                    }
                    drawCircle(bottomShade, radius = faceR, center = c)
                    drawArc(
                        color = arcCol,
                        startAngle = 200f, sweepAngle = 140f, useCenter = false,
                        topLeft = c - Offset(faceR - 1f, faceR - 1f),
                        size = Size((faceR - 1f) * 2, (faceR - 1f) * 2),
                        style = Stroke(width = 1.2.dp.toPx())
                    )
                }
            }
            .clip(CircleShape)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button) {
                view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                onClick()
            }
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
        content = content
    )
}

/** Play ↔ Pause glyph that cross-fades (120 ms) instead of jumping; play is optically nudged right. */
@Composable
fun PlayPauseGlyph(isPlaying: Boolean, size: Dp, tint: Color = HiFi.palette.onMetal) {
    Crossfade(targetState = isPlaying, animationSpec = HiFiMotion.quick(), label = "play_pause") { playing ->
        Icon(
            imageVector = if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
            contentDescription = null,
            tint = tint,
            modifier = Modifier
                .size(size)
                .offset(x = if (playing) 0.dp else size * 0.05f)
        )
    }
}

enum class RingMode { Playing, Paused, Loading }

/**
 * Bar lengths of the spectrum ring. Pure and deterministic so the look is unit-tested.
 *
 * The ring never turns: nothing in it travels round the circle. While playing, every bar keeps its own
 * rhythm (its own speed and starting point), its length follows a smooth outline that stays in place,
 * and the whole ring breathes together. While loading, all bars rise and fall at once.
 */
object SpectrumMath {
    private const val TWO_PI = 2.0 * PI

    /** Length 0..1 of bar [i] of [n] at time [t] seconds. Paused bars collapse to dots (0). */
    fun level(i: Int, n: Int, t: Float, mode: RingMode): Float = when (mode) {
        RingMode.Paused -> 0f
        RingMode.Playing -> {
            val theta = TWO_PI * i / n
            // A calm outline round the ring (three soft lobes) with a little per-bar variety
            val outline = 0.55 + 0.25 * (0.5 + 0.5 * cos(3 * theta + 0.7)) + 0.2 * hash(i, 1)
            // The bar's own rhythm: up and down in 0.6–1.3 s, from its own starting point
            val halfPeriod = 0.62 + 0.7 * hash(i, 2)
            val low = 0.18 + 0.2 * hash(i, 3)
            val swing = 0.5 - 0.5 * cos(PI * t / halfPeriod + TWO_PI * hash(i, 4))
            val own = low + (1 - low) * swing
            (outline * own * breath(t, BREATH_S, 0.86, 1.04) * 0.96).toFloat().coerceIn(0.08f, 1f)
        }
        // Every bar at once, each a touch different in length
        RingMode.Loading -> ((0.79 + 0.21 * hash(i, 5)) * breath(t, LOADING_BREATH_S, 0.22, 1.0)).toFloat().coerceIn(0f, 1f)
    }

    /** The whole ring's breath: from [low] to [high] and back in [periodS] seconds, the same for every bar. */
    private fun breath(t: Float, periodS: Double, low: Double, high: Double): Double =
        low + (high - low) * (0.5 - 0.5 * cos(TWO_PI * t / periodS))

    /** A fixed pseudo-random number 0..1 per bar (and [salt]): the ring looks the same on every launch. */
    private fun hash(i: Int, salt: Int): Double {
        val x = sin(i * 12.9898 + salt * 78.233) * 43758.5453
        return x - floor(x)
    }

    private const val BREATH_S = 3.2
    private const val LOADING_BREATH_S = 1.4

    /** Whether bar [i] of [n] lies in the already played arc (clockwise from the top). */
    fun isPlayed(i: Int, n: Int, progress: Float): Boolean = i.toFloat() / n < progress
}

private class SpectrumRingCache(val bars: Int) {
    val dx = FloatArray(bars)
    val dy = FloatArray(bars)
    val outline = FloatArray(bars)
    val halfPeriod = FloatArray(bars)
    val low = FloatArray(bars)
    val phase = FloatArray(bars)
    val loadWeight = FloatArray(bars)

    init {
        val twoPi = 2.0 * PI
        for (i in 0 until bars) {
            val angle = (i.toDouble() / bars) * twoPi - PI / 2.0
            dx[i] = cos(angle).toFloat()
            dy[i] = sin(angle).toFloat()
            val theta = twoPi * i / bars
            outline[i] = (0.55 + 0.25 * (0.5 + 0.5 * cos(3 * theta + 0.7)) + 0.2 * barHash(i, 1)).toFloat()
            halfPeriod[i] = (0.62 + 0.7 * barHash(i, 2)).toFloat()
            low[i] = (0.18 + 0.2 * barHash(i, 3)).toFloat()
            phase[i] = (twoPi * barHash(i, 4)).toFloat()
            loadWeight[i] = (0.79 + 0.21 * barHash(i, 5)).toFloat()
        }
    }

    private fun barHash(i: Int, salt: Int): Double {
        val x = sin(i * 12.9898 + salt * 78.233) * 43758.5453
        return x - floor(x)
    }
}

/**
 * A ring of [bars] strokes around a knob: an equalizer and the track progress in one. One Canvas draw
 * per frame; the clock only runs while playing or loading (and never in light mode).
 */
@Composable
fun SpectrumRing(
    mode: RingMode,
    progress: () -> Float,
    bars: Int,
    innerRadius: Dp,
    maxLength: Dp,
    modifier: Modifier = Modifier,
    barWidth: Dp = 3.dp,
    playedColor: Color = HiFi.palette.spectrumActive,
    restColor: Color = HiFi.palette.spectrumInactive
) {
    val lite = LocalHiFiLite.current
    val animate = !lite && mode != RingMode.Paused
    val cache = remember(bars) { SpectrumRingCache(bars) }
    val clock: State<Float> = if (animate) {
        val transition = rememberInfiniteTransition(label = "spectrum")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 3600f,
            animationSpec = infiniteRepeatable(tween(3_600_000, easing = LinearEasing)),
            label = "spectrum_clock"
        )
    } else {
        remember { mutableFloatStateOf(0f) }
    }
    Canvas(modifier = modifier) {
        val t = clock.value
        val cx = size.width / 2f
        val cy = size.height / 2f
        val stroke = barWidth.toPx()
        val maxRadius = (size.minDimension / 2f - stroke / 2f).coerceAtLeast(0f)
        val inner = innerRadius.toPx().coerceAtMost(maxRadius)
        val maxLen = maxLength.toPx().coerceAtMost((maxRadius - inner).coerceAtLeast(0f))
        val playedCount = (progress().coerceIn(0f, 1f) * bars)
        val twoPi = (2.0 * PI).toFloat()
        val piF = PI.toFloat()
        val playingBreath = if (mode == RingMode.Playing) {
            (0.86f + 0.18f * (0.5f - 0.5f * cos(twoPi * t / 3.2f))) * 0.96f
        } else 0f
        val loadingBreath = if (mode == RingMode.Loading) {
            0.22f + 0.78f * (0.5f - 0.5f * cos(twoPi * t / 1.4f))
        } else 0f

        for (i in 0 until bars) {
            val level = when (mode) {
                RingMode.Paused -> 0f
                RingMode.Playing -> {
                    val swing = 0.5f - 0.5f * cos(piF * t / cache.halfPeriod[i] + cache.phase[i])
                    val own = cache.low[i] + (1f - cache.low[i]) * swing
                    (cache.outline[i] * own * playingBreath).coerceIn(0.08f, 1f)
                }
                RingMode.Loading -> (cache.loadWeight[i] * loadingBreath).coerceIn(0f, 1f)
            }
            val rEnd = inner + level * maxLen
            val dx = cache.dx[i]
            val dy = cache.dy[i]
            drawLine(
                color = if (i < playedCount) playedColor else restColor,
                start = Offset(cx + dx * inner, cy + dy * inner),
                end = Offset(cx + dx * rEnd, cy + dy * rEnd),
                strokeWidth = stroke,
                cap = StrokeCap.Round
            )
        }
    }
}
