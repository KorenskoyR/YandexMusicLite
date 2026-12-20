package com.korenskoy.yandexmusic.data.podcast

import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

internal class PodcastFakeIp(val host: String) : UnknownHostException("DNS вернул только синтетические адреса") {
    val hint = "DNS подменяет адрес " + host + " (Fake-IP). В VPN или на роутере задайте для этого домена обычный DNS-ответ (Real-IP), затем повторите."
}

internal class PodcastDocumentHttpError(val status: Int) : IOException("HTTP " + status)

/** Dedicated transport, including streamed episode audio. Never shares the music account's client. */
object PodcastNetwork {
    private val redirectCodes = setOf(301, 302, 303, 307, 308)
    private val blockedNames = listOf("localhost", "local", "internal", "home", "lan", "localdomain", "arpa", "onion")

    internal fun publicAddress(address: InetAddress): Boolean {
        val a = address.address.map { it.toInt() and 255 }
        if (a.size == 4) {
            val x = a[0]; val y = a[1]; val z = a[2]
            return !(x == 0 || x == 10 || x == 127 || x >= 224 ||
                x == 100 && y in 64..127 || x == 169 && y == 254 || x == 172 && y in 16..31 ||
                x == 192 && (y == 168 || y == 0 && (z == 0 || z == 2) || y == 88 && z == 99) ||
                x == 198 && (y in 18..19 || y == 51 && z == 100) || x == 203 && y == 0 && z == 113)
        }
        // Only native global unicast. Reject shared IPv4 transition, documentation and special space.
        if (a.size != 16 || a[0] !in 0x20..0x3f) return false
        if (a[0] == 0x20 && (a[1] == 2 || a[1] == 1 && (a[2] <= 1 || a[2] == 0xd && a[3] == 0xb8))) return false
        return !(a[0] == 0x3f && a[1] == 0xff && a[2] < 0x10)
    }

    internal fun acceptable(url: HttpUrl): Boolean {
        if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.fragment != null || url.toString().length > 8192) return false
        val h = url.host.removeSuffix(".")
        if (h.isEmpty() || '%' in h || blockedNames.any { h == it || h.endsWith("." + it) }) return false
        val ipv6 = ':' in h
        val numeric = h.all { it in '0'..'9' || it == '.' }
        if (ipv6 || numeric) {
            if (numeric && (h.split('.').size != 4 || h.split('.').any { it.isEmpty() || it.length > 3 || (it.length > 1 && it[0] == '0') || (it.toIntOrNull() ?: 256) > 255 })) return false
            return try { publicAddress(InetAddress.getByName(h)) } catch (_: UnknownHostException) { false }
        }
        return '.' in h && !h.substringAfterLast('.').all { it in '0'..'9' }
    }

    internal fun checked(url: String): HttpUrl = url.toHttpUrlOrNull()?.takeIf(::acceptable)
        ?: throw IOException("Нужен публичный HTTPS-адрес без логина и нестандартного порта")

    internal fun resolve(base: HttpUrl, raw: String?): String? {
        val link = raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= 8192 } ?: return null
        return base.resolve(link)?.takeIf(::acceptable)?.toString()
    }

    /** Public publishers sometimes still spell an enclosure or a CDN Location as http://.
     * Upgrade BEFORE opening a socket. Never send HTTP, use another port or fall back on TLS failure. */
    internal fun secureAudioUrl(base: HttpUrl, raw: String?): String? {
        val link = raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= 8192 } ?: return null
        val parsed = base.resolve(link) ?: return null
        val secure = if (parsed.scheme == "http" && parsed.port == 80)
            parsed.newBuilder().scheme("https").port(443).build() else parsed
        return secure.takeIf(::acceptable)?.toString()
    }

    internal object AudioRequest
    private object PublisherApiRequest
    private object CatalogProbeRequest

    // Mixed DNS answers can include an unusable local/synthetic IPv6 alongside public IPv4.
    // Only pass eligible addresses to the socket, including across redirect hops.
    internal fun publicCandidates(result: List<InetAddress>, host: String = ""): List<InetAddress> =
        result.filter(::publicAddress).ifEmpty {
            if (result.isNotEmpty() && result.all { address ->
                    val raw = address.address
                    raw.size == 4 && raw[0].toInt() and 255 == 198 && raw[1].toInt() and 255 in 18..19
                }) throw PodcastFakeIp(host)
            throw UnknownHostException("Адрес не является публичным")
        }

    private val publicDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            // Validate the same addresses passed to the socket, not an earlier, independent DNS lookup.
            return publicCandidates(Dns.SYSTEM.lookup(hostname), hostname)
        }
    }

    val client: OkHttpClient = OkHttpClient.Builder()
        .dns(publicDns).proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            var request = chain.request()
            val audio = request.tag(AudioRequest::class.java) == AudioRequest
            val publisherApi = request.tag(PublisherApiRequest::class.java) == PublisherApiRequest
            val catalogProbe = request.tag(CatalogProbeRequest::class.java) == CatalogProbeRequest
            if (request.method != "GET" && request.method != "HEAD") throw IOException("Недопустимый метод")
            var redirects = 0
            while (true) {
                if (!acceptable(request.url)) throw IOException("Недопустимый адрес подкаста")
                // Explicit allow-list prevents forwarding cookies, authorization or application headers.
                val outgoing = Request.Builder().url(request.url).method(request.method, null).also { builder ->
                    for (header in listOf("Range", "If-Range", "Accept", "Accept-Encoding", "User-Agent")) {
                        request.header(header)?.let { builder.header(header, it) }
                    }
                }.build()
                val response = chain.proceed(outgoing)
                if (publisherApi || response.code !in redirectCodes) return@addInterceptor response
                val next = response.use { r ->
                    if (audio) secureAudioUrl(outgoing.url, r.header("Location"))
                    else resolve(outgoing.url, r.header("Location"))
                }
                if (++redirects > (if (catalogProbe) 2 else 6) || next == null) throw IOException("Недопустимое перенаправление RSS")
                request = outgoing.newBuilder().url(next).build()
            }
            @Suppress("UNREACHABLE_CODE")
            throw IOException("Ошибка сетевого запроса")
        }.build()

    // Inherit exactly the public DNS, TLS, redirects and credential isolation of the feed client.
    internal val audioClient = client.newBuilder().readTimeout(5, TimeUnit.SECONDS).build()

    // Do not multiplex a repair request onto the very HTTP/2 connection that just stalled.
    // HTTP/1.1 remains HTTPS: same TLS trust, hostname checks, DNS and header stripping.
    internal fun recoveryClient(base: OkHttpClient): OkHttpClient = base.newBuilder()
        .connectionPool(okhttp3.ConnectionPool())
        .protocols(listOf(okhttp3.Protocol.HTTP_1_1)).build()
    internal val audioRecovery = recoveryClient(audioClient)

    internal suspend fun feedPage(url: String, limit: Int, timeoutSeconds: Long, catalogCheck: Boolean = false): PodcastFeed =
        kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            val call = client.newCall(Request.Builder().url(checked(url))
                .header("Accept", "application/rss+xml, application/xml, text/xml, */*;q=0.1")
                .apply { if (catalogCheck) tag(CatalogProbeRequest::class.java, CatalogProbeRequest) }.build())
            call.timeout().timeout(timeoutSeconds, TimeUnit.SECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: IOException) { continuation.resumeWith(Result.failure(e)) }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    try {
                        val page = response.use { r ->
                            if (!r.isSuccessful) throw PodcastDocumentHttpError(r.code)
                            PodcastXml.page(r.body.byteStream(), r.request.url.toString(), limit)
                        }
                        continuation.resumeWith(Result.success(page))
                    } catch (e: Exception) { continuation.resumeWith(Result.failure(e)) }
                }
            })
        }

    internal suspend fun confirmCatalogAudio(url: String): Boolean =
        kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            val target = checked(url)
            val call = client.newCall(Request.Builder().url(target)
                .header("Range", "bytes=0-${PodcastAudioPrefix.LIMIT - 1}")
                .header("Accept-Encoding", "identity")
                .tag(CatalogProbeRequest::class.java, CatalogProbeRequest).build())
            call.timeout().timeout(4, TimeUnit.SECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: IOException) { continuation.resumeWith(Result.failure(e)) }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    try {
                        val ok = response.use { r ->
                            if (!PodcastAudioPrefix.acceptsHeaders(r.code, r.header("Content-Range"), r.header("Content-Type"))) {
                                false
                            } else {
                                val prefix = ByteArray(PodcastAudioPrefix.LIMIT)
                                val stream = r.body.byteStream()
                                var used = 0
                                while (used < prefix.size) {
                                    val read = stream.read(prefix, used, prefix.size - used)
                                    if (read <= 0) break
                                    used += read
                                }
                                PodcastAudioPrefix.looksLikeAudio(prefix, used)
                            }
                        }
                        continuation.resumeWith(Result.success(ok))
                    } catch (e: IOException) { continuation.resumeWith(Result.failure(e)) }
                }
            })
        }

    internal suspend fun radioTMetadata(): ByteArray =
        kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            val call = client.newCall(Request.Builder().url(checked(RadioTOfficial.API))
                .header("Accept", "application/json").tag(PublisherApiRequest::class.java, PublisherApiRequest).build())
            call.timeout().timeout(5, TimeUnit.SECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: IOException) { continuation.resumeWith(Result.failure(e)) }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    try {
                        val result = response.use { r ->
                            if (!r.isSuccessful) throw PodcastDocumentHttpError(r.code)
                            if (r.body.contentLength() > RadioTOfficial.API_MAX_BYTES) throw IOException("Ответ Радио-Т слишком большой")
                            val source = r.body.source()
                            if (source.request(RadioTOfficial.API_MAX_BYTES.toLong() + 1)) throw IOException("Ответ Радио-Т слишком большой")
                            source.readByteArray()
                        }
                        continuation.resumeWith(Result.success(result))
                    } catch (e: IOException) { continuation.resumeWith(Result.failure(e)) }
                }
            })
        }

    internal fun document(url: String, limit: Int, timeoutSeconds: Long = 30): Pair<String, ByteArray> {
        val call = client.newCall(Request.Builder().url(checked(url)).build())
        call.timeout().timeout(timeoutSeconds, TimeUnit.SECONDS)
        return call.execute().use { r ->
            if (!r.isSuccessful) throw PodcastDocumentHttpError(r.code)
            if (r.body.contentLength() > limit) throw IOException("Документ слишком большой")
            val source = r.body.source()
            if (source.request(limit.toLong() + 1)) throw IOException("Документ слишком большой")
            r.request.url.toString() to source.readByteArray()
        }
    }
}
