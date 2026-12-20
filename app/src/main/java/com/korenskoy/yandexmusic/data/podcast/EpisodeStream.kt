package com.korenskoy.yandexmusic.data.podcast

import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

internal class EpisodeHttpError(val status: Int) : IOException("HTTP " + status)
internal class EpisodeUnverifiedResume : IOException("Не удалось подтвердить, что аудиофайл на сервере не изменился")

/** Normal case: one streaming response. Only recover a stalled, resumable transfer. */
internal class EpisodeStream(
    private val calls: Call.Factory,
    private val recovery: Call.Factory = calls,
    private val requireRecoveryValidator: Boolean = false,
    private val radioVpn: (() -> Call.Factory?)? = null,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L }
) : AutoCloseable {
    private var response: Response? = null
    private var vpnCalls: Call.Factory? = null
    private val activeCall = AtomicReference<Call?>()
    private val cancelled = AtomicBoolean(false)
    private var body: InputStream? = null
    private var url = ""
    private var cursor = 0L
    private var end = Long.MAX_VALUE
    private var total: Long? = null
    private var partEnd = Long.MAX_VALUE
    private var ranged = false
    private var validator: String? = null
    private var recoverUntil = 0L
    private var probeDelay = 15_000L
    private var emptyRetries = 0
    val totalLength: Long? get() = total
    var effectiveUrl: String? = null
        private set

    fun open(url: String, position: Long, length: Long): Long {
        close()
        cancelled.set(false)
        this.url = PodcastNetwork.checked(url).toString(); cursor = position
        end = if (length < 0 || Long.MAX_VALUE - cursor < length) Long.MAX_VALUE else cursor + length
        vpnCalls = null
        total = null; ranged = false; validator = null; recoverUntil = 0; probeDelay = 15_000; emptyRetries = 0
        request(false)
        return if (end != Long.MAX_VALUE) end - cursor else -1
    }

    fun cancelPending() {
        cancelled.set(true)
        activeCall.get()?.cancel()
    }

    private fun releasePart() {
        response?.close()
        response = null
        body = null
        activeCall.set(null)
    }

    private fun request(small: Boolean) {
        releasePart()
        val limit = if (small) min(end, cursor + 8192L) else end
        val asked = cursor != 0L || limit != Long.MAX_VALUE
        val req = Request.Builder().url(url).tag(PodcastNetwork.AudioRequest::class.java, PodcastNetwork.AudioRequest).header("Accept-Encoding", "identity")
            .header("User-Agent", "MusicLite-Podcasts/1.2.1").apply {
                if (asked) header("Range", "bytes=" + cursor + "-" + if (limit == Long.MAX_VALUE) "" else (limit - 1).toString())
                if (asked) validator?.let { header("If-Range", it) }
            }.build()
        val r = try {
            execute(vpnCalls ?: if (small) recovery else calls, req)
        } catch (e: UnknownHostException) {
            // Android's default lookup can fail during a VPN DNS change. The same verified, active
            // VPN can resolve this one publisher explicitly; redirects never inherit this policy.
            if (vpnCalls != null || e is PodcastFakeIp && e.host != req.url.host ||
                !RadioTOfficial.supportsAudio(req.url)) throw e
            val vpn = radioVpn?.invoke() ?: throw e
            vpnCalls = vpn
            execute(vpn, req)
        }
        try {
            if (r.code == 416 && r.header("Content-Range") == "bytes */" + cursor) {
                end = cursor; partEnd = cursor; r.close(); activeCall.set(null); return
            }
            if (r.code != 200 && r.code != 206) throw EpisodeHttpError(r.code)
            if (!PodcastAudioPolicy.acceptsStreamType(r.header("Content-Type"))) {
                throw IOException("Издатель вернул не аудио")
            }
            if (cursor == 0L) {
                val preview = r.body.source().peek()
                if (preview.request(16) && PodcastAudioPolicy.startsWithDocument(preview.readByteArray(16))) {
                    throw IOException("Вместо аудио получен текст")
                }
            }
            val strong = r.header("ETag")?.takeIf { it.length in 2..256 && it.first() == '"' && it.last() == '"' }
            val tag = strong ?: r.header("Last-Modified").takeUnless { requireRecoveryValidator }
            if (requireRecoveryValidator && cursor > 0 && (validator == null || validator != strong)) {
                throw EpisodeUnverifiedResume()
            }
            if (validator != null && tag != null && validator != tag) throw IOException("Файл выпуска изменился")
            if (tag != null) validator = tag
            val known: Long?
            if (r.code == 206) {
                val m = CONTENT_RANGE.matchEntire(r.header("Content-Range").orEmpty()) ?: throw IOException("Некорректный диапазон")
                val first = m.groupValues[1].toLongOrNull()
                val last = m.groupValues[2].toLongOrNull()
                known = m.groupValues[3].takeIf { it != "*" }?.toLongOrNull()
                if (first != cursor || last == null || last < cursor || last == Long.MAX_VALUE ||
                    known != null && last >= known || limit != Long.MAX_VALUE && last >= limit) throw IOException("Некорректный диапазон")
                partEnd = last + 1
                ranged = true
            } else {
                if (cursor != 0L) throw IOException("Сервер не поддержал продолжение с нужного байта")
                known = r.body.contentLength().takeIf { it >= 0 }
                partEnd = known ?: Long.MAX_VALUE
                ranged = r.header("Accept-Ranges").equals("bytes", true)
            }
            if (known != null) {
                if (total != null && total != known) throw IOException("Размер выпуска изменился")
                total = known; end = min(end, known)
            }
            response = r; body = r.body.byteStream(); effectiveUrl = r.request.url.toString()
        } catch (e: Exception) { r.close(); activeCall.set(null); throw e }
    }

    private fun execute(factory: Call.Factory, request: Request): Response {
        val call = factory.newCall(request)
        activeCall.set(call)
        if (cancelled.get()) call.cancel()
        return try { call.execute() } catch (e: IOException) {
            activeCall.compareAndSet(call, null)
            throw e
        }
    }

    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (cursor < end) {
            if (body == null || cursor == partEnd) {
                request(recoverUntil > now())
                if (cursor >= end) return -1
            }
            val max = min(length.toLong(), min(partEnd, end) - cursor).toInt()
            try {
                val n = checkNotNull(body).read(buffer, offset, max)
                if (n > 0) { cursor += n; emptyRetries = 0; return n }
                if (n == -1 && partEnd == Long.MAX_VALUE) { end = cursor; return -1 }
                throw EOFException("Незавершённый ответ сервера")
            } catch (e: IOException) {
                // A server can support range requests without advertising Accept-Ranges.
                // Test support once, only after receiving part of the stream. Never re-download a prefix.
                if (cancelled.get() || cursor == 0L || (!ranged && recoverUntil > 0) || ++emptyRetries > 1 ||
                    (e !is SocketTimeoutException && e !is EOFException)) throw e
                recoverUntil = now() + probeDelay
                probeDelay = min(90_000L, probeDelay * 2)
                request(true)
            }
        }
        return -1
    }

    override fun close() { releasePart(); effectiveUrl = null }
    private companion object { val CONTENT_RANGE = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE) }
}
