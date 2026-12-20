package com.korenskoy.yandexmusic.data.podcast

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.StringReader
import java.io.File

class PodcastFeedPage194Test {
    @get:Rule val folder = TemporaryFolder()
    private val url = "https://publisher.example/show"
    private fun item(id: Int) = """<item><title>Episode $id</title><guid>$id</guid><enclosure type="audio/mpeg" url="/$id.mp3"/></item>"""
    private fun rss(n: Int) = "<rss><channel><title>Show</title>" + (1..n).joinToString("") { item(it) } + "</channel></rss>"
    @Test fun legacyAudioEnclosureAndRedirectAreHttpsOrNothing() {
        val xml = """<rss><channel><item><enclosure type="audio/mpeg" url="http://publisher.example/1.mp3"/></item></channel></rss>"""
        assertEquals("https://publisher.example/1.mp3", PodcastXml.page(xml.byteInputStream(), url, 1).episodes.single().audioUrl)
        val base = PodcastNetwork.checked(url)
        assertEquals("https://cdn.example/a%20b.mp3",PodcastNetwork.secureAudioUrl(base, "http://cdn.example/a%20b.mp3"))
        for (invalid in listOf("http://127.0.0.1/x","http://192.168.1.1/x","http://user:pass@cdn.example/x","http://cdn.example:8080/x","file:///etc/hosts")) {
            assertNull(PodcastNetwork.secureAudioUrl(base,invalid))
        }
        assertNull(PodcastNetwork.resolve(base,"http://cdn.example/x")) // non-audio redirects stay strict
    }
    @Test fun smallCompleteFeedDoesNotOfferEmptyNextPage() {
        val page = PodcastXml.page(rss(3).byteInputStream(), url, 3)
        assertFalse(page.hasMore); assertEquals(3, page.episodes.size)
    }
    @Test fun firstScreenIsAvailableWithoutWaitingForCompleteResponse() {
        val input = ByteArrayInputStream((rss(31).substringBefore("</channel>") + " ".repeat(512 * 1024)).toByteArray())
        val page = PodcastXml.page(input, url, 20)
        assertTrue(page.hasMore); assertEquals(20, page.episodes.size)
        assertTrue("Should leave almost the entire archive unread", input.available() > 450 * 1024)
        assertEquals("20", page.episodes.last().guid)
    }
    @Test fun securityAndSizeLimitsAreEnforcedWithChunkedInput() {
        val guard = GuardedFeedReader(StringReader("<!DOCTYPE rss>" + rss(2)))
        assertThrows(IOException::class.java) { while (guard.read(CharArray(1)) > 0) Unit }
        val bounded = BoundedFeedInput(ByteArray(9).inputStream(), 8)
        assertThrows(IOException::class.java) { bounded.readBytes() }
        assertThrows(IOException::class.java) { PodcastXml.page("<html/>".byteInputStream(), url, 20) }
    }
    @Test fun cachedListSurvivesReopeningAndDoesNotCrossShows() = runBlocking {
        val dir = folder.newFolder()
        val feed = PodcastXml.page(rss(30).byteInputStream(),url,20)
        PodcastFeedCache(dir).put(feed)
        assertEquals(feed,PodcastFeedCache(dir).read(url))
        assertNull(PodcastFeedCache(dir).read(url + "/other"))
        File(dir,dir.list()!!.single()).writeText("broken cache")
        assertNull(PodcastFeedCache(dir).read(url))
    }
    @Test fun downloadedEpisodeMatchesPublisherAudioWhenMetadataIdChangesButNotAnotherShow() {
        val ep = PodcastEpisode("One", "https://publisher.example/1.mp3","audio/mpeg",guid="1")
        val saved = PodcastHistoryEntry(ep,url,"Show")
        val record = PodcastDownload(saved,100,100,true)
        val index = mapOf(PodcastDownloads.keyFor(saved) to record)
        assertSame(record,PodcastDownloads.find(index,saved.copy(episode=ep.copy(guid=null))))
        assertNull(PodcastDownloads.find(index,saved.copy(feedUrl=url+"/other")))
    }
}
