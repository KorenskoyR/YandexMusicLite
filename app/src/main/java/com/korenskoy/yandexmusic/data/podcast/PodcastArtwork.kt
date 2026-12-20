package com.korenskoy.yandexmusic.data.podcast

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Cache
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import okio.buffer
import okio.source
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit

/** Untrusted RSS must never use the account's image loader. The public-only transport checks
 * DNS and every redirect. Bounded HTTP and bitmap caches; no analytics or download service. */
internal object PodcastArtwork {
    private const val MAX_BYTES = 4 * 1024 * 1024
    private const val CHUNK = 8192
    private const val RADIO_T_MAX = 256 * 1024
    private val packagedEpisode = Regex("""/images/radio-t/(rt\d{1,5}\.jpg)""")
    private val rangeHeader = Regex("""bytes (\d+)-(\d+)/(\d+)""")
    private val cache by lazy { object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    } }
    private val permits = Semaphore(3)
    private val locks = Array(16) { Mutex() }
    private var http: OkHttpClient? = null
    private val radioHttp by lazy {
        PodcastNetwork.client.newBuilder().callTimeout(5, TimeUnit.SECONDS).build()
    }

    @Synchronized private fun client(context: Context) = http ?: PodcastNetwork.client.newBuilder()
        .cache(Cache(File(context.cacheDir, "rss-public-art-v1"), 24L * 1024 * 1024))
        .callTimeout(15, TimeUnit.SECONDS).build().also { http = it }

    private fun key(url: String, edge: Int) = edge.toString() + "|" + url
    fun cached(url: String?, edge: Int): Bitmap? = url?.let { cache.get(key(it,edge)) }

    /** A fast fallback while the main episode's remote art resolves; never starts I/O to the network. */
    suspend fun local(context: Context, url: String, edge: Int): Bitmap? {
        cached(url, edge)?.let { return it }
        val bitmap = packagedImage(context, PodcastNetwork.checked(url), edge)
        return bitmap?.also { cache.put(key(url, edge), it) }
    }

    private suspend fun packagedImage(context: Context, url: HttpUrl, edge: Int): Bitmap? {
        val bytes = withContext(Dispatchers.IO) { packaged(context, url) } ?: return null
        return withContext(Dispatchers.Default) { decode(bytes, edge) }
    }

    suspend fun load(context: Context, url: String, edge: Int): Bitmap? {
        val key = key(url,edge)
        cache.get(key)?.let { return it }
        return locks[(key.hashCode() and Int.MAX_VALUE) % locks.size].withLock {
            cache.get(key) ?: permits.withPermit {
                val address = PodcastNetwork.checked(url)
                val bundled = packagedImage(context, address, edge)
                val bitmap = bundled ?: run {
                    val data = if (RadioTOfficial.supportsArtwork(address)) {
                        withTimeoutOrNull(24_000L) { boundedRadioT(address) }
                            ?: throw IOException("Не удалось дочитать обложку Радио-Т")
                    } else fetch(client(context), imageRequest(address).build()) { response -> read(response, MAX_BYTES) }
                    withContext(Dispatchers.Default) { decode(data, edge) }
                }
                bitmap?.also { cache.put(key, it) }
            }
        }
    }

    internal fun packagedName(url: HttpUrl): String? {
        if (!RadioTOfficial.supportsArtwork(url)) return null
        if (url.toString() == RadioTOfficial.SERIES_ART) return "cover.png"
        return packagedEpisode.matchEntire(url.encodedPath)?.groupValues?.get(1)
    }

    private fun packaged(context: Context, url: HttpUrl): ByteArray? {
        val name = packagedName(url) ?: return null
        return try {
            context.assets.open("radio-t/$name").source().buffer().use {
                if (it.request(RADIO_T_MAX + 1L)) null else it.readByteArray()
            }
        } catch (_: IOException) { null } // Newer episode not in APK: use the publisher's URL.
    }

    private fun imageRequest(url: HttpUrl) = Request.Builder().url(url)
        .header("Accept", "image/jpeg,image/png,image/webp,image/avif")

    /**
     * A normal full response from this static host can stall mid-JPEG on some networks.
     * Each short range must have the same strong ETag and exact bounds to avoid corrupt/mixed art.
     */
    private suspend fun boundedRadioT(url: HttpUrl): ByteArray {
        var offset = 0
        var output: ByteArray? = null
        var validator: String? = null
        while (true) {
            val end = minOf(offset + CHUNK, output?.size ?: RADIO_T_MAX) - 1
            val request = imageRequest(url).header("Accept-Encoding", "identity")
                .header("Range", "bytes=$offset-$end")
                .apply { validator?.let { header("If-Range", it) } }.build()
            suspend fun segment() = fetch(radioHttp, request) { response ->
                if (response.request.url != url || response.header("Content-Encoding")?.equals("identity", true) == false) {
                    throw IOException("Неожиданный ответ сервера обложек")
                }
                if (offset == 0 && response.code == 200) return@fetch Piece(read(response, RADIO_T_MAX))
                if (response.code != 206) throw IOException("Сервер обложек не вернул запрошенный диапазон")
                val bounds = range(response.header("Content-Range"), offset, end, output?.size)
                    ?: throw IOException("Сервер обложек вернул другой диапазон")
                val tag = response.header("ETag")?.takeIf { it.length in 2..256 && it.first() == '"' && it.last() == '"' }
                    ?: throw IOException("Сервер обложек не указал версию изображения")
                if (validator != null && tag != validator) throw IOException("Изображение изменилось при загрузке")
                val data = read(response, bounds.count)
                if (data.size != bounds.count) throw IOException("Фрагмент обложки неполный")
                Piece(data, bounds.total, tag)
            }
            val next = try { segment() } catch (_: InterruptedIOException) { segment() }
            val total = next.total ?: return next.data
            val image = output ?: ByteArray(total).also { output = it }
            next.data.copyInto(image, offset)
            validator = next.tag
            offset += next.data.size
            if (offset == image.size) return image
        }
    }

    private data class Piece(val data: ByteArray, val total: Int? = null, val tag: String? = null)
    internal data class Bounds(val count: Int, val total: Int)

    internal fun range(header: String?, start: Int, end: Int, expectedTotal: Int?): Bounds? {
        val fields = rangeHeader.matchEntire(header ?: "")?.groupValues ?: return null
        val total = fields[3].toIntOrNull()?.takeIf { it in 1..RADIO_T_MAX && (expectedTotal == null || it == expectedTotal) }
            ?: return null
        val last = minOf(end, total - 1)
        if (fields[1].toIntOrNull() != start || fields[2].toIntOrNull() != last || last < start) return null
        return Bounds(last - start + 1, total)
    }

    private fun read(response: Response, limit: Int): ByteArray {
        if (!response.isSuccessful || response.body.contentLength() > limit) throw IOException("Обложка недоступна")
        val source = response.body.source()
        if (source.request(limit + 1L)) throw IOException("Обложка слишком большая")
        return source.readByteArray()
    }

    private suspend fun <T> fetch(
        client: OkHttpClient, request: Request, read: (Response) -> T
    ): T = suspendCancellableCoroutine { result ->
        val call = client.newCall(request)
        result.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = result.resumeWith(Result.failure(e))
            override fun onResponse(call: Call, response: Response) {
                try { result.resumeWith(Result.success(response.use(read))) }
                catch (e: IOException) { result.resumeWith(Result.failure(e)) }
            }
        })
    }

    internal fun sample(width: Int, height: Int, edge: Int): Int? {
        if (width !in 1..12288 || height !in 1..12288 || width.toLong() * height > 40_000_000L ||
            edge !in 128..1024) return null
        var divisor = 1
        while ((maxOf(width, height) + divisor - 1) / divisor > edge) divisor *= 2
        return divisor
    }
    private fun decode(bytes: ByteArray, edge: Int): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outMimeType !in setOf("image/jpeg", "image/png", "image/webp", "image/avif")) return null
        val divisor = sample(options.outWidth, options.outHeight, edge) ?: return null
        options.inJustDecodeBounds = false
        options.inSampleSize = divisor
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }
}
