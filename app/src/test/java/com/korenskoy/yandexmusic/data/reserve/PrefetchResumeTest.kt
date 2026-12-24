package com.korenskoy.yandexmusic.data.reserve

import android.app.Application
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.ResolvedStream
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.StreamQuality
import com.korenskoy.yandexmusic.data.player.DeliveryRoute
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.*
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PrefetchResumeTest {
    private val id = "4"
    private val length = 4_419_291
    private val edge = 867_194
    private fun track(s: String) = TrackDetailsDto(id = JsonPrimitive(s))
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun mp3() = ByteArray(length) { (it % 239).toByte() }.apply {
        "ID3".toByteArray().copyInto(this)
    }

    private class Attempt(val range: String, val from: Int) {
        val read = AtomicInteger()
        val atBoundary = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
    }

    @Test fun uninterrupted() = exercise("control", emptyList())
    @Test fun pauseAtObservedOffset() = exercise("pause", listOf(edge), holdMs = 150L)
    @Test fun pauseAtHalf() = exercise("half", listOf(length / 2))
    @Test fun threePausesAtObservedOffset() = exercise("threePauses", List(3) { edge * (it + 1) })
    @Test fun pauseOnMeteredRoute() = exercise("metered", listOf(edge), metered = true)

    // Same second cancellation, one control after HTTP headers and two before them.
    @Test fun pauseAfterRangeHeaders() = exercise("responseHeaders", listOf(edge, edge))
    @Test fun pauseBeforeRangeHeaders() = exercise("requestHeaders", listOf(edge, edge), beforeHeaders = true)
    @Test fun meteredPauseBeforeRangeHeaders() =
        exercise("meteredRequest", listOf(edge, edge), beforeHeaders = true, metered = true)

    private fun exercise(label: String, stops: List<Int>, holdMs: Long = 0L, metered: Boolean = false, beforeHeaders: Boolean = false) {
        val audio = mp3()
        val identity = digest(audio)
        val requests = CopyOnWriteArrayList<Attempt>()
        val stored = AtomicInteger()
        val failure = AtomicReference<Throwable?>()
        val server = java.net.ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))
        val delivered = CopyOnWriteArrayList<Int>()
        val serverThread = kotlin.concurrent.thread(isDaemon = true) {
            try {
                while (!server.isClosed) server.accept().use { socket ->
                    socket.soTimeout = 30000
                    val input = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                    val request = input.readLine()
                    check(request.startsWith("GET /fixture.mp3 "))
                    var validator: String? = null
                    var range = "none"
                    while (true) {
                        val h = input.readLine()
                        if (h.isEmpty()) break
                        if (h.startsWith("If-Range:", true)) validator = h.substringAfter(':').trim()
                        if (h.startsWith("Range:", true)) range = h.substringAfter(':').trim()
                    }
                    val start = if (range == "none") 0 else range.removePrefix("bytes=").removeSuffix("-").toInt()
                    if (start > 0) check(validator == "\"$identity\"")
                    val cut = stops.getOrNull(requests.size)
                    val attempt = Attempt(range, start)
                    requests.add(attempt)
                    if (beforeHeaders && requests.size == 2) {
                        // The client has sent Range and If-Range. The server sends no headers or body yet.
                        check(start == edge)
                        delivered.add(0)
                        attempt.atBoundary.complete(Unit)
                        try { check(input.read() < 0) } catch (_: java.net.SocketException) { }
                        attempt.cancelled.complete(Unit)
                        return@use
                    }
                    val stream = socket.getOutputStream()
                    val response = if (start == 0) "200 OK" else "206 Partial Content"
                    val extra = if (start == 0) "" else "Content-Range: bytes $start-" + (length - 1) + "/$length\r\n"
                    stream.write(("HTTP/1.1 $response\r\nConnection: close\r\nContent-Type: audio/mpeg\r\n" +
                        "Accept-Ranges: bytes\r\nETag: \"$identity\"\r\n" + extra +
                        "Content-Length: " + (length - start) + "\r\n\r\n").toByteArray())
                    val amount = (cut ?: length) - start
                    stream.write(audio, start, amount)
                    stream.flush()
                    delivered.add(amount)
                    if (cut != null) {
                        try { check(input.read() < 0) } catch (_: java.net.SocketException) { }
                        attempt.cancelled.complete(Unit)
                    }
                }
            } catch (e: Throwable) {
                if (!server.isClosed) failure.compareAndSet(null, e)
            }
        }
        try {
        val client = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).addInterceptor { chain ->
            val req = chain.request()
            check(req.method == "GET" && req.url.host == "example.invalid")
            val reply = chain.proceed(req.newBuilder().url("http://127.0.0.1:" + server.localPort + "/fixture.mp3").build())
            val attempt = requests.last()
            val cut = stops.getOrNull(requests.lastIndex)
            val actualBody = checkNotNull(reply.body)
            val body = object : ResponseBody() {
                private val payload = object : ForwardingSource(actualBody.source()) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        if (cut != null && attempt.from + attempt.read.get() == cut) attempt.atBoundary.complete(Unit)
                        val got = super.read(sink, byteCount)
                        if (got > 0) attempt.read.addAndGet(got.toInt())
                        return got
                    }
                }.buffer()
                override fun contentType() = actualBody.contentType()
                override fun contentLength() = actualBody.contentLength()
                override fun source() = payload
            }
            reply.newBuilder().body(body).build()
        }.build()
        val app = RuntimeEnvironment.getApplication()
        val json = Json { ignoreUnknownKeys = true }
        val reserve = RoadReserve(app, client, json)
        val mayFill = MutableStateFlow(true)
        val budget = AheadBudget()
        val route = DeliveryRoute(metered = metered, validated = true)
        val sentinel = CompletableDeferred<Unit>()
        fun job(cache: RoadReserve, readyCheck: Boolean): Job {
            val root = SupervisorJob()
            val scope = CoroutineScope(root + Dispatchers.Default + CoroutineExceptionHandler { _, cause ->
                failure.compareAndSet(null, cause)
            })
            val queue = if (readyCheck) listOf(track(id), track("5")) else (1..4).map { track(it.toString()) }
            ReserveKeeper(
                scope = scope, reserve = cache, limitMb = MutableStateFlow(100), mayFill = mayFill,
                budget = budget, route = { route }, streamNeedsTheLine = { false },
                upcoming = { queue }, moreTracks = { emptyList() },
                isDownloaded = { it == "1" || it == "2" || it == "3" },
                resolve = { which ->
                    if (which == "5") {
                        sentinel.complete(Unit)
                        null
                    } else {
                        check(which == id)
                        ResolvedStream("https://example.invalid/fixture.mp3", StreamQuality("mp3", 192))
                    }
                },
                onStored = { stored.incrementAndGet() }
            ).start()
            return root
        }
        fun partials() = checkNotNull(reserve.tempDirFor().listFiles()).filter { it.extension in setOf("part", "tmp") }
        suspend fun until(condition: () -> Boolean) = withTimeout(20_000L) {
            while (!condition()) {
                failure.get()?.let { throw it }
                delay(10L)
            }
        }
        runBlocking {
            reserve.clear()
            val worker = job(reserve, false)
            try {
                for ((i, cut) in stops.withIndex()) {
                    until { requests.getOrNull(i)?.atBoundary?.isCompleted == true }
                    assertEquals(cut, requests[i].from + requests[i].read.get())
                    val pending = partials().single().length()
                    assertFalse(reserve.has(id))
                    mayFill.value = false
                    until { requests[i].cancelled.isCompleted }
                    if (holdMs != 0L) delay(holdMs)
                    assertEquals(0, stored.get())
                    assertEquals(0L, reserve.usedBytes.value)
                    assertEquals(i + 1, requests.size)
                    assertNull(reserve.fileOf(id))
                    println("PREFETCH_ABORT label=$label attempt=$i read=$cut flushedBeforePause=$pending " +
                        "cancelled=true complete=false partials=" + partials().size)
                    mayFill.value = true
                }
                until { stored.get() > 0 }
            } finally {
                worker.cancelAndJoin()
            }
            val file = checkNotNull(reserve.fileOf(id))
            assertEquals(identity, digest(file.readBytes()))
            assertEquals(length.toLong(), reserve.usedBytes.value)
            assertEquals(1, reserve.entries.value.size)
            assertTrue(partials().isEmpty())
            val before = requests.size
            val beforeBytes = requests.sumOf { it.read.get().toLong() }
            val restored = RoadReserve(app, client, json)
            restored.awaitInitialScan()
            assertTrue(restored.has(id))
            // A second keeper re-evaluates the complete file from disk and must walk past
            // it to the sentinel, without opening a new request for the completed track.
            val checker = job(restored, true)
            try {
                until { sentinel.isCompleted }
            } finally {
                checker.cancelAndJoin()
            }
            failure.get()?.let { throw it }
            val actual = requests.map { it.read.get() }
            val received = actual.sumOf { it.toLong() }
            val overlap = received - length
            val count = checkNotNull(restored.tempDirFor().listFiles()).count { it.extension == "audio" }
            val charged = LookAhead.MOBILE_BYTES - budget.remaining()
            println("PREFETCH_SOCKET label=$label length=$length requests=" + requests.size +
                " range=" + requests.joinToString(",") { it.range } + " read=" + actual.joinToString(",") +
                " total=$received duplicate=$overlap saved=" + stored.get() + " audioFiles=$count partials=" +
                partials().size + " readyGET=" + (requests.size - before) + " readyBytes=" +
                (received - beforeBytes) + " mobileCharge=$charged sha256=$identity")
            assertEquals(delivered.toList(), actual)
            assertEquals(listOf(0) + stops, requests.map { it.from })
            assertEquals(0L, overlap)
            assertEquals(length.toLong(), received)
            assertEquals(before, requests.size)
            assertEquals(beforeBytes, received)
            assertEquals(if (metered) received else 0L, charged)
            assertEquals(1, stored.get())
            assertEquals(1, count)
            assertTrue(partials().isEmpty())
            assertEquals(identity, digest(checkNotNull(restored.fileOf(id)).readBytes()))
        }
        } finally { server.close(); serverThread.join(2000L) }
    }
}
