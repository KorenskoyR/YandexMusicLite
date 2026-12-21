package com.korenskoy.yandexmusic.data.player

import android.app.Application
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Only loopback sockets. Exercise the production HTTP adapter and retry policy without account data. */
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HostNetworkLabTest {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val payload = ByteArray(100 * 256) { (it * 31 + it / 257).toByte() }
    private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).retryOnConnectionFailure(false).build()

    private fun transfer(
        output: ByteArrayOutputStream,
        status: Int = 200,
        cutAt: Int = payload.size,
        stall: Boolean = false,
        delayMs: Long = 0,
        rateKbps: Int = 0,
        loss: Int = 0
    ) {
        val offset = output.size()
        ServerSocket(0, 1, loopback).use { server ->
            server.soTimeout = 5_000
            val responder = FutureTask {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val input = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                    val headers = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                    check(headers.first() == "GET /track HTTP/1.1")
                    if (offset > 0) check(headers.any { it.equals("Range: bytes=$offset-", true) })
                    val code = if (offset > 0) 206 else status
                    val size = if (code >= 400) 0 else payload.size - offset
                    val range = if (code == 206) "Content-Range: bytes $offset-${payload.lastIndex}/${payload.size}\r\n" else ""
                    val wire = socket.getOutputStream()
                    Thread.sleep(delayMs)
                    wire.write(("HTTP/1.1 $code Lab\r\nContent-Length: $size\r\n" + range + "Connection: close\r\n\r\n").toByteArray())
                    wire.flush()
                    if (stall) {
                        Thread.sleep(950)
                    } else if (loss > 0) {
                        relayPackets(loss, wire)
                    } else if (size > 0) {
                        val start = System.nanoTime()
                        for (pos in offset until cutAt step 1024) {
                            val count = minOf(1024, cutAt - pos)
                            if (rateKbps > 0) {
                                val due = start + (pos + count - offset) * 8_000_000L / rateKbps
                                TimeUnit.NANOSECONDS.sleep(due - System.nanoTime())
                            }
                            wire.write(payload, pos, count)
                        }
                    }
                }
            }
            Thread(responder, "http-fixture").apply { isDaemon = true }.start()
            val http = if (stall) client.newBuilder().readTimeout(450, TimeUnit.MILLISECONDS).build() else client
            val source = OkHttpStreamDataSource(http)
            val spec = DataSpec.Builder().setUri("http://127.0.0.1:${server.localPort}/track").setPosition(offset.toLong()).build()
            try {
                assertEquals((payload.size - offset).toLong(), source.open(spec))
                val bytes = ByteArray(2048)
                while (true) {
                    val count = source.read(bytes, 0, bytes.size)
                    if (count == C.RESULT_END_OF_INPUT) break
                    check(count > 0)
                    output.write(bytes, 0, count)
                }
            } finally {
                source.close()
                responder.get(8, TimeUnit.SECONDS)
            }
        }
    }

    /** Controlled loss on the upstream UDP leg only. The Android-facing HTTP leg remains reliable. */
    private fun relayPackets(loss: Int, wire: java.io.OutputStream) {
        DatagramSocket(0, loopback).use { rx ->
            rx.soTimeout = 1_000
            DatagramSocket(0, loopback).use { tx ->
                rx.connect(loopback, tx.localPort)
                tx.connect(loopback, rx.localPort)
                var discarded = 0
                repeat(100) { index ->
                    val sent = DatagramPacket(payload, index * 256, 256, loopback, rx.localPort)
                    val received = DatagramPacket(ByteArray(256), 256)
                    tx.send(sent)
                    rx.receive(received)
                    if ((index * 37 + 13) % 100 < loss) {
                        discarded++
                        Thread.sleep(15)
                        tx.send(sent)
                        rx.receive(received)
                    }
                    wire.write(received.data, 0, received.length)
                }
                check(discarded == loss)
            }
        }
    }

    private fun retry(error: IOException, count: Int) = PlaybackBuffering.PatientLoadErrors().getRetryDelayMsFor(
        LoadErrorHandlingPolicy.LoadErrorInfo(
            LoadEventInfo(0L, DataSpec.Builder().setUri("http://127.0.0.1/track").build(), 0L),
            MediaLoadData(C.DATA_TYPE_MEDIA), error, count
        )
    )

    @Test
    fun retryableStatusCodesPreserveCodeAndBoundServerRetries() {
        for (code in listOf(429, 500, 502, 503, 504)) {
            val error = assertThrows(HttpDataSource.InvalidResponseCodeException::class.java) {
                transfer(ByteArrayOutputStream(), status = code)
            }
            assertEquals(code, error.responseCode)
            assertEquals(1_000L, retry(error, 1))
            if (code >= 500) assertEquals(C.TIME_UNSET, retry(error, 4))
        }
    }

    @Test
    fun earlyEndRequiresRangeAndRestoresExactBytes() {
        for (percent in listOf(10, 50, 99)) {
            val output = ByteArrayOutputStream()
            val cut = payload.size * percent / 100
            val error = assertThrows(HttpDataSource.HttpDataSourceException::class.java) { transfer(output, cutAt = cut) }
            assertEquals(HttpDataSource.HttpDataSourceException.TYPE_READ, error.type)
            assertEquals(cut, output.size())
            assertTrue(retry(error, 1) > 0)
            transfer(output)
            assertArrayEquals(payload, output.toByteArray())
        }
    }

    @Test
    fun timeoutAfterHeadersAndDnsFailureStayDistinct() {
        val timeout = assertThrows(HttpDataSource.HttpDataSourceException::class.java) {
            transfer(ByteArrayOutputStream(), stall = true)
        }
        assertEquals(HttpDataSource.HttpDataSourceException.TYPE_READ, timeout.type)
        assertTrue(generateSequence<Throwable>(timeout) { it.cause }.any { it is SocketTimeoutException })
        val failing = client.newBuilder().dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = throw UnknownHostException(hostname)
        }).build()
        val source = OkHttpStreamDataSource(failing)
        val dns = try {
            assertThrows(HttpDataSource.HttpDataSourceException::class.java) {
                source.open(DataSpec.Builder().setUri("https://fixture.invalid/track").build())
            }
        } finally {
            source.close()
        }
        assertEquals(HttpDataSource.HttpDataSourceException.TYPE_OPEN, dns.type)
        assertTrue(generateSequence<Throwable>(dns) { it.cause }.any { it is UnknownHostException })
        assertTrue(retry(dns, 1) > 0 && retry(timeout, 1) > 0)
    }

    @Test
    fun limitedThroughputAndDelayedHeadersPreserveContent() {
        for (rate in listOf(100_000, 10_000, 1_000, 256, 64)) {
            val output = ByteArrayOutputStream()
            val start = System.nanoTime()
            transfer(output, rateKbps = rate)
            assertTrue((System.nanoTime() - start) >= payload.size * 8_000_000L / rate)
            assertArrayEquals(payload, output.toByteArray())
        }
        for (latency in listOf(500L, 1_000L, 2_000L, 3_000L)) {
            val output = ByteArrayOutputStream()
            val start = System.nanoTime()
            transfer(output, delayMs = latency)
            assertTrue(System.nanoTime() - start >= latency * 1_000_000)
            assertArrayEquals(payload, output.toByteArray())
        }
    }

    @Test
    fun upstreamLossWithRetransmissionDoesNotCorruptBytes() {
        for (loss in listOf(1, 5, 10, 30)) {
            val output = ByteArrayOutputStream()
            transfer(output, loss = loss)
            assertArrayEquals(payload, output.toByteArray())
        }
    }
}
