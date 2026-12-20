package com.korenskoy.yandexmusic.data.podcast

import kotlinx.serialization.json.*
import java.io.IOException
import kotlin.math.roundToLong

internal object PodcastText {
    private const val maxMs = 7L * 24 * 3600 * 1000
    private val clock = Regex("""(?:(\d{1,3}):)?(\d{1,3}):([0-5]\d)(?:[.,](\d{1,3}))?""")
    private val srtTypes = setOf("application/x-subrip","application/srt","text/srt")
    private val tags = Regex("""<[^<>\n]{1,256}>""")
    fun timestamp(value: String): Long? {
        val m = clock.matchEntire(value.trim()) ?: return null
        val h = m.groupValues[1].toLongOrNull() ?: 0L
        val mins = m.groupValues[2].toInt()
        if (m.groupValues[1].isNotEmpty() && mins >= 60) return null
        val sec = m.groupValues[3].toInt()
        val ms = m.groupValues[4].padEnd(3,'0').toInt()
        return ((h * 3600 + mins * 60 + sec) * 1000 + ms).takeIf { it <= maxMs }
    }

    fun chapters(input: String): List<PodcastChapter> {
        if (input.length > PodcastRepository.EXTRA_BYTES) throw IOException("Файл глав слишком велик")
        var level = 0; var quoted = false; var escaped = false
        for (c in input) {
            if (quoted) {
                if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') quoted = false
            } else when (c) {
                '"' -> quoted = true
                '{', '[' -> if (++level > 32) throw IOException("Слишком сложная структура глав")
                '}', ']' -> level--
            }
        }
        val rows = try { (Json.parseToJsonElement(input) as? JsonObject)?.get("chapters") as? JsonArray }
            catch (e: IllegalArgumentException) { throw IOException("Некорректный JSON глав", e) }
            ?: throw IOException("Не найден список глав")
        return rows.asSequence().take(500).mapNotNull { row ->
            val o = row as? JsonObject ?: return@mapNotNull null
            if ((o["toc"] as? JsonPrimitive)?.booleanOrNull == false) return@mapNotNull null
            val sec = (o["startTime"] as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
            val name = (o["title"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.take(240).orEmpty()
            if (name.isBlank() || !sec.isFinite() || sec < 0 || sec > maxMs / 1000) null
            else PodcastChapter((sec * 1000).roundToLong(), name)
        }.distinctBy { it.startMs }.sortedBy { it.startMs }.toList()
    }

    fun cues(input: String, declaredType: String?): List<PodcastCue> {
        if (input.length > PodcastRepository.EXTRA_BYTES) throw IOException("Субтитры слишком велики")
        val vtt = declaredType == "text/vtt"
        if (!vtt && declaredType !in srtTypes) throw IOException("Формат субтитров не поддерживается")
        val lines = input.removePrefix("\uFEFF").lineSequence().iterator()
        if (vtt && (!lines.hasNext() || !Regex("""WEBVTT(?:[ \t].*)?""").matches(lines.next().trimEnd()))) throw IOException("Некорректный WebVTT")
        val out = ArrayList<PodcastCue>()
        val block = ArrayList<String>(12)
        fun finish() {
            if (block.isEmpty()) return
            if (vtt && (block.first() == "NOTE" || block.first().startsWith("NOTE ") || block.first() in setOf("STYLE","REGION"))) return
            val timing = if ("-->" in block[0]) 0 else if (block.size > 1 && "-->" in block[1]) 1 else return
            val parts = block[timing].split("-->", limit=2)
            val start = timestamp(parts[0]) ?: return
            val end = timestamp(parts[1].trim().takeWhile { !it.isWhitespace() }) ?: return
            if (end <= start) return
            val plain = block.drop(timing + 1).joinToString("\n").take(2048).replace(tags, "")
                .replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ")
                .replace("&quot;", "\"").replace("&amp;", "&").trim()
            if (plain.isNotEmpty()) out += PodcastCue(start, end, plain)
        }
        while (lines.hasNext() && out.size < 12_000) {
            val line = lines.next()
            if (line.isBlank()) { finish(); block.clear() }
            else if (block.size < 16) block += line.take(2048)
        }
        if (out.size < 12_000) finish()
        return out.sortedBy { it.startMs }
    }
}
