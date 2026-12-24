package com.korenskoy.yandexmusic.data.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ResponseTailTest {
    private val scope = CoroutineScope(Dispatchers.IO)

    @After fun stop() = scope.cancel()

    @Test(timeout = 5000) fun noPublicationOnTruncatedBody() {
        val published = AtomicBoolean()
        val tail = ResponseTail(byteArrayOf(1, 2).inputStream(), 3)
        tail.start(scope) { published.set(true) }
        val dst = ByteArray(4)
        assertEquals(1, tail.read(dst, 1, 1))
        assertEquals(1, tail.read(dst, 2, 2))
        assertNull(tail.read(dst, 3, 1))
        assertArrayEquals(byteArrayOf(0, 1, 2, 0), dst)
        assertFalse(published.get())
    }

    @Test(timeout = 5000) fun bytesReadBeforeIoErrorStillReachTheDecoder() {
        val error = IOException()
        val tail = ResponseTail(object : InputStream() {
            var sent = false
            override fun read(): Int {
                if (sent) throw error
                sent = true
                return 42
            }
        }, 2)
        val published = AtomicBoolean()
        tail.start(scope) { published.set(true) }
        val dst = ByteArray(2)
        assertEquals(1, tail.read(dst, 0, 2))
        assertEquals(42, dst[0].toInt())
        assertSame(error, assertThrows(IOException::class.java) { tail.read(dst, 1, 1) })
        assertFalse(published.get())
    }

    @Test(timeout = 5000) fun closeDefersCleanupUntilActiveReadReturnsAndDiscardsItsResult() {
        val reading = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val published = AtomicBoolean()
        val tail = ResponseTail(object : InputStream() {
            override fun read(): Int {
                reading.countDown()
                unblock.await(3, TimeUnit.SECONDS)
                return 42
            }
        }, 1)
        tail.start(scope) { published.set(true) }
        assertTrue(reading.await(2, TimeUnit.SECONDS))
        assertTrue(tail.deferClose { closed.countDown() })
        assertEquals(1L, closed.count)
        unblock.countDown()
        assertTrue(closed.await(2, TimeUnit.SECONDS))
        assertFalse(published.get())
        assertFalse(tail.deferClose { fail() })
    }

    @Test(timeout = 5000) fun aCancelledWorkerCannotStrandTheDecoder() {
        scope.cancel()
        val tail = ResponseTail(byteArrayOf(9).inputStream(), 1)
        tail.start(scope) { fail() }
        assertNull(tail.read(ByteArray(1), 0, 1))
        assertFalse(tail.deferClose { fail() })
    }
}
