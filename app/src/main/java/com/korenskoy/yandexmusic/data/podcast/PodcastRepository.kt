package com.korenskoy.yandexmusic.data.podcast

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

@Serializable
data class PodcastFeed(val title: String, val url: String, val episodes: List<PodcastEpisode>, val artworkUrl: String? = null,
    val fromPublisherApi: Boolean = false, val hasMore: Boolean = false)
@Serializable
data class PodcastEpisode(
    val title: String, val audioUrl: String, val mimeType: String?,
    val chaptersUrl: String? = null, val transcriptUrl: String? = null,
    val transcriptType: String? = null, val inlineChapters: List<PodcastChapter> = emptyList(),
    val guid: String? = null, val artworkUrl: String? = null,
    val enclosureBytes: Long? = null,
    val publishedDate: String? = null,
    val publisherPageUrl: String? = null,
)
@Serializable
data class PodcastChapter(val startMs: Long, val title: String)
data class PodcastCue(val startMs: Long, val endMs: Long, val text: String)

object PodcastRepository {
    internal const val FEED_BYTES = 4 * 1024 * 1024
    internal const val EXTRA_BYTES = 2 * 1024 * 1024

    suspend fun loadFeed(url: String, limit: Int = 20, timeoutSeconds: Long = 12): PodcastFeed = withContext(Dispatchers.IO) {
        val requested = PodcastNetwork.checked(url)
        val feedUrl = requested.toString()
        if (!RadioTOfficial.supports(requested)) {
            return@withContext PodcastNetwork.feedPage(feedUrl, limit, timeoutSeconds = timeoutSeconds.coerceIn(5,20)).copy(url = feedUrl)
        }
        // A compact publisher listing avoids waiting for the much larger RSS on first open.
        // Archive expansion still uses ordinary RSS, without making another catalog a media source.
        RadioTOfficial.resolve(
            initial = limit <= 20,
            recent = {
                val data = PodcastNetwork.radioTMetadata()
                RadioTOfficial.parse(decode(data), feedUrl)
            },
            archive = {
                val feed = PodcastNetwork.feedPage(RadioTOfficial.RSS, limit, timeoutSeconds = timeoutSeconds.coerceIn(5, 12))
                if (feed.episodes.isEmpty()) throw IOException("У Радио-Т нет выпусков в ответе RSS")
                feed.copy(url = feedUrl, artworkUrl = feed.artworkUrl ?: RadioTOfficial.SERIES_ART)
            },
        )
    }

    /** Discovery-only; normal HTTPS transport validates public DNS at each of at most two redirects. */
    internal suspend fun catalogProbeFeed(feedUrl: String): PodcastFeed = withContext(Dispatchers.IO) {
        val source = PodcastNetwork.checked(feedUrl)
        if (RadioTOfficial.supports(source)) {
            RadioTOfficial.parse(decode(PodcastNetwork.radioTMetadata()), feedUrl)
        } else {
            if (source.encodedQuery != null) throw IOException("Нужна открытая лента каталога")
            PodcastNetwork.feedPage(feedUrl, 1, timeoutSeconds = 4, catalogCheck = true).copy(url = feedUrl)
        }
    }

    suspend fun loadAudioSize(episode: PodcastEpisode): Long? = withContext(Dispatchers.IO) {
        podcastLength(episode.enclosureBytes) ?: PodcastAudioSize.lookup(episode.audioUrl)
    }

    suspend fun loadChapters(episode: PodcastEpisode): List<PodcastChapter> = withContext(Dispatchers.IO) {
        if (episode.inlineChapters.isNotEmpty()) return@withContext episode.inlineChapters
        val link = episode.chaptersUrl ?: return@withContext emptyList()
        PodcastText.chapters(decode(PodcastNetwork.document(link, EXTRA_BYTES).second))
    }

    suspend fun loadTranscript(episode: PodcastEpisode): List<PodcastCue> = withContext(Dispatchers.IO) {
        val link = episode.transcriptUrl ?: return@withContext emptyList()
        PodcastText.cues(decode(PodcastNetwork.document(link, EXTRA_BYTES).second), episode.transcriptType)
    }

    private fun decode(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes))
            .toString().removePrefix("\uFEFF")
    } catch (e: java.nio.charset.CharacterCodingException) {
        throw IOException("Поддерживается текст в UTF-8", e)
    }
}
