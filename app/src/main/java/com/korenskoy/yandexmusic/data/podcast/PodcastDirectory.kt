package com.korenskoy.yandexmusic.data.podcast

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class PodcastStorefront(internal val country: String) {
    RUSSIA("RU"),
    INTERNATIONAL("US"),
}

data class PodcastDirectoryShow(
    val title: String,
    val author: String,
    val feedUrl: String,
    val appleUrl: String,
    val artworkUrl: String? = null,
    val chartRank: Int? = null,
)

class PodcastDirectoryRateLimit : IOException("Слишком много запросов к каталогу. Попробуйте через минуту.")

/** Apple's opt-in public RSS directory. Public directory thumbnails only; no preview audio, music account or API keys. */
object PodcastDirectory {
    private const val LIMIT = 48
    private const val CHART_LIMIT = 10
    private const val DIRECTORY_HOST = "itunes.apple.com"
    private const val CHART_HOST = "rss.marketingtools.apple.com"
    private const val MAX_BYTES = 768 * 1024
    private val json = Json { ignoreUnknownKeys = true }
    private val ttl = TimeUnit.MINUTES.toNanos(15)
    private val minute = TimeUnit.MINUTES.toNanos(1)
    private val calls = ArrayDeque<Long>()
    private data class Cached(val saved: Long, val shows: List<PodcastDirectoryShow>)
    private val cache = LinkedHashMap<String, Cached>(16, 0.75f, true)

    @Serializable private data class Page(val results: List<Row>)
    @Serializable private data class Row(
        val artworkUrl600: String? = null, val artworkUrl100: String? = null,
        val kind: String? = null, val collectionName: String? = null, val collectionId: Long? = null,
        val artistName: String? = null, val feedUrl: String? = null, val collectionViewUrl: String? = null,
    )

    @Serializable private data class ChartEnvelope(val feed: ChartFeed)
    @Serializable private data class ChartFeed(val country: String, val results: List<ChartEntry>)
    @Serializable private data class ChartEntry(val id: String, val kind: String? = null)

    // The Russian home page remains a thematic selection; the international chart is Apple's US chart.
    suspend fun discover(region: PodcastStorefront = PodcastStorefront.RUSSIA): List<PodcastDirectoryShow> =
        if (region == PodcastStorefront.RUSSIA) search("наука", region) else internationalChart()

    suspend fun search(query: String, region: PodcastStorefront = PodcastStorefront.RUSSIA): List<PodcastDirectoryShow> {
        val term = query.trim()
        if (term.isEmpty()) return emptyList()
        if (term.length > 120 || term.any { it.isISOControl() }) throw IOException("Введите название до 120 символов")
        return cached("search:" + region.name + ":" + term.lowercase(Locale.ROOT)) {
            parse(fetch(searchUrl(term, region)))
        }
    }

    private suspend fun internationalChart(): List<PodcastDirectoryShow> = cached("chart:US") {
        val ranks = chartRanks(fetch(chartUrl()))
        if (ranks.isEmpty()) emptyList() else matchChart(ranks, fetch(lookupUrl(ranks.keys.toList())))
    }

    private suspend fun cached(key: String, load: suspend () -> List<PodcastDirectoryShow>): List<PodcastDirectoryShow> =
        withContext(Dispatchers.IO) {
            synchronized(cache) {
                val now = System.nanoTime()
                cache[key]?.takeIf { now - it.saved in 0 until ttl }?.let { return@withContext it.shows }
            }
            val shows = load()
            synchronized(cache) {
                cache[key] = Cached(System.nanoTime(), shows)
                if (cache.size > 16) cache.remove(cache.keys.first())
            }
            shows
        }

    private fun recordRequest() = synchronized(cache) {
        val now = System.nanoTime()
        while (calls.isNotEmpty() && now - calls.first >= minute) calls.removeFirst()
        // Budget all HTTP requests, including both legs of a chart lookup. Never loop on errors.
        if (calls.size >= 18) throw PodcastDirectoryRateLimit()
        calls.addLast(now)
    }

    // A canceled search must not keep an old call or a response body alive until its timeout.
    private suspend fun fetch(url: HttpUrl): String = suspendCancellableCoroutine { result ->
        recordRequest()
        val call = PodcastNetwork.client.newCall(Request.Builder().url(url).header("Accept", "application/json").build())
        call.timeout().timeout(15, TimeUnit.SECONDS)
        result.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { result.resumeWith(Result.failure(e)) }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val text = response.use { r ->
                        if (r.request.url.host != url.host) throw IOException("Неожиданный ответ каталога")
                        if (r.code == 429) throw PodcastDirectoryRateLimit()
                        if (!r.isSuccessful) throw IOException("Каталог Apple Podcasts: HTTP " + r.code)
                        val source = r.body.source()
                        if (r.body.contentLength() > MAX_BYTES || source.request(MAX_BYTES + 1L))
                            throw IOException("Ответ каталога слишком большой")
                        source.readUtf8()
                    }
                    result.resumeWith(Result.success(text))
                } catch (e: IOException) { result.resumeWith(Result.failure(e)) }
            }
        })
    }

    internal fun searchUrl(term: String, region: PodcastStorefront = PodcastStorefront.RUSSIA): HttpUrl = HttpUrl.Builder()
        .scheme("https").host(DIRECTORY_HOST).addPathSegment("search")
        .addQueryParameter("term", term).addQueryParameter("country", region.country)
        .addQueryParameter("media", "podcast").addQueryParameter("entity", "podcast")
        .addQueryParameter("limit", LIMIT.toString()).build()

    internal fun chartUrl(): HttpUrl = HttpUrl.Builder()
        .scheme("https").host(CHART_HOST).addPathSegments("api/v2/us/podcasts/top/10/podcasts.json").build()

    internal fun lookupUrl(ids: List<Long>): HttpUrl {
        require(ids.isNotEmpty() && ids.size <= CHART_LIMIT && ids.all { it > 0 })
        return HttpUrl.Builder().scheme("https").host(DIRECTORY_HOST).addPathSegment("lookup")
            .addQueryParameter("id", ids.joinToString(",")).addQueryParameter("country", PodcastStorefront.INTERNATIONAL.country)
            .build()
    }

    internal fun chartRanks(data: String): Map<Long, Int> {
        val chart = decode<ChartEnvelope>(data)
        if (!chart.feed.country.equals(PodcastStorefront.INTERNATIONAL.country, ignoreCase = true))
            throw IOException("Каталог вернул другой регион")
        return buildMap {
            chart.feed.results.take(CHART_LIMIT).forEachIndexed { index, row ->
                val id = row.id.toLongOrNull()?.takeIf { it > 0 }
                if (id != null && row.kind == "podcasts" && !containsKey(id)) put(id, index + 1)
            }
        }
    }

    /** Use the ranking exactly as returned, but hide exclusives with no usable publisher feed. */
    internal fun matchChart(ranks: Map<Long, Int>, lookupData: String): List<PodcastDirectoryShow> {
        val matches = decode<Page>(lookupData).results.take(LIMIT).mapNotNull { row ->
            val rank = ranks[row.collectionId ?: return@mapNotNull null] ?: return@mapNotNull null
            row.toShow()?.copy(chartRank = rank)
        }
        return matches.sortedBy { it.chartRank }.distinctBy { it.chartRank }.distinctBy { it.feedUrl }
    }

    internal fun parse(data: String): List<PodcastDirectoryShow> =
        decode<Page>(data).results.asSequence().take(LIMIT).mapNotNull { it.toShow() }.distinctBy { it.feedUrl }.toList()

    private inline fun <reified T> decode(data: String): T =
        try { json.decodeFromString<T>(data) }
        catch (e: SerializationException) { throw IOException("Некорректный ответ каталога", e) }

    private fun Row.toShow(): PodcastDirectoryShow? {
        if (kind != "podcast") return null
        val feed = feedUrl?.toHttpUrlOrNull()?.takeIf(PodcastNetwork::acceptable) ?: return null
        val store = collectionViewUrl?.toHttpUrlOrNull()?.takeIf {
            it.host == "podcasts.apple.com" && "podcast" in it.pathSegments && PodcastNetwork.acceptable(it)
        } ?: return null
        val title = collectionName.orEmpty().trim().take(240)
        if (title.isBlank()) return null
        val art = sequenceOf(artworkUrl600, artworkUrl100).filterNotNull().mapNotNull { it.toHttpUrlOrNull() }
            .firstOrNull { it.host.endsWith(".mzstatic.com") && PodcastNetwork.acceptable(it) }
        return PodcastDirectoryShow(title, artistName.orEmpty().trim().take(240), feed.toString(), store.toString(), art?.toString())
    }
}
