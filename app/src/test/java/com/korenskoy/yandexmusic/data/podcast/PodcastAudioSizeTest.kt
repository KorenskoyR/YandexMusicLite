package com.korenskoy.yandexmusic.data.podcast

import com.korenskoy.yandexmusic.data.player.estimatePodcastBitrate
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.buffer
import okio.source
import org.junit.Assert.*
import org.junit.Test
import java.io.InputStream

class PodcastAudioSizeTest {
    private val url = "https://publisher.example/show.mp3"
    private val requests = mutableListOf<Request>()
    private fun noRead(): ResponseBody = object : InputStream() {
        override fun read(): Int = error("Metadata lookup must never request the body")
        override fun read(buf: ByteArray, offset: Int, count: Int): Int = error("Metadata lookup read audio")
    }.source().buffer().asResponseBody()
    private fun fixture(f: (Request) -> Response): OkHttpClient = OkHttpClient.Builder().addInterceptor {
        requests += it.request()
        f(it.request())
    }.build()
    private fun response(r: Request, status: Int) = Response.Builder().request(r)
        .code(status).protocol(Protocol.HTTP_1_1).message("fixture").body(noRead())

    @Test fun verifiesLengthFromHeadWithoutReadingAnyBody() {
        val c = fixture { request -> response(request, 200).header("Content-Type", "audio/mpeg")
            .header("Content-Length", "178799009").build() }
        assertEquals(178_799_009L, PodcastAudioSize.lookup(url, c))
        assertEquals("HEAD", requests.single().method)
        assertEquals("identity", requests.single().header("Accept-Encoding"))
        assertNull(requests.single().header("Range"))
    }

    @Test fun fallbackRequestsAValidatedSingleByteAndReadsOnlyHeaders() {
        val c = fixture { r -> if (r.method == "HEAD") response(r, 405).build()
            else response(r, 206).header("Content-Type", "audio/mpeg")
                .header("Content-Range", "bytes 0-0/123456789").header("Content-Length", "1").build()
        }
        assertEquals(123_456_789L, PodcastAudioSize.lookup(url, c))
        assertEquals(listOf("HEAD", "GET"), requests.map { it.method })
        assertEquals("bytes=0-0", requests.last().header("Range"))
    }

    @Test fun ignoresNonMatchingHeadersAndNeverReadsLargeUnexpectedResponse() {
        for (case in listOf("bytes 1-1/82955", "bytes 0-1/82955", "bytes 0-0/*", "bytes 0-0/0", "ignored")) {
            val c = fixture { r ->
                if (r.method == "HEAD") response(r, 200).header("Content-Type", "text/html").header("Content-Length", "100").build()
                else response(r, if (case == "ignored") 200 else 206).header("Content-Range", case)
                    .header("Content-Length", "1").build()
            }
            assertNull(PodcastAudioSize.lookup(url, c))
        }
    }

    @Test fun doesNotRetryAfterPublisherRefusesAndRejectsLocalDestination() {
        val c = fixture { response(it, 403).build() }
        assertNull(PodcastAudioSize.lookup(url, c))
        assertEquals(listOf("HEAD"), requests.map { it.method })
        assertThrows(java.io.IOException::class.java) {
            PodcastAudioSize.lookup("https://127.0.0.1/episode", c)
        }
        assertEquals(1, requests.size)
    }

    @Test fun estimateIsNotBandwidthAndDoesNotInventValues() {
        assertEquals(128_000, estimatePodcastBitrate(160000L, 10_000L))
        assertNull(estimatePodcastBitrate(null, 10_000L))
        assertNull(estimatePodcastBitrate(160000L, 0L))
        assertNull(estimatePodcastBitrate(3L, 10_000L))
    }
}
