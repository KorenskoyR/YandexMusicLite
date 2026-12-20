package com.korenskoy.yandexmusic.data.podcast

import java.util.Locale

/** The publisher's calendar date (not a date inferred from an audio URL or download time). */
internal object PodcastPublishedDate {
    private val datePrefix = Regex("""^(\d{4})-(\d{2})-(\d{2})(?:T|$)""")
    private val rssPrefix = Regex("""^(?:[a-zA-Z]{3},\s*)?(\d{1,2})\s+([a-zA-Z]{3})\s+(\d{4})(?:\s|$)""")
    private val months = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")

    fun iso(value: String?): String? = value?.trim()?.let(datePrefix::find)?.destructured?.let { (y, m, d) ->
        normalize(y.toInt(), m.toInt(), d.toInt())
    }

    fun rss(value: String): String? = rssPrefix.find(value.trim())?.destructured?.let { (d, m, y) ->
        normalize(y.toInt(), months.indexOf(m.lowercase(Locale.ROOT)) + 1, d.toInt())
    }

    fun label(value: String?): String? = iso(value)?.split('-')?.reversed()?.joinToString(".")

    private fun normalize(year: Int, month: Int, day: Int): String? {
        if (year !in 1900..2200 || month !in 1..12) return null
        val leap = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)
        val days = when (month) { 2 -> if (leap) 29 else 28; 4, 6, 9, 11 -> 30; else -> 31 }
        return if (day in 1..days) "%04d-%02d-%02d".format(Locale.ROOT, year, month, day) else null
    }
}
