package com.korenskoy.yandexmusic.data.podcast

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress

class PodcastRssTest {
    private val feed = "https://publisher.example/show/feed.xml"
    private val sample = """
        <rss version="2.0" xmlns:podcast="https://podcastindex.org/namespace/1.0" xmlns:psc="http://podlove.org/simple-chapters"><channel>
          <title>Тестовая передача</title><item><title>Часть 1</title>
            <enclosure url="ep.mp3" type="audio/mpeg"/>
            <podcast:chapters url="/chapters.json" type="application/json+chapters"/>
            <podcast:transcript url="/notes.html" type="text/html"/>
            <podcast:transcript url="/words.vtt" type="text/vtt"/>
            <psc:chapters><psc:chapter start="00:02:36.200" title="Тема 2"/><psc:chapter start="00:00:00" title="Вступление"/></psc:chapters>
          </item><item><title>Повтор</title><enclosure url="ep.mp3" type="audio/mpeg"/></item>
          <item><title>Ссылка на страницу</title><enclosure url="/cover.jpg" type="image/jpeg"/></item></channel></rss>
    """.trimIndent()

    @Test fun feedReadsPlayableEnclosuresAndPublisherMetadata() {
        val f = PodcastXml.parse(sample, feed)
        val ep = f.episodes.single()
        assertEquals("Тестовая передача", f.title); assertEquals("Часть 1", ep.title)
        assertEquals("https://publisher.example/show/ep.mp3", ep.audioUrl)
        assertEquals("audio/mpeg", ep.mimeType)
        assertEquals("https://publisher.example/chapters.json", ep.chaptersUrl)
        assertEquals("https://publisher.example/words.vtt", ep.transcriptUrl)
        assertEquals("text/vtt", ep.transcriptType)
        assertEquals(listOf(0L, 156200L), ep.inlineChapters.map { it.startMs })
    }

    @Test fun acceptsOnlyMeaningfulEnclosureLengths() {
        for ((attribute, expected) in listOf(
            "178799009" to 178_799_009L, "0" to null, "-92" to null,
            "99999999999999999999999999" to null, "8 MB" to null,
        )) {
            val rss = """<rss><channel><item><title>Test</title><enclosure url="ep.mp3" type="audio/mpeg" length="$attribute"/></item></channel></rss>"""
            assertEquals(expected, PodcastXml.parse(rss, feed).episodes.single().enclosureBytes)
        }
    }

    @Test fun noMetadataIsNotInvented() {
        val item = """<item><title>Only audio</title><enclosure url="/audio.flac"/></item>"""
        val ep = PodcastXml.parse("<rss><channel>" + item + "</channel></rss>", feed).episodes.single()
        assertNull(ep.enclosureBytes); assertNull(ep.mimeType); assertNull(ep.transcriptUrl); assertNull(ep.chaptersUrl); assertTrue(ep.inlineChapters.isEmpty())
    }

    @Test fun disallowsDtdAndNonRssContainers() {
        for (doc in listOf("<!DOCTYPE rss>" + sample, "<html>" + sample + "</html>", "<rss></rss>")) {
            assertThrows(IOException::class.java) { PodcastXml.parse(doc, feed) }
        }
    }

    @Test fun ignoresNamespacedImitationsAndNestedMedia() {
        val xml = """<rss xmlns:x="https://unrelated.example"><channel><title>Real feed</title><item>
            <x:title>Not RSS title</x:title><x:chapters url="bad" type="application/json"/>
            <enclosure url="clip.opus" type="audio/ogg"/>
            <description><enclosure url="/extra.mp3"/></description>
            </item></channel></rss>"""
        val e = PodcastXml.parse(xml, feed).episodes.single()
        assertNull(e.chaptersUrl); assertNotEquals("Not RSS title", e.title)
    }

    @Test fun extractsJsonChaptersWithoutInventingTimes() {
        val data = """{"version":"1.2.0","chapters":[{"startTime":85.25,"title":"Глава"},{"startTime":0,"title":"Начало"},
          {"startTime":11,"title":"Рисунок","toc":false},{"startTime":0,"title":"Повтор"},{"startTime":-2,"title":"Ошибка"},{"title":"Без времени"}]}"""
        assertEquals(listOf(PodcastChapter(0,"Начало"),PodcastChapter(85250,"Глава")), PodcastText.chapters(data))
        assertThrows(IOException::class.java) { PodcastText.chapters("{}") }
    }

    @Test fun parsesVttAndSrtTimingPlainText() {
        val vtt = "WEBVTT\n\nNOTE an annotation\n\nfirst\n00:04.010 --> 00:06.010 align:start\n<b>Привет</b> &amp; пока\n\n"
        val srt = "1\r\n00:00:04,010 --> 00:00:06,010\r\nПривет &amp; пока\r\n"
        val expected = listOf(PodcastCue(4010,6010,"Привет & пока"))
        assertEquals(expected, PodcastText.cues(vtt, "text/vtt"))
        assertEquals(expected, PodcastText.cues(srt, "application/x-subrip"))
        assertThrows(IOException::class.java) { PodcastText.cues(srt, "text/vtt") }
        assertThrows(IOException::class.java) { PodcastText.cues(srt, "text/html") }
    }

    @Test fun publicHttpsOnlyForFeedsMediaAndRedirects() {
        val from = PodcastNetwork.checked(feed)
        assertNotNull(PodcastNetwork.resolve(from, "https://cdn.example/e.mp3"))
        for (url in listOf("http://publisher.example/e", "https://name:password@publisher.example/",
            "https://home.local/ep", "https://127.0.0.1/e", "https://[::1]/", "https://192.168.1.1/e",
            "https://publisher.example:8443/e", "file:///test", "https://198.18.1.1/")) assertNull(url, PodcastNetwork.resolve(from, url))
    }

    @Test fun acceptsPublicAndRejectsSharedOrLocalAddressAnswers() {
        s("1.1.1.1",true); s("8.8.8.8",true); s("2606:4700:4700::1111",true)
        for (ip in listOf("10.2.0.1","169.254.1.1","100.64.10.1","172.16.0.1","198.51.100.4","::1","fc00::7","fe80::a","2001:db8::1","2002::1","64:ff9b::1")) s(ip,false)
    }
    private fun s(ip: String, expect: Boolean) { assertEquals(ip, expect, PodcastNetwork.publicAddress(InetAddress.getByName(ip))) }

    @Test fun neverConnectsToLocalAnswersEvenWhenMixedWithPublic() {
        val privateAddress = InetAddress.getByName("192.168.1.1")
        val fakeIp = InetAddress.getByName("198.18.0.5")
        val valid = InetAddress.getByName("65.21.206.58")
        assertEquals(listOf(valid), PodcastNetwork.publicCandidates(listOf(privateAddress,valid,fakeIp)))
        assertThrows(java.net.UnknownHostException::class.java) { PodcastNetwork.publicCandidates(listOf(fakeIp,privateAddress)) }
        val error = assertThrows(PodcastFakeIp::class.java) { PodcastNetwork.publicCandidates(listOf(fakeIp), "podcast.example") }
        assertTrue(error.hint.contains("podcast.example")); assertTrue(error.hint.contains("Fake-IP"))
        assertFalse(assertThrows(java.net.UnknownHostException::class.java) { PodcastNetwork.publicCandidates(listOf(privateAddress)) } is PodcastFakeIp)
    }

    @Test fun rejectsOversizedOrOvernestedMetadata() {
        assertThrows(IOException::class.java) { PodcastText.chapters("[".repeat(40) + "]".repeat(40)) }
        assertThrows(IOException::class.java) { PodcastXml.parse("<rss><channel>" + "<z>".repeat(66) + "</z>".repeat(66) + "</channel></rss>", feed) }
    }
}
