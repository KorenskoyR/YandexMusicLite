package com.korenskoy.yandexmusic.data.podcast

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class FyydPublicCatalogTest {
    private val feed = "https://feeds.example.org/Ab"
    private val search = """{"status":1,"data":[{"id":99,"xmlURL":"https://other.example/Ab"},{"id":7,"xmlURL":"$feed"}]}"""
    private fun listing(url: String = feed, id: Int = 7) = """{"status":1,"data":{"id":$id,"xmlURL":"$url","title":"My show","episodes":[
        {"title":"one","guid":"publisher-guid","enclosure":"https://cdn.example.org/file.mp3","podcast_id":7,"content_type":"audio/mpeg"},
        {"title":"duplicate","guid":"publisher-guid","enclosure":"https://cdn.example.org/file2.mp3","podcast_id":7},
        {"title":"wrong show","guid":"2","enclosure":"https://cdn.example.org/2.mp3","podcast_id":3},
        {"title":"private","enclosure":"https://127.0.0.1/a","podcast_id":7},
        {"title":"html","enclosure":"https://cdn.example.org/p","podcast_id":7,"content_type":"text/html"}
        ]}}"""
    @Test fun exactPublicFeedTwoCallsPublisherGuidAndUrl() = runBlocking {
        var requests = 0
        val show = FyydPublicCatalog.lookup(feed) { url ->
            requests++
            assertEquals("api.fyyd.de", url.host)
            if (requests == 1) {
                assertEquals(feed, url.queryParameter("url")); search
            } else {
                assertEquals("7", url.queryParameter("podcast_id")); listing()
            }
        }
        assertEquals(2, requests)
        assertEquals(feed, show!!.url)
        assertEquals("publisher-guid", show.episodes.single().guid)
        assertEquals("https://cdn.example.org/file.mp3", show.episodes.single().audioUrl)
    }
    @Test fun wrongPublisherEvenWithSameTitleCannotSubstituteAndPrivateUrlsNotSent() = runBlocking {
        for (u in listOf("https://localhost/a", feed + "?key=private", "https://foo:password@feeds.example.org/Ab"))
            assertNull(FyydPublicCatalog.lookup(u) { error("must not request") })
        var calls = 0
        assertNull(FyydPublicCatalog.lookup(feed) { calls++; search.replace(feed, feed.lowercase()) })
        assertEquals(1, calls)
        for (bad in listOf(listing(feed.lowercase()), listing(id = 8), "null")) {
            calls = 0
            assertNull(FyydPublicCatalog.lookup(feed) { if (++calls == 1) search else bad })
        }
    }
    @Test fun handlesOfflineButDoesNotSwallowCancellation() = runBlocking {
        assertNull(FyydPublicCatalog.lookup(feed) { throw java.io.IOException("offline") })
        try { FyydPublicCatalog.lookup(feed) { throw CancellationException() }; fail("cancel swallowed") }
        catch (_: CancellationException) {}
    }
}
