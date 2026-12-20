package com.korenskoy.yandexmusic.data.podcast

import okhttp3.HttpUrl
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.IOException
import java.io.StringReader
import javax.xml.parsers.SAXParserFactory

internal object PodcastXml {
    private val podcastNamespaces = setOf("https://podcastindex.org/namespace/1.0", "https://github.com/Podcastindex-org/podcast-namespace/blob/main/docs/1.0.md")
    private val itunes = setOf("http://www.itunes.com/dtds/podcast-1.0.dtd", "https://www.itunes.com/dtds/podcast-1.0.dtd")
    private const val PSC = "http://podlove.org/simple-chapters"
    private val unsafeMarkup = Regex("""<!\s*(?:DOCTYPE|ENTITY)\b""", RegexOption.IGNORE_CASE)
    private val syncTypes = setOf("text/vtt", "application/x-subrip", "application/srt", "text/srt")

    fun parse(xml: String, documentUrl: String): PodcastFeed {
        val base = PodcastNetwork.checked(documentUrl)
        if (xml.length > PodcastRepository.FEED_BYTES || '\u0000' in xml || unsafeMarkup.containsMatchIn(xml))
            throw IOException("DTD и объявления сущностей в RSS не поддерживаются")
        return read(StringReader(xml), base, 300, paged = false)
    }

    /** Parse a bounded prefix. Do not fetch a multi-megabyte archive to display the first screen. */
    fun page(input: java.io.InputStream, documentUrl: String, limit: Int): PodcastFeed {
        require(limit in 1..300)
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        val chars = java.io.InputStreamReader(BoundedFeedInput(input, PodcastRepository.FEED_BYTES), decoder)
        return read(GuardedFeedReader(chars), PodcastNetwork.checked(documentUrl), limit, paged = true)
    }

    private fun read(reader: java.io.Reader, base: HttpUrl, limit: Int, paged: Boolean): PodcastFeed {
        val parser = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader
        // Android Expat and the JVM support different optional features. DTD is also refused
        // before SAX sees the decoded text, and entity resolution is fail-closed.
        for ((feature, value) in listOf(
            "http://apache.org/xml/features/disallow-doctype-decl" to true,
            "http://xml.org/sax/features/external-general-entities" to false,
            "http://xml.org/sax/features/external-parameter-entities" to false,
            "http://apache.org/xml/features/nonvalidating/load-external-dtd" to false
        )) try { parser.setFeature(feature, value) } catch (_: SAXException) { }
        parser.entityResolver = org.xml.sax.EntityResolver { _, _ -> throw SAXException("Внешние сущности запрещены") }
        val handler = Handler(base, limit, paged)
        parser.contentHandler = handler
        parser.errorHandler = handler
        var more = false
        try { parser.parse(InputSource(reader)) }
        catch (_: PageReady) { more = limit < 300 }
        catch (e: SAXException) { throw IOException("Некорректный RSS", e) }
        if (!handler.channelSeen) throw IOException("Нужна RSS-лента подкаста")
        return PodcastFeed(handler.title.ifBlank { base.host }, base.toString(), handler.episodes.take(limit), handler.artwork ?: handler.rssArtwork, hasMore = more)
    }

    private class Draft {
        var title = ""
        var artwork: String? = null
        var guid: String? = null
        var audio: String? = null
        var type: String? = null
        var audioSize: Long? = null
        var publishedDate: String? = null
        var chapterUrl: String? = null
        var sub: String? = null
        var subType: String? = null
        val chapters = mutableListOf<PodcastChapter>()
    }

    private class PageReady : SAXException()
    private class Handler(val base: HttpUrl, val limit: Int, val paged: Boolean) : DefaultHandler() {
        var depth = 0
        var elements = 0
        var channelSeen = false
        var inChannel = false
        var current: Draft? = null
        var title = ""
        var artwork: String? = null
        var rssArtwork: String? = null
        var rssImageAt = 0
        var captureAt = 0
        var pscAt = 0
        val capture = StringBuilder()
        val episodes = mutableListOf<PodcastEpisode>()
        val seen = hashSetOf<String>()

        override fun startElement(uri: String, local: String, qName: String, a: Attributes) {
            depth++; elements++
            if (depth > 64 || elements > 100_000 || a.length > 128) throw SAXException("RSS слишком сложный")
            if (depth == 1 && (local != "rss" || uri.isNotEmpty())) throw SAXException("Требуется RSS 2.0")
            if (depth == 2 && local == "channel" && uri.isEmpty() && !channelSeen) {
                inChannel = true; channelSeen = true
            }
            if (!inChannel) return
            if (depth == 3 && local == "item" && uri.isEmpty() && episodes.size < 300) current = Draft()
            val item = current
            if (depth == 3 && local == "image" && uri.isEmpty()) rssImageAt = depth
            if (uri in itunes && local == "image") {
                val href = PodcastNetwork.resolve(base, a.getValue("href"))
                if (depth == 3 && artwork == null) artwork = href
                if (depth == 4 && item != null && item.artwork == null) item.artwork = href
            }
            if (rssImageAt == 3 && depth == 4 && local == "url" && uri.isEmpty()) {
                captureAt = depth; capture.setLength(0)
            }
            if (uri.isEmpty() && (local == "title" && depth == 3 ||
                depth == 4 && item != null && (local == "title" || local == "guid" || local == "pubDate"))) {
                captureAt = depth; capture.setLength(0)
            }
            if (item == null) return
            fun link(attr: String) = PodcastNetwork.resolve(base, a.getValue(attr))
            fun type() = a.getValue("type")?.substringBefore(';')?.trim()?.lowercase()
            when {
                depth == 4 && uri.isEmpty() && local == "enclosure" && item.audio == null -> {
                    val u = PodcastNetwork.secureAudioUrl(base, a.getValue("url")) ?: return
                    val mime = type()
                    if (PodcastAudioPolicy.admits(u, mime)) {
                        item.audio = u; item.type = mime?.takeIf { it.startsWith("audio/") }
                        item.audioSize = podcastLength(a.getValue("length")?.trim()?.toLongOrNull())
                    }
                }
                depth == 4 && uri in podcastNamespaces && local == "transcript" && item.sub == null && type() in syncTypes -> {
                    link("url")?.let { item.sub = it; item.subType = type() }
                }
                depth == 4 && uri in podcastNamespaces && local == "chapters" && item.chapterUrl == null &&
                    type() in setOf("application/json", "application/json+chapters", "application/chapters+json") ->
                    item.chapterUrl = link("url")
                depth == 4 && uri == PSC && local == "chapters" -> pscAt = depth
                pscAt == 4 && depth == 5 && uri == PSC && local == "chapter" && item.chapters.size < 500 -> {
                    val t = PodcastText.timestamp(a.getValue("start") ?: "") ?: return
                    val name = a.getValue("title")?.trim()?.take(240).orEmpty()
                    if (name.isNotBlank()) item.chapters += PodcastChapter(t, name)
                }
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (captureAt != 0 && capture.length < 2049) capture.append(ch, start, minOf(length, 2049 - capture.length))
        }

        override fun endElement(uri: String, local: String, qName: String) {
            if (captureAt == depth) {
                val value = capture.toString().trim()
                when {
                    local == "url" && rssImageAt == 3 -> if (rssArtwork == null && capture.length <= 2048) rssArtwork = PodcastNetwork.resolve(base, value)
                    local == "guid" -> current?.guid = value.takeIf { it.isNotEmpty() && capture.length <= 2048 }
                    local == "pubDate" -> current?.publishedDate = PodcastPublishedDate.rss(value)
                    depth == 3 -> title = value.take(512)
                    else -> current?.title = value.take(512)
                }
                captureAt = 0
            }
            if (rssImageAt == depth) rssImageAt = 0
            if (pscAt == depth) pscAt = 0
            if (inChannel && depth == 3 && uri.isEmpty() && local == "item") {
                current?.let { d -> d.audio?.takeIf { seen.add(d.guid?.let { g -> "guid:$g" } ?: "audio:$it") }?.let { u ->
                    episodes += PodcastEpisode(d.title.ifBlank { "Без названия" }, u, d.type, d.chapterUrl, d.sub, d.subType,
                        d.chapters.distinctBy { it.startMs }.sortedBy { it.startMs }, guid = d.guid, artworkUrl = d.artwork, enclosureBytes = d.audioSize,
                        publishedDate = d.publishedDate)
                } }
                current = null
                if (paged && (episodes.size > limit || episodes.size >= 300)) throw PageReady()
            }
            if (depth == 2 && uri.isEmpty() && local == "channel") inChannel = false
            depth--
        }
    }
}
