package com.korenskoy.yandexmusic.data.podcast

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class PodcastInternationalChartTest {
    private val feed = "https://publisher.example/rss/"
    private val apple = "https://podcasts.apple.com/us/podcast/example/id"
    private val art = "https://is1-ssl.mzstatic.com/image/top.jpg"
    private val standings = """{"feed":{"country":"us","results":[
        {"id":"123","kind":"podcasts","url":"https://ignored.example/whatever"},
        {"id":"124","kind":"podcasts"},
        {"id":"125","kind":"podcasts"},
        {"id":"126","kind":"podcasts"},
        {"id":"123","kind":"podcasts"},
        {"id":"127","kind":"albums"},
        {"id":"a","kind":"podcasts"}]}}"""
    private fun show(id: Long, rss: String?, sharing: String = apple + id) =
        """{"collectionId":$id,"kind":"podcast","collectionName":"Show $id","artistName":"Host $id",
           "collectionViewUrl":"$sharing","artworkUrl600":"$art",
           "feedUrl":${rss?.let { "\"$it\"" } ?: "null"},"previewUrl":"https://ignored.example/preview"}"""

    @Test fun chartAndBatchedLookupUseExpectedStores() {
        assertEquals("https://rss.marketingtools.apple.com/api/v2/us/podcasts/top/10/podcasts.json", PodcastDirectory.chartUrl().toString())
        val url = PodcastDirectory.lookupUrl(listOf(123L, 124L))
        assertEquals("itunes.apple.com", url.host)
        assertEquals("/lookup", url.encodedPath)
        assertEquals("123,124", url.queryParameter("id"))
        assertEquals("US", url.queryParameter("country"))
        assertEquals("US", PodcastDirectory.searchUrl("science", PodcastStorefront.INTERNATIONAL).queryParameter("country"))
        assertEquals("RU", PodcastDirectory.searchUrl("наука", PodcastStorefront.RUSSIA).queryParameter("country"))
        assertThrows(IllegalArgumentException::class.java) { PodcastDirectory.lookupUrl(listOf(-1L)) }
    }

    @Test fun chartUsesExactRanksAndOnlyMatchingPublicPublisherRss() {
        val expected = mapOf(123L to 1, 124L to 2, 125L to 3, 126L to 4)
        val ranks = PodcastDirectory.chartRanks(standings)
        assertEquals(expected, ranks)
        val entries = listOf(show(900L, feed + "900"), show(126L, "https://192.168.1.1/rss"),
            show(125L, feed + "125"), show(124L, null), show(123L, feed + "123"))
        val result = PodcastDirectory.matchChart(ranks, """{"results":[${entries.joinToString()}]}""")
        assertEquals(listOf(1, 3), result.map { it.chartRank })
        assertEquals(listOf(feed + "123", feed + "125"), result.map { it.feedUrl })
        assertEquals(listOf(art, art), result.map { it.artworkUrl })
    }

    @Test fun failureDoesNotTurnOtherStoreIntoUsChart() {
        assertThrows(IOException::class.java) { PodcastDirectory.chartRanks(standings.replace("\"us\"", "\"gb\"")) }
        assertThrows(IOException::class.java) { PodcastDirectory.chartRanks("""{"error":"unavailable"}""") }
    }
}
