package com.korenskoy.yandexmusic.data.reserve

import com.korenskoy.yandexmusic.data.download.CardStorage
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.StreamQuality
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest

/** Only the audio prefix lives on disk. A process restart discards the file during the index scan. */
internal class PrefetchPrefix(
    val id: String,
    val owner: String?,
    val generation: Long,
    val quality: StreamQuality,
    val resource: String,
    val etag: String,
    val total: Long,
    val length: Long,
    val file: File,
    private val digest: ByteArray,
    val savedAt: Long = android.os.SystemClock.elapsedRealtime()
) {
    fun remainingMs(now: Long = android.os.SystemClock.elapsedRealtime()): Long =
        (LIFETIME_MS - (now - savedAt)).coerceIn(0L, LIFETIME_MS)

    fun request(builder: Request.Builder) {
        builder.header("Range", "bytes=$length-").header("If-Range", etag)
    }

    fun matches(response: Response): Boolean {
        if (response.code != 206 || response.strongTag() != etag) return false
        if (response.body.contentLength() != total - length) return false
        val range = response.headers("Content-Range").singleOrNull() ?: return false
        return range == "bytes $length-${total - 1}/$total"
    }

    // Re-encrypt into a fresh file on removable storage. Never append plaintext or reuse an IV.
    fun restore(key: ByteArray?, out: OutputStream, running: MessageDigest, header: ByteArray, checkActive: () -> Unit) {
        val verify = MessageDigest.getInstance("SHA-256")
        val source = if (key == null) file.inputStream() else CardStorage.decryptingStream(key, file)
        source.use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var copied = 0L
            while (copied < length) {
                checkActive()
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), length - copied).toInt())
                if (count <= 0) throw CorruptPrefix()
                if (copied < header.size) {
                    buffer.copyInto(header, copied.toInt(), 0, minOf(count, header.size - copied.toInt()))
                }
                out.write(buffer, 0, count)
                verify.update(buffer, 0, count)
                running.update(buffer, 0, count)
                copied += count
            }
            if (!MessageDigest.isEqual(verify.digest(), digest)) throw CorruptPrefix()
        }
    }

    class CorruptPrefix : IOException("Invalid prefetch prefix")

    companion object {
        const val LIFETIME_MS = 15 * 60_000L
        const val MAX_BYTES = 64L * 1024 * 1024
    }
}

internal fun Response.strongTag(): String? = headers("ETag").singleOrNull()?.takeIf { tag ->
    tag.length in 3..512 && tag.first() == '"' && tag.last() == '"' &&
        tag.substring(1, tag.lastIndex).all { it.code in 33..126 && it != '"' }
}
