package com.korenskoy.yandexmusic.data.reserve

import android.app.Application
import com.korenskoy.yandexmusic.data.download.CardStorage
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.ResolvedStream
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.StreamQuality
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PrefetchValidationTest {
    private val source = ByteArray(100_001) { it.toByte() }.apply { "ID3".toByteArray().copyInto(this) }
    private val key = ByteArray(32) { it.toByte() }
    private val item = TrackDetailsDto(id = JsonPrimitive("42"))
    private val stream = ResolvedStream("https://example.invalid/a", StreamQuality("mp3", 192))
    private var owner = "one"
    private val starts = mutableListOf<Int>()
    private val resources = mutableListOf<String>()
    private var tag: String? = "\"v1\""
    private var reply = "normal"
    private fun cache(drive: Boolean = false): RoadReserve {
        val app = RuntimeEnvironment.getApplication()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val range = request.header("Range")
            val start = range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
            starts.add(start)
            resources.add(request.url.encodedPath)
            if (start > 0) assertEquals("\"v1\"", request.header("If-Range"))
            val offset = if (reply == "replace") 0 else start
            val body = source.copyOfRange(offset, source.size)
            if (reply == "replace") body[999] = 100
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(if (reply == "416") 416 else if (offset > 0) 206 else 200)
                .apply {
                    tag?.let { header("ETag", it) }
                    if (offset > 0) header("Content-Range", "bytes " +
                        (if (reply == "wrong") 0 else offset) + "-100000/" + (if (reply == "total") 100002 else 100001))
                }.body(body.toResponseBody()).build()
        }.build()
        return RoadReserve(app, client, Json, MutableStateFlow(drive), { owner }) {
            ReservePlace(File(app.filesDir, "prefixCard"), key)
        }
    }

    private suspend fun interrupt(cache: RoadReserve) {
        cache.clear()
        assertFalse(cache.store(item, stream, allowChunk = { false }) { false })
        assertNull(cache.fileOf("42"))
        assertTrue(cache.entries.value.isEmpty())
        assertTrue(cache.tryAcquireWrite("42"))
        cache.releaseWrite("42")
    }

    @Test fun yieldingAtTheFinalBytePublishesValidatedAudio() = runBlocking {
        val cache = cache()
        cache.clear()
        var received = 0
        assertTrue(cache.store(item, stream, allowChunk = {
            received += it
            received < source.size
        }) { false })
        assertEquals(source.size, received)
        assertArrayEquals(source, cache.fileOf("42")!!.readBytes())
        assertEquals(1, starts.size)
    }

    @Test fun aNewCdnLinkDoesNotReceiveThePreviousValidator() = runBlocking {
        val cache = cache()
        interrupt(cache)
        val renewed = stream.copy(url = "https://mirror.invalid/new")
        assertTrue(cache.store(item, renewed, resumeOriginal = true) { false })
        assertEquals(listOf("/a", "/a"), resources)
        assertTrue(starts.last() > 0)
        assertArrayEquals(source, cache.fileOf("42")!!.readBytes())
    }

    @Test fun encryptedDriveResumesAndKeepsPlaintextOffTheDrive() = runBlocking {
        val cache = cache(true)
        interrupt(cache)
        val part = cache.tempDirFor().listFiles()!!.single { it.extension == "part" }
        assertFalse(part.readBytes().take(16) == source.take(16))
        val remaining = source.size - CardStorage.plainLength(part)
        assertTrue(cache.store(item, stream, remainingBytes = { remaining }) { false })
        assertTrue(starts.last() > 0)
        assertArrayEquals(source, CardStorage.decryptingStream(key, cache.fileOf("42")!!).use { it.readBytes() })
    }

    @Test fun fullResponseReplacesPrefixWithNoExtraGet() = runBlocking {
        val cache = cache()
        interrupt(cache)
        tag = "\"v2\""
        reply = "replace"
        assertTrue(cache.store(item, stream) { false })
        assertEquals(2, starts.size)
        assertTrue(starts.last() > 0)
        assertArrayEquals(source.clone().apply { this[999] = 100 }, cache.fileOf("42")!!.readBytes())
    }

    @Test fun invalidPartialResponsesAreNeverPublished() = runBlocking {
        val cache = cache()
        for (scenario in listOf("416", "wrong", "total", "tag", "missing", "weak", "corrupt")) {
            tag = "\"v1\""
            reply = "normal"
            interrupt(cache)
            reply = scenario
            when (scenario) {
                "tag" -> tag = "\"v2\""
                "missing" -> tag = null
                "weak" -> tag = "W/\"v1\""
                "corrupt" -> cache.tempDirFor().listFiles()!!.single { it.extension == "part" }.let {
                    it.writeBytes(it.readBytes().apply { this[42]++ })
                }
            }
            assertFalse(scenario, cache.store(item, stream) { false })
            assertTrue(starts.last() > 0)
            assertFalse(cache.has("42"))
        }
    }

    @Test fun policyAndIdentityChangesInvalidatePartialAudio() = runBlocking {
        val cache = cache()
        for (scenario in listOf("clear", "owner", "quality", "limit", "url", "format", "weak", "noTag")) {
            cache.updatePrefetchPolicy(200_000, false)
            tag = when (scenario) {
                "weak" -> "W/\"v1\""
                "noTag" -> null
                else -> "\"v1\""
            }
            interrupt(cache)
            when (scenario) {
                "clear" -> cache.clear()
                "owner" -> owner = "two"
                "quality" -> cache.updatePrefetchPolicy(200_000, true)
                "limit" -> {
                    cache.updatePrefetchPolicy(50_000, false)
                    cache.updatePrefetchPolicy(200_000, false)
                }
            }
            val next = when (scenario) {
                "url" -> stream.copy(url = stream.url + "b")
                "format" -> stream.copy(quality = StreamQuality("mp3", 320))
                else -> stream
            }
            assertTrue(cache.store(item, next) { false })
            assertEquals(scenario, 0, starts.last())
            assertArrayEquals(source, cache.fileOf("42")!!.readBytes())
        }
    }

    @Test fun retryAfterUsesServerTimeAndDoesNotOverflow() {
        assertEquals(120_000L, retryDelayMs("120"))
        assertEquals(5_000L, retryDelayMs("Thu, 01 Jan 1970 00:00:09 GMT", 4_000))
        assertEquals(0L, retryDelayMs("Thu, 01 Jan 1970 00:00:09 GMT", 10_000))
        assertNull(retryDelayMs("-2"))
        assertNull(retryDelayMs("Thu, 01 Jan 1970 00:00:09 GMT invalid"))
        assertTrue(checkNotNull(retryDelayMs("9".repeat(32))) > PrefetchPrefix.LIFETIME_MS)
    }

    @Test fun cancellationBeforeOpenAndAnExactFitDoNotChargeThePrefixTwice() = runBlocking {
        val cache = cache()
        interrupt(cache)
        val part = cache.tempDirFor().listFiles()!!.single { it.extension == "part" }
        val offset = part.length()
        val quota = source.size.toLong()
        cache.updatePrefetchPolicy(quota, false)
        assertFalse(cache.store(item, stream, remainingBytes = { 0L }) { false })
        assertEquals(1, starts.size)
        assertTrue(part.isFile)
        assertTrue(cache.store(item, stream, remainingBytes = { quota - offset },
            putLimits = { Triple(quota, emptySet(), emptySet()) }) { false })
        assertEquals(offset.toInt(), starts.last())
        assertEquals(quota, cache.usedBytes.value)
        assertArrayEquals(source, cache.fileOf("42")!!.readBytes())
        assertFalse(part.exists())
    }

    @Test fun expiredOrCorruptPrefixIsNotRevived() = runBlocking {
        val cache = cache()
        interrupt(cache)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(
            java.time.Duration.ofMillis(PrefetchPrefix.LIFETIME_MS)
        )
        assertTrue(cache.store(item, stream) { false })
        assertEquals(0, starts.last())
        interrupt(cache)
        val part = cache.tempDirFor().listFiles()!!.single { it.extension == "part" }
        part.writeBytes(part.readBytes().apply { this[42]++ })
        assertFalse(cache.store(item, stream) { false })
        assertFalse(part.exists())
        assertTrue(cache.store(item, stream) { false })
        assertEquals(0, starts.last())
        assertArrayEquals(source, cache.fileOf("42")!!.readBytes())
    }
}
