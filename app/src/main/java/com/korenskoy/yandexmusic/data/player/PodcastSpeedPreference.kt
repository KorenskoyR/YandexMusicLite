package com.korenskoy.yandexmusic.data.player

import android.content.Context

/** Podcast-only; music playback speed is independent. */
internal class PodcastSpeedPreference(context: Context) {
    private val prefs = context.getSharedPreferences("podcast_playback", Context.MODE_PRIVATE)
    fun read(): Float = prefs.getFloat("speed", 1f).takeIf { it.isFinite() && it in 0.5f..2f } ?: 1f
    fun set(speed: Float): Boolean {
        if (!speed.isFinite() || speed !in 0.5f..2f) return false
        prefs.edit().putFloat("speed", speed).apply()
        return true
    }
}
