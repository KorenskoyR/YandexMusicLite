package com.korenskoy.yandexmusic.data.podcast

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class PodcastDirectoryTest {
    private val link = "https://podcasts.apple.com/ru/podcast/test/id1234"
    private val rss = "https://publisher.example/show.rss"
    private fun row(feed: String? = rss, apple: String = link, kind: String = "podcast") =
        """{"kind":"$kind","collectionName":"  Тест  ","artistName":"Ведущий","collectionViewUrl":"$apple",
            "previewUrl":"https://ignored.example/preview","artworkUrl100":"https://ignored.example/image",
            "feedUrl":${feed?.let { "\"$it\"" } ?: "null"}}"""

    @Test fun onlyOpenShowsWithSafeFeedsAndAppleLinksAreReturned() {
        val rows = listOf(row(), row(), row(null), row("http://publisher.example/a.rss"),
            row("https://127.0.0.1/a"), row("https://name:password@publisher.example/a"),
            row(apple = "https://podcasts.apple.com.evil.example/podcast/id1"), row(kind = "podcast-episode"))
        assertEquals(listOf(PodcastDirectoryShow("Тест", "Ведущий", rss, link)),
            PodcastDirectory.parse("""{"resultCount":${rows.size},"results":[${rows.joinToString()}]}"""))
    }

    @Test fun unicodeAndQueryDelimitersStayInASingleEncodedTerm() {
        val title = "Наука & жизнь? #42"
        val url = PodcastDirectory.searchUrl(title)
        assertEquals("itunes.apple.com", url.host)
        assertEquals("/search", url.encodedPath)
        assertEquals(title, url.queryParameter("term"))
        assertEquals("RU", url.queryParameter("country"))
        assertNull(url.queryParameter("attribute")) // allow an author as well as a title
        assertEquals("podcast", url.queryParameter("entity"))
        assertEquals(5, url.querySize)
        assertNull(url.fragment)
    }

    @Test fun emptyResponseIsNotAServiceFailure() {
        assertTrue(PodcastDirectory.parse("""{"resultCount":0,"results":[]}""").isEmpty())
        assertThrows(IOException::class.java) { PodcastDirectory.parse("""{"error":"unavailable"}""") }
    }
}
