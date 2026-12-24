package com.korenskoy.yandexmusic.data.reserve

import android.app.Application
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.ResolvedStream
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.StreamQuality
import com.korenskoy.yandexmusic.data.player.DeliveryRoute
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReserveRetryTest {
    private val dispatcher = StandardTestDispatcher()
    private val scope = TestScope(dispatcher)
    private val mayFill = MutableStateFlow(true)
    private val revision = MutableStateFlow(0)
    private var queue = listOf("1", "2", "3")
    private var owner = "one"
    private var connection = DeliveryRoute(metered = true, validated = true)
    private var playerNeedsLine = false
    private val resolutions = mutableListOf<String>()
    private val saved = mutableListOf<String>()
    private val budget = AheadBudget { scope.testScheduler.currentTime }

    @After fun stop() {
        scope.cancel()
        scope.runCurrent()
    }

    private fun start(
        client: OkHttpClient = OkHttpClient(),
        resolve: suspend (String) -> ResolvedStream? = { null }
    ): RoadReserve {
        val cache = RoadReserve(RuntimeEnvironment.getApplication(), client, Json, accountId = { owner })
        runBlocking { cache.clear() }
        ReserveKeeper(
            scope = scope, reserve = cache, limitMb = MutableStateFlow(20), mayFill = mayFill,
            resolve = {
                resolutions.add(it)
                resolve(it)
            },
            streamNeedsTheLine = { playerNeedsLine },
            upcoming = { queue.map { TrackDetailsDto(id = JsonPrimitive(it)) } },
            moreTracks = { emptyList() }, isDownloaded = { false }, onStored = { saved.add(it.idString) },
            depth = { 2 }, route = { connection },
            revision = revision, budget = budget, ioDispatcher = dispatcher,
            nowMs = { scope.testScheduler.currentTime }
        ).start()
        scope.runCurrent()
        return cache
    }

    private fun tick(ms: Long) {
        scope.advanceTimeBy(ms)
        scope.runCurrent()
    }

    // The keeper uses the test clock. RoadReserve finishes its disk I/O on real workers.
    private fun until(predicate: () -> Boolean) {
        repeat(300) {
            if (predicate()) return
            Thread.sleep(5)
            tick(1_000)
        }
        assertTrue("resolutions=$resolutions saved=$saved", predicate())
    }

    @Test fun failedFirstDoesNotBlockSecondOrExpandWindow() {
        start()
        tick(1_000)
        assertEquals(listOf("1", "2"), resolutions)
        tick(898_999)
        assertEquals(listOf("1", "2"), resolutions)
        tick(1)
        assertEquals(listOf("1", "2", "1"), resolutions)
    }

    @Test fun changingQueueDuringResolutionMustNotOpenTheOldUrl() {
        var requests = 0
        val client = OkHttpClient.Builder().addInterceptor {
            requests++
            throw java.io.IOException("no longer in queue")
        }.build()
        start(client) { id ->
            if (id != "1") return@start null
            queue = listOf("2", "3")
            ResolvedStream("https://example.invalid/1", StreamQuality("mp3", 192))
        }
        until { resolutions.size >= 2 }
        assertEquals(listOf("1", "2"), resolutions)
        assertEquals(0, requests)
    }

    @Test fun changingAccountDoesNotInheritTheOldFailure() {
        start()
        assertEquals(listOf("1"), resolutions)
        owner = "two"
        revision.value++
        scope.runCurrent()
        assertEquals(listOf("1", "1"), resolutions)
    }

    @Test fun deferredTrackDoesNotReturnAfterQueueReplacement() {
        start()
        mayFill.value = false
        scope.runCurrent()
        queue = listOf("3")
        tick(900_000)
        assertEquals(listOf("1"), resolutions)
        mayFill.value = true
        scope.runCurrent()
        assertEquals(listOf("1", "3"), resolutions)
    }

    @Test fun noRetryWhileThePlayerNeedsBandwidthOrTheRouteIsRestrictedOrOutOfBudget() {
        queue = listOf("1")
        start()
        playerNeedsLine = true
        tick(900_000)
        playerNeedsLine = false
        connection = connection.copy(restricted = true)
        tick(1_000)
        connection = connection.copy(restricted = false, validated = false)
        tick(1_000)
        connection = connection.copy(validated = true)
        budget.add("other", LookAhead.MOBILE_BYTES.toInt())
        tick(1_000)
        assertEquals(listOf("1"), resolutions)
        connection = connection.copy(metered = false)
        tick(1_000)
        assertEquals(listOf("1", "1"), resolutions)
    }

    @Test fun explicitServerDelayOutlivesTheUsualQuarterHour() {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).message("not ready").protocol(Protocol.HTTP_1_1)
                .code(503).header("Retry-After", "1200").body("".toResponseBody()).build()
        }.build()
        start(client) { id ->
            if (id == "1" && resolutions.size == 1) {
                ResolvedStream("https://example.invalid/1", StreamQuality("mp3", 192))
            } else null
        }
        until { resolutions.size >= 2 }
        assertEquals(listOf("1", "2"), resolutions)
        tick(900_000)
        assertEquals(listOf("1", "2", "2"), resolutions)
        tick(300_000)
        assertEquals(listOf("1", "2", "2", "1"), resolutions)
    }

    @Test fun interruptedFirstResumesAfterSecondWithoutChargingTheSameBytesTwice() {
        val audio = ByteArray(65_536) { 17 }.apply { "ID3".toByteArray().copyInto(this) }
        val cuts = listOf(8192, 16384, audio.size)
        val starts = mutableListOf<Pair<String, Int>>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val id = request.url.pathSegments.last()
            val offset = request.header("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
            val end = if (id == "1") cuts[starts.count { it.first == "1" }] else audio.size
            starts.add(id to offset)
            if (offset > 0) assertEquals("\"v1\"", request.header("If-Range"))
            Response.Builder().request(request).message("fixture").protocol(Protocol.HTTP_1_1)
                .code(if (offset > 0) 206 else 200)
                .header("ETag", "\"v1\"")
                .apply {
                    if (offset > 0) header("Content-Range", "bytes $offset-${audio.lastIndex}/${audio.size}")
                }
                .body(object : ResponseBody() {
                    private val source = Buffer().write(audio, offset, end - offset)
                    override fun contentType() = null
                    override fun contentLength() = (audio.size - offset).toLong()
                    override fun source() = source
                })
                .build()
        }.build()
        val cache = start(client) { id -> ResolvedStream("https://example.invalid/$id", StreamQuality("mp3", 192)) }
        until { saved.size >= 2 }
        assertEquals(listOf("2", "1"), saved)
        assertEquals(listOf("1" to 0, "2" to 0, "1" to 8192, "1" to 16384), starts)
        assertEquals(2L * audio.size, LookAhead.MOBILE_BYTES - budget.remaining())
        assertEquals(2L * audio.size, cache.usedBytes.value)
        assertArrayEquals(audio, checkNotNull(cache.fileOf("1")).readBytes())
        assertFalse(cache.tempDirFor().listFiles().orEmpty().any { it.extension == "part" })
    }
}
