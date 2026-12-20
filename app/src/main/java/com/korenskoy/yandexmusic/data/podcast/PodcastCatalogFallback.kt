package com.korenskoy.yandexmusic.data.podcast

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Public-directory selections only, never manual or private feeds. fyyd indexes publisher
 * enclosures; it does not supply or proxy audio. No music account, cookies, or service keys. */
internal suspend fun publicEpisodes(feedUrl: String): PodcastFeed? =
    FyydPublicCatalog.lookup(feedUrl) { FyydPublicCatalog.fetch(it) }

internal object FyydPublicCatalog {
    private const val HOST = "api.fyyd.de"
    private const val LIMIT = 20
    private const val MAX_BYTES = 1024 * 1024
    private val json = Json { ignoreUnknownKeys = true }

    // Only the two hard-coded endpoints contact this client. Normal Android DNS (including
    // VPN DNS) and platform TLS, no redirects. Publisher media uses the normal media client.
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(5, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()

    @Serializable private data class Search(val status: Int = 0, val data: List<Show> = emptyList())
    @Serializable private data class Listing(val status: Int = 0, val data: Show? = null)
    @Serializable private data class Show(val id: Long = 0, val title: String = "", val xmlURL: String = "",
        val imgURL: String? = null, val episodes: List<Episode> = emptyList())
    @Serializable private data class Episode(val podcast_id: Long = 0, val title: String = "",
        val enclosure: String = "", val guid: String? = null, val content_type: String? = null,
        val imgURL: String? = null)

    private fun publicUrl(value: String?): HttpUrl? = value?.toHttpUrlOrNull()?.takeIf(PodcastNetwork::acceptable)
    private fun feed(value: String) = publicUrl(value)?.takeIf { it.query == null && value.length <= 2048 }
    private fun endpoint(path: String) = HttpUrl.Builder().scheme("https").host(HOST).addPathSegments("0.2/" + path)

    internal suspend fun lookup(raw: String, load: suspend (HttpUrl) -> String): PodcastFeed? {
        val wanted = feed(raw) ?: return null
        return try {
            val hits = json.decodeFromString<Search>(load(endpoint("search/podcast")
                .addQueryParameter("url", wanted.toString()).addQueryParameter("count", "5").build()))
            if (hits.status != 1) return null
            val id = hits.data.take(5).firstOrNull { it.id > 0 && feed(it.xmlURL) == wanted }?.id ?: return null
            val result = json.decodeFromString<Listing>(load(endpoint("podcast/episodes")
                .addQueryParameter("podcast_id", id.toString()).addQueryParameter("count", LIMIT.toString()).build()))
            val show = result.data?.takeIf { result.status == 1 && it.id == id && feed(it.xmlURL) == wanted }
                ?: return null
            val entries = show.episodes.take(LIMIT).mapNotNull { item ->
                if (item.enclosure.toHttpUrlOrNull() == null) return@mapNotNull null
                val url = PodcastNetwork.secureAudioUrl(wanted, item.enclosure) ?: return@mapNotNull null
                val mime = item.content_type?.substringBefore(";")?.trim()?.lowercase()
                if (!PodcastAudioPolicy.admits(url, mime)) return@mapNotNull null
                val title = item.title.trim().take(500)
                if (item.podcast_id != id || title.isEmpty()) return@mapNotNull null
                PodcastEpisode(title, url, mime?.take(100), guid = item.guid?.trim()?.takeIf { it.length in 1..2048 },
                    artworkUrl = publicUrl(item.imgURL)?.toString())
            }.distinctBy { it.guid ?: it.audioUrl }
            if (entries.isEmpty()) null else PodcastFeed(show.title.trim().take(500).ifBlank { wanted.host },
                raw, entries, artworkUrl = publicUrl(show.imgURL)?.toString())
        } catch (_: IOException) { null } catch (_: SerializationException) { null }
    }

    internal suspend fun fetch(url: HttpUrl): String = suspendCancellableCoroutine { result ->
        require(url.isHttps && url.host == HOST && url.port == 443 &&
            url.encodedPath in setOf("/0.2/search/podcast", "/0.2/podcast/episodes"))
        val call = client.newCall(Request.Builder().url(url).header("Accept", "application/json").build())
        result.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { result.resumeWith(Result.failure(e)) }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val text = response.use {
                        if (!it.isSuccessful) throw IOException("Каталог fyyd: HTTP " + it.code)
                        val body = it.body
                        val source = body.source()
                        if (body.contentLength() > MAX_BYTES || source.request(MAX_BYTES + 1L))
                            throw IOException("Каталог fyyd: слишком большой ответ")
                        source.readUtf8()
                    }
                    result.resumeWith(Result.success(text))
                } catch (e: IOException) { result.resumeWith(Result.failure(e)) }
            }
        })
    }
}
