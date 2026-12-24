package com.korenskoy.yandexmusic.data.reserve

import com.korenskoy.yandexmusic.data.download.CardStorage
import com.korenskoy.yandexmusic.data.network.EncrawDecryptor
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.ResolvedStream
import com.korenskoy.yandexmusic.data.player.TransferProbe
import kotlinx.coroutines.ensureActive
import okhttp3.Call
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/** One HTTP response. Only verified bytes from a prior response can precede its body. */
internal class PrefetchTransfer(
    private val target: ReservePlace,
    private val temp: File,
    private val stream: ResolvedStream,
    private val log: TransferProbe?
) {
    var retryAfterMs: Long? = null
        private set
    var interrupted = false
        private set
    var mayReusePrevious = true
        private set
    private var resumed = false

    fun checkpoint(
        previous: PrefetchPrefix?,
        id: String,
        owner: String?,
        generation: Long
    ): PrefetchPrefix? {
        val old = previous?.takeIf { mayReusePrevious && it.remainingMs() > 0 && it.file.isFile }
        if (resumed && old != null && written <= old.length) return old
        val tag = version ?: return old
        if (written >= total) return null
        if (written !in 1..PrefetchPrefix.MAX_BYTES) return old
        val size = if (target.key == null) temp.length() else CardStorage.plainLength(temp)
        if (size != written) return old
        val since = if (resumed) checkNotNull(previous).savedAt else android.os.SystemClock.elapsedRealtime()
        return PrefetchPrefix(id, owner, generation, stream.quality, previous?.resource ?: stream.url,
            tag, total, written, temp, digest.digest(), since)
    }

    var version: String? = null
        private set
    var total = -1L
        private set
    var written = 0L
        private set
    val digest: MessageDigest = MessageDigest.getInstance("SHA-256")

    suspend fun receive(
        call: Call,
        previous: PrefetchPrefix?,
        encrawKey: String?,
        active: () -> Boolean,
        reserveSpace: (Long, Long) -> Boolean,
        reserve: (Long) -> Boolean,
        quota: () -> Long,
        remainingBytes: () -> Long,
        allowChunk: (Int) -> Boolean,
        onRead: ((Int, Long, Long?) -> Unit)?
    ): Boolean {
        val context = coroutineContext
        fun stopReading(): Boolean {
            // Prevent close() from draining unwanted bytes for HTTP connection reuse.
            call.cancel()
            return false
        }
        val opened = System.nanoTime()
        return call.execute().use responseUse@{ response ->
            if (!active()) return@responseUse stopReading()
            if (response.code == 408 || response.code == 429 || response.code in 500..599) {
                retryAfterMs = response.header("Retry-After")?.let { retryDelayMs(it) }
                log?.event("deferred_http=" + response.code)
                return@responseUse stopReading()
            }
            mayReusePrevious = false
            val encoding = response.headers("Content-Encoding")
            if (encoding.any { !it.equals("identity", true) }) return@responseUse stopReading()
            val offset = when {
                response.code == 200 && response.header("Content-Range") == null -> 0L
                previous != null && previous.matches(response) -> previous.length
                else -> {
                    log?.event("invalid_response")
                    return@responseUse stopReading()
                }
            }
            resumed = offset > 0L
            mayReusePrevious = resumed
            if (previous != null && !resumed) log?.event("range_replaced")
            val body = response.body
            log?.event("range=${previous != null} http=${response.code} strong=${response.strongTag() != null} ranges=" +
                response.header("Accept-Ranges").equals("bytes", true))
            val expectedLength = if (offset > 0) checkNotNull(previous).total else body.contentLength()
            log?.opened(expectedLength, stream.quality)
            if (!reserveSpace(expectedLength, offset)) {
                log?.event("space_or_limit")
                return@responseUse stopReading()
            }
            val headerBuf = ByteArray(16)

            val rawStream = body.byteStream()
            val input = if (encrawKey != null) EncrawDecryptor.wrapInputStream(rawStream, encrawKey, offset) else rawStream
            // The enclosing Response.use owns the body and closes the source on every path.
            val bufferedFile = BufferedOutputStream(FileOutputStream(temp), WRITE_BUFFER_BYTES)
            val output = if (target.key != null) {
                BufferedOutputStream(CardStorage.encrypting(target.key, bufferedFile), WRITE_BUFFER_BYTES)
            } else {
                bufferedFile
            }
            output.use { out ->
                if (offset > 0) {
                    restore(checkNotNull(previous), out, headerBuf) { context.ensureActive() }
                    log?.event("resumed")
                }
                version = response.strongTag()
                total = expectedLength
                written = offset
                // The old file remains the rollback point until its verified replacement is flushed.
                // Encrypted output needs close() to finish, so retain that backup until checkpoint().
                if (resumed && target.key == null) releaseBackup(out, checkNotNull(previous))
                if (!copyBody(input, out, headerBuf, opened, active, reserve, quota,
                        remainingBytes, allowChunk, onRead)
                ) return@responseUse stopReading()
                out.flush()
            }
            if (expectedLength > 0L && written != expectedLength) {
                interrupted = true
                return@responseUse false
            }
            val headerSize = minOf(headerBuf.size.toLong(), written).toInt()
            if (AudioHeaderValidator.looksLikeErrorPayload(headerBuf, headerSize)) {
                return@responseUse false
            }
            if (written < AudioHeaderValidator.MIN_REAL_AUDIO_BYTES ||
                !AudioHeaderValidator.isValidAudio(headerBuf, headerSize, stream.quality.codec)
            ) {
                return@responseUse false
            }
            true
        }
    }

    private fun releaseBackup(out: OutputStream, previous: PrefetchPrefix) {
        out.flush()
        if (temp.length() == previous.length) previous.file.delete()
    }

    private fun restore(previous: PrefetchPrefix, out: OutputStream, header: ByteArray, check: () -> Unit) {
        try {
            previous.restore(target.key, out, digest, header, check)
        } catch (error: PrefetchPrefix.CorruptPrefix) {
            mayReusePrevious = false
            throw error
        }
    }

    private suspend fun copyBody(
        input: InputStream,
        out: OutputStream,
        headerBuf: ByteArray,
        opened: Long,
        active: () -> Boolean,
        reserve: (Long) -> Boolean,
        quota: () -> Long,
        remainingBytes: () -> Long,
        allowChunk: (Int) -> Boolean,
        onRead: ((Int, Long, Long?) -> Unit)?
    ): Boolean {
        val offset = written
        val expectedLength = total
        val context = coroutineContext
        var headerSize = minOf(headerBuf.size.toLong(), offset).toInt()
        val buffer = ByteArray(BUFFER_BYTES)
        while (expectedLength < 0L || written < expectedLength) {
            context.ensureActive()
            if (!active()) return false
            // An unknown length cannot be assumed complete on budget exhaustion.
            val allowed = minOf(
                remainingBytes(),
                quota() - written,
                if (expectedLength < 0L) Long.MAX_VALUE else expectedLength - written
            )
            if (allowed <= 0L) return false
            val beforeRead = System.nanoTime()
            val read = try {
                input.read(buffer, 0, minOf(buffer.size.toLong(), allowed).toInt())
            } catch (error: IOException) {
                interrupted = active()
                throw error
            }
            if (read > 0) log?.received(read)
            if (read < 0) break
            val time = System.nanoTime()
            onRead?.invoke(read, time - beforeRead, if (written == offset) (time - opened) / 1_000_000L else null)
            val keepReading = allowChunk(read)
            if (!active()) return false
            if (written + read > quota()) return false
            if (written / SPACE_CHECK_BYTES != (written + read) / SPACE_CHECK_BYTES &&
                !reserve(if (expectedLength > 0) expectedLength - written else SPACE_CHECK_BYTES)
            ) return false
            if (headerSize < headerBuf.size) {
                val take = minOf(read, headerBuf.size - headerSize)
                System.arraycopy(buffer, 0, headerBuf, headerSize, take)
                headerSize += take
            }
            out.write(buffer, 0, read)
            if (version != null) digest.update(buffer, 0, read)
            written += read
            log?.wrote(read)
            // A pause may arrive between the last read and its callback. No further
            // network work is needed once the known length has arrived. Still validate the file.
            if (!keepReading && written != expectedLength) {
                log?.event("yield_or_budget")
                return false
            }
        }
        return true
    }

    private companion object {
        const val BUFFER_BYTES = 32 * 1024
        const val WRITE_BUFFER_BYTES = 64 * 1024
        const val SPACE_CHECK_BYTES = 1024L * 1024L
    }
}

/** Retry-After accepts seconds or a GMT HTTP date. Saturate rather than wrapping a large delay. */
internal fun retryDelayMs(value: String, now: Long = System.currentTimeMillis()): Long? {
    val raw = value.trim()
    if (raw.isNotEmpty() && raw.all { it in '0'..'9' }) {
        return (raw.toLongOrNull() ?: Long.MAX_VALUE).coerceAtMost(Long.MAX_VALUE / 1000) * 1000
    }
    val format = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", java.util.Locale.US)
    format.isLenient = false
    format.timeZone = java.util.TimeZone.getTimeZone("GMT")
    val position = java.text.ParsePosition(0)
    val date = format.parse(raw, position) ?: return null
    if (position.index != raw.length) return null
    return (date.time - now).coerceAtLeast(0L)
}
