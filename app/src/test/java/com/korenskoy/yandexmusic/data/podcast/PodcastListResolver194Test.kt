package com.korenskoy.yandexmusic.data.podcast

import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PodcastListResolver194Test {
    private val url = "https://publisher.example/show"
    private val feed = PodcastFeed("Test",url,listOf(PodcastEpisode("Ep","https://publisher.example/a.mp3",null)))
    @Test fun onlyKnownPublicListsMayUseAlternateIndex() = runBlocking {
        var requests = 0
        val index: suspend (String) -> PodcastFeed? = { requests++; feed }
        assertSame(feed, resilientPodcastList(url,true,{ feed },index))
        assertEquals(0,requests)
        assertSame(feed,resilientPodcastList(url,true,{ throw SocketTimeoutException() },index))
        assertEquals(1,requests)
        for ((target, known, error) in listOf(Triple(url,false,IOException()),
            Triple(url+"?private=1",true,SocketTimeoutException()), Triple(url,true,PodcastDocumentHttpError(403)),
            Triple(url,true,PodcastDocumentHttpError(429)))) {
            try { resilientPodcastList(target,known,{ throw error },index); fail("Unexpected fallback") }
            catch (e: IOException) { assertSame(error,e) }
        }
        assertEquals(1,requests)
    }
}
