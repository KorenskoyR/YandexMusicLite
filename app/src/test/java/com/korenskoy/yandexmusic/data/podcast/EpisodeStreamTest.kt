package com.korenskoy.yandexmusic.data.podcast

import okhttp3.*
import com.korenskoy.yandexmusic.data.player.podcastPlaybackFailure
import com.korenskoy.yandexmusic.data.player.podcastDeniedByPublisher
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import okio.source
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.IOException
import java.net.SocketTimeoutException

class EpisodeStreamTest {
    private val url = "https://publisher.example/episode.mp3"
    private val data = ByteArray(21019) { (it % 251).toByte() }
    private fun response(request: Request, code: Int, body: ResponseBody) = Response.Builder().request(request)
        .code(code).protocol(Protocol.HTTP_1_1).message("test").body(body).header("ETag", "\"demo\"")
    private fun fixture(block: (Request) -> Response) = OkHttpClient.Builder().addInterceptor { block(it.request()) }.build()

    // No declared Content-Length, and the sender has not finished writing the episode.
    private fun stalled(after: Int): ResponseBody {
        val input = object : InputStream() {
            var offset = 0
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (offset >= after) throw SocketTimeoutException("fixture pause")
                val n = minOf(len, after - offset); data.copyInto(b, off, offset, offset+n); offset += n; return n
            }
        }
        return input.source().buffer().asResponseBody(contentLength = -1)
    }

    @Test fun fakeIpOnlyEnablesExactOfficialAudioAndUsesSamePublisherRange() {
        val audio = "https://cdn.radio-t.com/rt_podcast1041.mp3"
        var attempts = 0
        val generic = fixture { request -> throw PodcastFakeIp(request.url.host) }
        val fallback = fixture { request ->
            assertEquals(audio, request.url.toString())
            assertEquals("bytes=200-399", request.header("Range"))
            assertNull(request.header("Authorization"))
            response(request, 206, data.copyOfRange(200, 400).toResponseBody())
                .header("Content-Range", "bytes 200-399/" + data.size).build()
        }
        EpisodeStream(generic, radioVpn = { attempts++; fallback }).use { stream ->
            assertEquals(200L, stream.open(audio, 200, 200))
            val read = ByteArray(210)
            assertEquals(200, stream.read(read, 0, read.size))
            assertEquals(-1, stream.read(read, 0, read.size))
            assertArrayEquals(data.copyOfRange(200, 400), read.copyOf(200))
            for (url in listOf(
                "https://cdn.radio-t.com/other.mp3",
                "https://cdn.radio-t.com/rt_podcast1041.mp3?other=true",
                "https://cdn.radio-t.com.evil.example/rt_podcast1041.mp3",
                "https://cdn.radio-t.com/rt_podcast1041%2Emp3",
                "https://radio-t.com/rt_podcast1041.mp3",
            )) assertThrows(PodcastFakeIp::class.java) { stream.open(url, 0, -1) }
        }
        assertEquals(1, attempts)
        EpisodeStream(generic, radioVpn = { null }).use { stream ->
            assertThrows(PodcastFakeIp::class.java) { stream.open(audio, 0, -1) }
        }
        // A DNS error reached behind a redirect does not re-open the starting URL through the VPN.
        EpisodeStream(fixture { throw PodcastFakeIp("other.example") }, radioVpn = { fail("unexpected VPN"); fallback }).use {
            assertThrows(PodcastFakeIp::class.java) { it.open(audio, 0, -1) }
        }
    }

    @Test fun missingDefaultDnsCanUseExplicitVpnDnsOnlyForTheOfficialAudio() {
        val generic = fixture { request -> throw java.net.UnknownHostException(request.url.host) }
        var attempts = 0
        val fallback = fixture { request ->
            assertEquals("https://cdn.radio-t.com/rt_podcast1041.mp3", request.url.toString())
            response(request, 200, data.toResponseBody()).build()
        }
        EpisodeStream(generic, radioVpn = { attempts++; fallback }).use {
            assertEquals(data.size.toLong(), it.open("https://cdn.radio-t.com/rt_podcast1041.mp3", 0, -1))
            assertThrows(java.net.UnknownHostException::class.java) { it.open(url, 0, -1) }
        }
        assertEquals(1, attempts)
    }

    @Test fun fakeIpPathRejectsRedirectResponseAndNeverFallsThroughAgain() {
        val generic = fixture { request -> throw PodcastFakeIp(request.url.host) }
        var requests = 0
        val fallback = fixture { request ->
            requests++
            response(request, 302, ByteArray(0).toResponseBody())
                .header("Location", "https://cdn.radio-t.com/rt_podcast1042.mp3").build()
        }
        EpisodeStream(generic, radioVpn = { fallback }).use {
            val result = assertThrows(EpisodeHttpError::class.java) {
                it.open("https://cdn.radio-t.com/rt_podcast1041.mp3", 0, -1)
            }
            assertEquals(302, result.status)
        }
        assertEquals(1, requests)
    }

    @Test fun vpnResolverDoesNotRelaxOtherHostsOrPrivateAddresses() {
        fun address(raw: String) = java.net.InetAddress.getByName(raw)
        val cdn = "cdn.radio-t.com"
        for (pair in listOf("198.18.0.1" to true, "198.19.255.254" to true, "198.20.1.1" to false,
            "192.168.1.1" to false, "::1" to false, "127.0.0.1" to false)) {
            assertEquals(pair.second, RadioTVpnRoute.fakeIpv4(address(pair.first)))
        }
        assertEquals(listOf(address("198.18.0.7")), RadioTVpnRoute.vpnAddresses(cdn, listOf(address("198.18.0.7"))))
        assertEquals(listOf(address("65.21.206.58")), RadioTVpnRoute.vpnAddresses(cdn, listOf(address("65.21.206.58"), address("198.18.0.7"))))
        assertThrows(java.net.UnknownHostException::class.java) {
            RadioTVpnRoute.vpnAddresses(cdn, listOf(address("198.18.0.7"), address("192.168.1.1")))
        }
        assertThrows(java.net.UnknownHostException::class.java) {
            RadioTVpnRoute.vpnAddresses("other.example", listOf(address("198.18.0.7")))
        }
        assertThrows(PodcastFakeIp::class.java) {
            PodcastNetwork.publicCandidates(listOf(address("198.18.0.7")), cdn)
        }
    }

    @Test fun unknownLengthStartsImmediatelyWithoutClosingTheEpisodeOrWaitingForEof() {
        var calls = 0
        val s = EpisodeStream(fixture { calls++; response(it,200,stalled(32)).build() })
        s.use {
            assertEquals(-1L,it.open(url,0,-1)); val b = ByteArray(12)
            assertEquals(12,it.read(b,0,12)); assertArrayEquals(data.copyOfRange(0,12),b); assertEquals(1,calls)
        }
    }

    @Test fun resumesAtExactNextByteAfterTimeoutAndHonorsLength() {
        val ranges = mutableListOf<String?>()
        val s = EpisodeStream(fixture { r ->
            val range = r.header("Range"); ranges += range
            if (range == null) response(r,200,stalled(37)).build() else {
                val nums = range.removePrefix("bytes=").split("-")
                val first = nums[0].toInt(); val last = minOf(nums[1].toInt(),data.lastIndex)
                assertEquals("\"demo\"", r.header("If-Range"))
                response(r,206,data.copyOfRange(first,last + 1).toResponseBody())
                    .header("Content-Range","bytes $first-$last/" + data.size).build()
            }
        }) { 1_000L }
        s.use {
            it.open(url,0,-1); val out = ByteArrayOutputStream(); val b = ByteArray(727)
            while(true) { val n = it.read(b,0,b.size); if(n == -1) break; out.write(b,0,n) }
            assertArrayEquals(data,out.toByteArray()); assertEquals(listOf(null,"bytes=37-8228","bytes=8229-16420","bytes=16421-21018"),ranges)
        }
    }

    @Test fun rejectsIgnoredOrMismatchedRangeInsteadOfDownloadingPrefixAgain() {
        for (code in listOf(200,206)) {
            val s = EpisodeStream(fixture { r -> response(r,code,data.toResponseBody()).apply {
                if(code == 206) header("Content-Range","bytes 0-21018/21019")
            }.build() })
            s.use { assertThrows(IOException::class.java) { it.open(url,18000,1024) } }
        }
    }
    @Test fun returnsToLongStreamWhenTheRecoveryWindowExpires() {
        var time = 0L
        val ranges = mutableListOf<String?>()
        EpisodeStream(fixture { r ->
            val range = r.header("Range"); ranges += range
            if (range == null) response(r,200,stalled(50)).build() else {
                val parts = range.removePrefix("bytes=").split("-")
                val first = parts[0].toInt(); val last = minOf(data.lastIndex, parts[1].toIntOrNull() ?: data.lastIndex)
                response(r,206,data.copyOfRange(first,last + 1).toResponseBody())
                    .header("Content-Range", "bytes $first-$last/" + data.size).build()
            }
        }) { time }.use {
            it.open(url,0,-1); val bytes = ByteArray(8192)
            assertEquals(50,it.read(bytes,0,bytes.size)); assertEquals(8192,it.read(bytes,0,bytes.size))
            time += 16_000
            var consumed = 8242
            while(true) { val n = it.read(bytes,0,bytes.size); if(n == -1)break; consumed += n }
            assertEquals(data.size,consumed); assertEquals(listOf(null,"bytes=50-8241","bytes=8242-21018"),ranges)
        }
    }

    @Test fun publisher403StaysATypedRejectionAndDifferentEpisodeStillOpens() {
        var requests = 0
        val s = EpisodeStream(fixture { request ->
            requests++
            if (request.url.encodedPath.endsWith("/denied.mp3")) response(request, 403, "Denied".toResponseBody()).build()
            else response(request, 200, data.toResponseBody()).build()
        })
        s.use {
            val rejected = assertThrows(EpisodeHttpError::class.java) {
                it.open("https://publisher.example/denied.mp3", 0, -1)
            }
            assertEquals(403, rejected.status)
            val wrapped = IOException("Media source failed", rejected)
            assertTrue(podcastDeniedByPublisher(wrapped))
            assertTrue(podcastPlaybackFailure(wrapped, "ERROR_IO_UNSPECIFIED").contains("Попробуйте другой выпуск"))
            assertFalse(podcastDeniedByPublisher(EpisodeHttpError(503)))
            assertEquals(1, requests)
            assertEquals(data.size.toLong(), it.open(url, 0, -1))
            val bytes = ByteArray(12)
            assertEquals(12, it.read(bytes, 0, bytes.size))
            assertArrayEquals(data.copyOfRange(0, 12), bytes)
            assertEquals(2, requests)
        }
    }

    @Test fun offlineDownloadWillNotSpliceUnverifiedRangeBytes() {
        for (replacement in listOf(null, "W/\"demo\"", "\"changed\"")) {
            val client = fixture { req ->
                if (req.header("Range") == null) response(req, 200, stalled(37)).build()
                else response(req, 206, data.copyOfRange(37, 8229).toResponseBody())
                    .header("Content-Range", "bytes 37-8228/21019")
                    .removeHeader("ETag")
                    .apply { replacement?.let { header("ETag", it) } }.build()
            }
            EpisodeStream(client, requireRecoveryValidator = true).use {
                it.open(url, 0, -1)
                val bytes = ByteArray(64)
                assertEquals(37, it.read(bytes, 0, bytes.size))
                assertThrows(EpisodeUnverifiedResume::class.java) { it.read(bytes, 0, bytes.size) }
            }
        }
        assertTrue(podcastDownloadFailure(EpisodeHttpError(403)).contains("HTTP 403"))
        assertTrue(podcastDownloadFailure(SocketTimeoutException()).contains("перестал"))
        assertTrue(podcastDownloadFailure(EpisodeUnverifiedResume()).contains("тот же файл"))
    }

    @Test fun stoppingPlaybackCancelsTheOutstandingHttpCall() {
        val opening = java.util.concurrent.CountDownLatch(1)
        val unblocked = java.util.concurrent.CountDownLatch(1)
        var observed: Call? = null
        val factory = OkHttpClient.Builder().addInterceptor { chain ->
            observed = chain.call()
            opening.countDown()
            check(unblocked.await(2, java.util.concurrent.TimeUnit.SECONDS))
            if (chain.call().isCanceled()) throw IOException("cancelled")
            response(chain.request(), 200, data.toResponseBody()).build()
        }.build()
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        EpisodeStream(factory).use { stream ->
            try {
                val reading = executor.submit<Long> { stream.open(url, 0, -1) }
                assertTrue(opening.await(2, java.util.concurrent.TimeUnit.SECONDS))
                stream.cancelPending()
                assertTrue(checkNotNull(observed).isCanceled())
                unblocked.countDown()
                val error = assertThrows(java.util.concurrent.ExecutionException::class.java) {
                    reading.get(2, java.util.concurrent.TimeUnit.SECONDS)
                }
                assertTrue(error.cause is IOException)
            } finally {
                unblocked.countDown()
                executor.shutdownNow()
            }
        }
    }

    @Test fun normalPublisherUsesOnlyOneRequest() {
        var calls = 0
        EpisodeStream(fixture { calls++; response(it,200,data.toResponseBody()).build() }).use {
            assertEquals(data.size.toLong(), it.open(url,0,-1))
            val b = ByteArray(1000); var sum = 0
            while(true) { val n=it.read(b,0,b.size); if(n<0)break; sum += n }
            assertEquals(data.size,sum); assertEquals(1,calls)
        }
    }
}
