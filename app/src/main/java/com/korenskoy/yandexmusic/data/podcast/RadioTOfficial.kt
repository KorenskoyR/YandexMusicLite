package com.korenskoy.yandexmusic.data.podcast

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale
import java.io.IOException
import javax.net.ssl.SSLException

/** The publisher's documented, compact metadata API. This never changes the audio host, transport or access rules. */
internal object RadioTOfficial {
    const val RSS = "https://radio-t.com/podcast.rss"
    const val API = "https://radio-t.com/site-api/last/5?categories=podcast"
    const val SERIES_ART = "https://radio-t.com/images/covers/cover.png"
    const val API_MAX_BYTES = 192 * 1024
    internal const val FEEDBURNER_RSS = "https://feeds.feedburner.com/Radio-t"
    private const val CHANNEL = "Радио-Т"
    private val canonicalPost = Regex("""/p/(\d{4}/\d{2}/\d{2})/podcast-(\d{1,5})/""")
    private val json = Json { ignoreUnknownKeys = true }

    private val episodeArt = Regex("""/images/radio-t/[^/]+\.(?:png|jpe?g|webp)""", RegexOption.IGNORE_CASE)

    /** Only the publisher's documented artwork or its exact RSS channel image. */
    fun supportsArtwork(url: HttpUrl): Boolean =
        url.host == "radio-t.com" && url.encodedQuery == null && PodcastNetwork.acceptable(url) &&
            (url.toString() == SERIES_ART || episodeArt.matches(url.encodedPath))

    private val episodeAudio = Regex("""/rt_podcast[0-9]{1,6}\.mp3""")
    fun supportsAudio(url: HttpUrl): Boolean =
        PodcastNetwork.acceptable(url) && url.host == "cdn.radio-t.com" && url.encodedQuery == null &&
            episodeAudio.matches(url.encodedPath)

    fun supports(url: HttpUrl): Boolean = url.toString() == RSS || url.toString() == FEEDBURNER_RSS

    fun existingFeed(raw: String): Boolean = raw.toHttpUrlOrNull()?.let(::supports) == true

    private val radioQuery = Regex("""(?:радиот|radiot)[0-9]{0,6}""")
    private val separators = Regex("""[\s\p{Pd}]+""")
    fun matchesQuery(query: String): Boolean =
        radioQuery.matches(separators.replace(query.lowercase(Locale.ROOT), ""))

    @Serializable private data class Entry(
        val url: String = "",
        val title: String = "",
        val image: String? = null,
        val audio_url: String = "",
        val date: String? = null,
        val show_notes: String? = null,
    )

    fun parse(text: String, feedUrl: String): PodcastFeed {
        val entries = try {
            json.decodeFromString<List<Entry>>(text)
        } catch (e: SerializationException) {
            throw IOException("Некорректный ответ API Радио-Т", e)
        }
        val episodes = entries.take(5).mapNotNull { entry ->
            val article = runCatching { PodcastNetwork.checked(entry.url) }.getOrNull()
                ?.takeIf { it.host == "radio-t.com" && it.encodedQuery == null } ?: return@mapNotNull null
            val match = canonicalPost.matchEntire(article.encodedPath) ?: return@mapNotNull null
            val (day, number) = match.destructured
            val audio = runCatching { PodcastNetwork.checked(entry.audio_url) }.getOrNull()
                ?.takeIf { it.host == "cdn.radio-t.com" && it.encodedPath == "/rt_podcast$number.mp3" && it.encodedQuery == null }
                ?: return@mapNotNull null
            val cover = entry.image?.let { runCatching { PodcastNetwork.checked(it) }.getOrNull() }
                ?.takeIf(::supportsArtwork)
                ?.toString()
            PodcastEpisode(
                title = entry.title.trim().take(180).ifEmpty { "$CHANNEL $number" },
                audioUrl = audio.toString(),
                mimeType = "audio/mpeg",
                guid = "https://radio-t.com/p/$day//podcast-$number/", // Matches the literal GUID in the main RSS.
                artworkUrl = cover,
                inlineChapters = showNoteChapters(entry.show_notes.orEmpty()),
                publishedDate = PodcastPublishedDate.iso(entry.date),
                publisherPageUrl = article.toString(),
            )
        }.distinctBy { it.guid }
        if (episodes.isEmpty()) throw IOException("В ответе API нет доступных выпусков Радио-Т")
        return PodcastFeed(CHANNEL, feedUrl, episodes, SERIES_ART, fromPublisherApi = true, hasMore = entries.size >= 5)
    }

    // Radio-T's actual show notes label positions as "Тема - 00:12:34.".
    // Absolute time_labels and unanchored durations never become seek positions.
    private val noteTime = Regex("""^\s*(?:[-*+]\s+)?(.{1,300}?)\s+[-–—]\s+(\d{1,2}:\d{2}:\d{2})[.!]?\s*$""")
    private val noteLink = Regex("""\[([^\]]{1,240})]\([^)]+\)""")

    internal fun showNoteChapters(notes: String): List<PodcastChapter> = buildList {
        var last = -1L
        for (line in notes.take(40_000).lineSequence().take(500)) {
            val match = noteTime.matchEntire(line) ?: continue
            val title = noteLink.replace(match.groupValues[1], "$1").trim().take(180)
            val position = PodcastText.timestamp(match.groupValues[2]) ?: continue
            if (position <= last || title.isEmpty()) continue
            add(PodcastChapter(position, title))
            last = position
            if (size == 80) break
        }
    }

    internal suspend fun resolve(
        initial: Boolean, recent: suspend () -> PodcastFeed, archive: suspend () -> PodcastFeed,
    ): PodcastFeed = try {
        if (initial) recent() else archive()
    } catch (primary: IOException) {
        currentCoroutineContext().ensureActive()
        if (primary is SSLException || primary is PodcastDocumentHttpError && primary.status in setOf(401, 403, 451)) throw primary
        try {
            if (initial) archive() else recent().copy(hasMore = false)
        } catch (secondary: IOException) {
            secondary.addSuppressed(primary)
            throw secondary
        }
    }

    internal fun withRecentMetadata(latest: PodcastFeed, previous: PodcastFeed?, initial: Boolean): PodcastFeed {
        val old = previous?.takeIf { it.url == latest.url } ?: return latest
        if (latest.fromPublisherApi) {
            if (old.episodes.size <= latest.episodes.size) return latest
            val episodes = (latest.episodes + old.episodes).distinctBy { it.guid ?: it.audioUrl }.take(300)
            return latest.copy(episodes = episodes, hasMore = initial && old.hasMore && episodes.size < 300)
        }
        val existing = old.episodes.associateBy { it.guid ?: it.audioUrl }
        return latest.copy(episodes = latest.episodes.map { item ->
            val recent = existing[item.guid ?: item.audioUrl]
            item.copy(
                inlineChapters = item.inlineChapters.ifEmpty { recent?.inlineChapters.orEmpty() },
                publishedDate = item.publishedDate ?: recent?.publishedDate,
                publisherPageUrl = item.publisherPageUrl ?: recent?.publisherPageUrl,
            )
        })
    }
}
