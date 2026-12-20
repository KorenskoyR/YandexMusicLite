package com.korenskoy.yandexmusic.data.podcast

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import kotlinx.coroutines.runBlocking

class RadioTOfficialTest {
    private val alias = "https://feeds.feedburner.com/Radio-t"
    private val sample = """[{"url":"https://radio-t.com/p/2026/12/12/podcast-1042/","title":"Радио-Т 1042",
        "audio_url":"https://cdn.radio-t.com/rt_podcast1042.mp3","image":"https://radio-t.com/images/radio-t/rt1042.jpg",
        "date":"2026-12-12T23:00:00+03:00",
        "show_notes":"Вступление - 00:00:00.\nДалее - 00:36:23.",
        "time_labels":[{"topic":"Нельзя выдумывать позиции","duration":100}],
        "body":"ignored"}]"""

    @Test fun onlyExactOfficialFeedAndAppleAlias() {
        assertTrue(RadioTOfficial.supports(PodcastNetwork.checked(RadioTOfficial.RSS)))
        assertTrue(RadioTOfficial.supports(PodcastNetwork.checked(alias)))
        for (url in listOf("https://radio-t.com/podcast-archives.rss", "https://example.com/podcast.rss",
            "https://feeds.feedburner.com/pirate-radio-t", "https://radio-t.com/podcast.rss?other=1")) {
            assertFalse(RadioTOfficial.supports(PodcastNetwork.checked(url)))
        }
    }

    @Test fun apiPreservesSubscriptionAndRssGuidChapterTimesAndAudioUrl() {
        val feed = RadioTOfficial.parse(sample, alias)
        val ep = feed.episodes.single()
        assertEquals(alias, feed.url)
        assertTrue(feed.fromPublisherApi)
        assertEquals("https://radio-t.com/p/2026/12/12//podcast-1042/", ep.guid)
        assertEquals("https://cdn.radio-t.com/rt_podcast1042.mp3", ep.audioUrl)
        assertEquals("audio/mpeg", ep.mimeType)
        assertEquals("2026-12-12", ep.publishedDate)
        assertEquals("https://radio-t.com/p/2026/12/12/podcast-1042/", ep.publisherPageUrl)
        assertEquals(listOf(0L, 2_183_000L), ep.inlineChapters.map { it.startMs })
        assertEquals("https://radio-t.com/images/radio-t/rt1042.jpg", ep.artworkUrl)
    }

    @Test fun rejectsMismatchedAudioOrUnofficialPostWithoutRewriting() {
        for (bad in listOf(sample.replace("rt_podcast1042.mp3", "rt_podcast1050.mp3"),
            sample.replace("cdn.radio-t.com", "cdn.example.com"),
            sample.replace("https://radio-t.com/p/", "https://example.com/p/"))) {
            assertThrows(IOException::class.java) { RadioTOfficial.parse(bad, alias) }
        }
    }
    @Test fun onlyExplicitIncreasingAudioOffsetsAreUsed() {
        val text = """
            [Intro](https://radio-t.com/) - 00:00:00.
            Второй раздел - 00:05:23.
            Неверная минута - 00:77:04.
            Повтор позиции - 00:05:23.
            Ошибочный порядок - 00:02:00.
            Начало трансляции - 2026-12-20T22:00:00+03:00
        """.trimIndent()
        assertEquals(listOf(PodcastChapter(0, "Intro"), PodcastChapter(323_000, "Второй раздел")), RadioTOfficial.showNoteChapters(text))
        assertTrue(RadioTOfficial.showNoteChapters("Длительность темы 100 секунд").isEmpty())
    }

    @Test fun metadataFirstWithRssArchiveSeparateAndSafeFallback() = runBlocking {
        val feed = RadioTOfficial.parse(sample, alias)
        val rss = feed.copy(fromPublisherApi = false)
        assertEquals(feed, RadioTOfficial.resolve(true, { feed }, { error("RSS must not block first page") }))
        assertEquals(rss, RadioTOfficial.resolve(true, { throw IOException("timeout") }, { rss }))
        assertEquals(rss, RadioTOfficial.resolve(false, { error("Do not replace a working archive") }, { rss }))
        assertFalse(RadioTOfficial.resolve(false, { feed.copy(hasMore = true) }, { throw IOException("timeout") }).hasMore)
        try {
            RadioTOfficial.resolve(true, { throw PodcastDocumentHttpError(403) }, { error("No bypassing a publisher denial") })
            fail("Must report denial")
        } catch (denied: PodcastDocumentHttpError) {
            assertEquals(403, denied.status)
        }
    }

    @Test fun refreshDoesNotDiscardAWorkingCachedArchive() {
        val live = RadioTOfficial.parse(sample, alias).copy(hasMore = true)
        val old = live.copy(fromPublisherApi = false, episodes = listOf(live.episodes.single().copy(
            title = "Старое название", publisherPageUrl = null, inlineChapters = emptyList(),
        ), PodcastEpisode("Архив", "https://cdn.radio-t.com/rt_podcast1041.mp3", "audio/mpeg")))
        val merged = RadioTOfficial.withRecentMetadata(live, old, true)
        assertEquals(listOf("Радио-Т 1042", "Архив"), merged.episodes.map { it.title })
        val enriched = RadioTOfficial.withRecentMetadata(old, merged, false)
        assertEquals(live.episodes.single().inlineChapters, enriched.episodes.first().inlineChapters)
    }

}
