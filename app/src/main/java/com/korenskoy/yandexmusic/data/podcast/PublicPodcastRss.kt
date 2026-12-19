package com.korenskoy.yandexmusic.data.podcast

import okhttp3.HttpUrl
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.IOException
import java.io.StringReader
import java.util.Locale
import javax.xml.parsers.SAXParserFactory

internal data class PublicPodcastFeed(val title: String, val episodes: List<PublicPodcastEpisode>)
internal data class PublicPodcastEpisode(val title: String, val audioUrl: String)

/** Ordinary RSS 2.0 enclosures only; no scraping, extensions, catalog, or account required. */
internal object PublicPodcastRss {
    const val MAX_BYTES = 2 * 1024 * 1024
    private const val MAX_EPISODES = 200
    private const val MAX_DEPTH = 40
    private const val MAX_ELEMENTS = 45_000
    private const val MAX_ATTRIBUTES = 100
    private const val MAX_URL = 4096
    private const val MAX_FIELD = 2048
    private val forbiddenDeclaration = Regex("""<!\s*(?:DOCTYPE|ENTITY)\b""", RegexOption.IGNORE_CASE)
    private val audioExtensions = setOf("mp3", "m4a", "aac", "flac", "opus", "ogg", "oga", "wav", "aiff")
    private val listExtensions = setOf("m3u", "m3u8", "pls", "asx", "mpd")
    private val listTypes = setOf("audio/mpegurl", "audio/x-mpegurl", "audio/x-scpls", "audio/scpls", "audio/playlist")

    fun parse(xml: String, document: HttpUrl): PublicPodcastFeed {
        if (!PublicPodcastUrls.acceptable(document)) throw IOException("Нужна публичная HTTPS-ссылка на RSS")
        if (xml.length > MAX_BYTES || xml.toByteArray(Charsets.UTF_8).size > MAX_BYTES)
            throw IOException("RSS-лента слишком большая")
        if ('\u0000' in xml || forbiddenDeclaration.containsMatchIn(xml))
            throw IOException("Объявления DTD и сущностей в RSS запрещены")

        val reader = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader
        for (feature in listOf(
            "http://xml.org/sax/features/external-general-entities",
            "http://xml.org/sax/features/external-parameter-entities",
            "http://apache.org/xml/features/nonvalidating/load-external-dtd",
        )) {
            // Android's parser and standard JVM parsers implement different subsets.
            try { reader.setFeature(feature, false) } catch (_: SAXException) { }
        }
        reader.entityResolver = org.xml.sax.EntityResolver { _, _ -> throw SAXException("Внешние сущности запрещены") }
        val handler = FeedHandler(document)
        reader.contentHandler = handler
        reader.errorHandler = handler
        try {
            reader.parse(InputSource(StringReader(xml)))
        } catch (e: SAXException) {
            throw IOException("Некорректная RSS-лента", e)
        }
        if (!handler.channelSeen) throw IOException("Нужна RSS-лента с каналом")
        return PublicPodcastFeed(handler.title.ifBlank { document.host }, handler.episodes.toList())
    }

    private fun enclosure(document: HttpUrl, url: String?, type: String?): String? {
        val link = url?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_URL } ?: return null
        val resolved = document.resolve(link)?.takeIf(PublicPodcastUrls::acceptable) ?: return null
        val extension = resolved.encodedPath.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (extension in listExtensions) return null
        val mime = type.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
        val audio = mime.startsWith("audio/") && mime !in listTypes
        val generic = mime in setOf("", "application/octet-stream", "application/ogg")
        return resolved.toString().takeIf { audio || generic && extension in audioExtensions }
    }

    private class Draft {
        var title = ""
        var guid: String? = null
        var audio: String? = null
    }

    private class FeedHandler(private val document: HttpUrl) : DefaultHandler() {
        var channelSeen = false
        var title = ""
        val episodes = mutableListOf<PublicPodcastEpisode>()

        private var insideChannel = false
        private var insideItem: Draft? = null
        private var depth = 0
        private var elements = 0
        private var captureDepth = 0
        private val buffer = StringBuilder()
        private val guids = hashSetOf<String>()
        private val audioUrls = hashSetOf<String>()

        override fun startElement(uri: String, local: String, qName: String, attributes: Attributes) {
            depth++
            if (++elements > MAX_ELEMENTS || depth > MAX_DEPTH || attributes.length > MAX_ATTRIBUTES)
                throw SAXException("RSS-лента слишком сложная")
            if (depth == 1 && (uri.isNotEmpty() || local != "rss" || attributes.getValue("version")?.let { it != "2.0" } == true))
                throw SAXException("Требуется RSS 2.0")
            if (uri.isNotEmpty()) return
            if (depth == 2 && local == "channel" && !channelSeen) {
                channelSeen = true
                insideChannel = true
            }
            if (!insideChannel) return

            if (depth == 3 && local == "item" && episodes.size < MAX_EPISODES) insideItem = Draft()
            val item = insideItem
            if (depth == 4 && local == "enclosure" && item != null && item.audio == null)
                item.audio = enclosure(document, attributes.getValue("url"), attributes.getValue("type"))
            if (depth == 3 && local == "title" || depth == 4 && item != null && (local == "title" || local == "guid")) {
                captureDepth = depth
                buffer.setLength(0)
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (captureDepth != 0 && buffer.length <= MAX_FIELD)
                buffer.append(ch, start, minOf(length, MAX_FIELD + 1 - buffer.length))
        }

        override fun endElement(uri: String, local: String, qName: String) {
            if (depth == captureDepth) {
                val value = buffer.toString().trim()
                when {
                    depth == 3 -> title = value.take(512)
                    local == "title" -> insideItem?.title = value.take(512)
                    local == "guid" -> insideItem?.guid = value.takeIf { it.isNotBlank() && buffer.length <= MAX_FIELD }
                }
                captureDepth = 0
            }
            if (insideChannel && depth == 3 && uri.isEmpty() && local == "item") {
                val item = insideItem
                val audio = item?.audio
                val guid = item?.guid
                if (item != null && audio != null && audio !in audioUrls && (guid == null || guid !in guids)) {
                    audioUrls += audio
                    guid?.let(guids::add)
                    episodes += PublicPodcastEpisode(item.title.ifBlank { "Без названия" }, audio)
                }
                insideItem = null
            }
            if (depth == 2 && local == "channel" && uri.isEmpty()) insideChannel = false
            depth--
        }
    }
}
