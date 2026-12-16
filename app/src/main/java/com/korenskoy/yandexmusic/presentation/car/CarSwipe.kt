package com.korenskoy.yandexmusic.presentation.car

import kotlin.math.roundToLong

/** A full-width swipe moves up to one minute at a time, keeping short tracks easy to scrub. */
internal fun carSwipePosition(startMs: Long, travelledPx: Float, widthPx: Int, durationMs: Long): Long {
    if (widthPx <= 0 || durationMs <= 0L) return 0L
    val changeMs = travelledPx.toDouble() / widthPx * minOf(durationMs, 60_000L)
    return (startMs + changeMs.roundToLong()).coerceIn(0L, durationMs)
}
