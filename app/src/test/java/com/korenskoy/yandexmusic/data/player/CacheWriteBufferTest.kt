package com.korenskoy.yandexmusic.data.player

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class CacheWriteBufferTest {
    @Test
    fun tinyReusedSamplesAndFinalPartialBlockRemainIntact() {
        val writer = CacheWriteBuffer()
        val src = ByteArray(260)
        val expected = ByteArrayOutputStream()
        repeat(4000) {
            src.fill(it.toByte())
            assertTrue(writer.offer(src, 2, 256))
            expected.write(src, 2, 256)
        }
        src.fill(0)
        assertTrue(writer.finish())
        val actual = ByteArrayOutputStream()
        while (true) actual.write(writer.chunks.tryReceive().getOrNull() ?: break)
        assertArrayEquals(expected.toByteArray(), actual.toByteArray())
        assertTrue(writer.chunks.tryReceive().isClosed)
    }

    @Test
    fun stalledConsumerCannotCauseUnboundedBuffering() {
        val writer = CacheWriteBuffer()
        assertTrue(writer.offer(ByteArray(CacheWriteBuffer.MAX_QUEUED_BYTES), 0, CacheWriteBuffer.MAX_QUEUED_BYTES))
        val next = ByteArray(CacheWriteBuffer.BLOCK_BYTES)
        assertFalse(writer.offer(next, 0, next.size))
        writer.abort()
        assertTrue(writer.chunks.tryReceive().isClosed)
    }

    @Test
    fun failedTailFlushRejectsTheEntireCapture() {
        val writer = CacheWriteBuffer()
        val data = ByteArray(CacheWriteBuffer.MAX_QUEUED_BYTES + 1)
        assertTrue(writer.offer(data, 0, data.size))
        assertFalse(writer.finish())
        writer.abort()
    }
}
