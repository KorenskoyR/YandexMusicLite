package com.korenskoy.yandexmusic.data.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException

/** One HTTP body, one reader. A decoder may stop at the last audio sample without asking for the rest. */
internal class ResponseTail(private val input: InputStream, size: Int) {
    private val bytes = ByteArray(size)
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN") // wait/notify for the blocking Media3 reader.
    private val monitor = Object()
    private val result = CompletableDeferred<ByteArray?>()
    private val deadline = System.nanoTime() + BUDGET_NS
    @Volatile private var retained = false
    private var ready = 0
    private var consumed = 0
    private var finished = false
    private var failure: IOException? = null
    private var release: (() -> Unit)? = null

    fun start(scope: CoroutineScope, complete: (ByteArray) -> Unit) {
        scope.launch {
            try {
                pump(complete)
            } catch (e: IOException) {
                synchronized(monitor) { failure = e }
            }
        }.invokeOnCompletion {
            result.complete(null)
            val cleanup = synchronized(monitor) {
                finished = true
                monitor.notifyAll()
                release
            }
            cleanup?.invoke()
        }
    }

    private fun pump(complete: (ByteArray) -> Unit) {
        var offset = 0
        while (offset < bytes.size && System.nanoTime() < deadline) {
            if (synchronized(monitor) { release != null && !retained }) return
            val n = input.read(bytes, offset, bytes.size - offset)
            if (n <= 0) break
            offset += n
            synchronized(monitor) {
                ready = offset
                monitor.notifyAll()
            }
        }
        if (offset == bytes.size && synchronized(monitor) { release == null || retained }) {
            result.complete(bytes)
            complete(bytes)
        }
    }

    // Only an eligible cache session can detach the remainder. The timeout must never cancel playback.
    fun retain() { retained = true }

    fun retainUntilDeadline(scope: CoroutineScope, cancel: () -> Unit): Boolean {
        if (!retained) return false
        if (!result.isCompleted) scope.launch {
            delay(((deadline - System.nanoTime()) / 1_000_000L).coerceAtLeast(0))
            if (!result.isCompleted) cancel()
        }
        return true
    }

    suspend fun remainder(): ByteArray? = result.await()

    /** The normal Media3 loader waits only for bytes it requested. After the budget it owns the socket again. */
    fun read(buffer: ByteArray, offset: Int, length: Int): Int? = synchronized(monitor) {
        while (ready == consumed && !finished) {
            try {
                monitor.wait()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Interrupted reading audio")
            }
        }
        if (ready == consumed) {
            failure?.let { throw it }
            return null
        }
        val count = minOf(length, ready - consumed)
        bytes.copyInto(buffer, offset, consumed, consumed + count)
        consumed += count
        count
    }

    // OkHttp's Call.cancel is thread-safe. Response.close must never race a read of the same body.
    fun deferClose(cleanup: () -> Unit): Boolean = synchronized(monitor) {
        if (finished) return false
        release = cleanup
        true
    }

    companion object {
        const val MAX_BYTES = 96 * 1024
        private const val BUDGET_NS = 2_000_000_000L
    }
}
