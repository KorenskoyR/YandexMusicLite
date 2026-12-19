package com.korenskoy.yandexmusic.data.podcast

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/** Public HTTPS, no local addresses, credentials or application tokens. This is separate from the music API. */
internal object PublicPodcastUrls {
    private val privateSuffixes = listOf("localhost", "local", "lan", "home", "internal", "localdomain", "arpa", "onion")

    fun acceptable(url: HttpUrl): Boolean {
        if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.fragment != null || url.toString().length > 4096) return false
        val host = url.host.trimEnd('.')
        // RSS uses publisher names; accept no IP literals or single-label hosts.
        return '.' in host && !host.substringAfterLast('.').all(Char::isDigit) &&
            privateSuffixes.none { suffix -> host == suffix || host.endsWith("." + suffix) }
    }

    fun checked(raw: String): HttpUrl = raw.trim().toHttpUrlOrNull()?.takeIf(::acceptable)
        ?: throw IOException("Public HTTPS URL required")

    fun publicAddress(address: InetAddress): Boolean {
        val a = address.address.map { it.toInt() and 255 }
        if (a.size == 4) {
            val (x, y, z) = a
            return !(x == 0 || x == 10 || x == 127 || x >= 224 ||
                x == 100 && y in 64..127 || x == 169 && y == 254 || x == 172 && y in 16..31 ||
                x == 192 && (y == 168 || y == 0 && (z == 0 || z == 2) || y == 88 && z == 99) ||
                x == 198 && (y in 18..19 || y == 51 && z == 100) || x == 203 && y == 0 && z == 113)
        }
        // Native globally routed unicast only; no local, shared IPv4 transition or documentation space.
        if (a.size != 16 || a[0] !in 0x20..0x3f) return false
        if (a[0] == 0x20 && (a[1] == 2 || a[1] == 1 && (a[2] <= 1 || a[2] == 0xd && a[3] == 0xb8))) return false
        return !(a[0] == 0x3f && a[1] == 0xff && a[2] < 0x10)
    }
}

internal object PublicPodcastNetwork {
    private val feedLimit = PublicPodcastRss.MAX_BYTES.toLong()
    private val redirects = setOf(301, 302, 303, 307, 308)
    internal val client: OkHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                Dns.SYSTEM.lookup(hostname).filter(PublicPodcastUrls::publicAddress)
                    .ifEmpty { throw UnknownHostException("No public address for the publisher") }
        })
        .addInterceptor { chain ->
            var request = chain.request()
            var hops = 0
            while (true) {
                if (request.method != "GET" || !PublicPodcastUrls.acceptable(request.url)) {
                    throw IOException("Unsupported podcast request")
                }
                val outgoing = Request.Builder().url(request.url).apply {
                    // Range/identity only when requested by the media reader; RSS may use normal gzip.
                    for (header in listOf("Range", "Accept-Encoding")) {
                        request.header(header)?.let { header(header, it) }
                    }
                }.build()
                val response = chain.proceed(outgoing)
                if (response.code !in redirects) return@addInterceptor response
                val next = response.use { r ->
                    r.header("Location")?.let(outgoing.url::resolve)?.takeIf(PublicPodcastUrls::acceptable)
                }
                if (++hops > 4 || next == null) throw IOException("Unsupported podcast redirect")
                request = outgoing.newBuilder().url(next).build()
            }
            @Suppress("UNREACHABLE_CODE")
            throw IOException("Podcast request failed")
        }
        .build()

    suspend fun load(url: String): PublicPodcastFeed = suspendCancellableCoroutine { result ->
        val request = Request.Builder().url(PublicPodcastUrls.checked(url)).build()
        val call = client.newCall(request).apply { timeout().timeout(12, TimeUnit.SECONDS) }
        result.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                result.resumeWith(Result.failure(e))
            }

            override fun onResponse(call: Call, response: Response) {
                val parsed = runCatching {
                    response.use { reply ->
                        if (!reply.isSuccessful || reply.body.contentLength() > feedLimit)
                            throw IOException("Unable to load RSS feed")
                        val input = reply.body.source()
                        if (input.request(feedLimit + 1)) throw IOException("RSS feed is too large")
                        PublicPodcastRss.parse(input.readUtf8().removePrefix("\uFEFF"), reply.request.url)
                    }
                }
                result.resumeWith(parsed)
            }
        })
    }
}
