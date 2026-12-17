package com.korenskoy.yandexmusic.data.censor

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.di.UpdateClient
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

/**
 * Provides uncensored original versions of tracks and LRC lyrics from community multi-source indexes
 * (FkCensorData + FckCensorDataAdditional + YM-Liberty) with jsDelivr CDN mirror fallback and
 * 3-tier matching (`idString` -> `realId` -> normalized `(artist, title, durationMs ±6s)`).
 *
 * All requests strictly use the unauthenticated [UpdateClient] so Yandex OAuth tokens never leave Yandex domains.
 */
@Singleton
class CensorBypassRepository internal constructor(
    private val context: Context?,
    private val okHttpClient: OkHttpClient?,
    private val json: Json,
    val enabled: StateFlow<Boolean>,
    private val diskCacheFile: File?,
    private val lyricsCacheDir: File?,
    private val indexSources: List<String> = DEFAULT_INDEX_SOURCES
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        @UpdateClient okHttpClient: OkHttpClient,
        json: Json,
        settingsRepository: SettingsRepository
    ) : this(
        context = context,
        okHttpClient = okHttpClient,
        json = json,
        enabled = settingsRepository.censorBypassEnabled.stateIn(
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
            SharingStarted.Eagerly,
            true
        ),
        diskCacheFile = File(context.filesDir, INDEX_FILE_NAME),
        lyricsCacheDir = File(context.cacheDir, LYRICS_DIR_NAME),
        indexSources = DEFAULT_INDEX_SOURCES
    )

    internal data class TrackMeta(
        val id: String,
        val durationMs: Long? = null,
        val title: String? = null,
        val artists: List<String> = emptyList()
    )

    internal data class Index(
        val audioUrls: Map<String, String> = emptyMap(),
        val lyricsUrls: Map<String, String> = emptyMap(),
        val allAudioUrls: Map<String, List<String>> = emptyMap(),
        val metaById: Map<String, TrackMeta> = emptyMap(),
        val idsByMetaKey: Map<String, List<String>> = emptyMap()
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private val etags = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val sourceRawByUrl = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val sourceIndexByUrl = java.util.concurrent.ConcurrentHashMap<String, Index>()
    private val prefs by lazy { context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    @Volatile
    private var index = Index()

    private val _trackCount = MutableStateFlow(0)
    val trackCount: StateFlow<Int> = _trackCount.asStateFlow()

    private val _lastUpdatedAtMs = MutableStateFlow(0L)
    val lastUpdatedAtMs: StateFlow<Long> = _lastUpdatedAtMs.asStateFlow()

    init {
        if (diskCacheFile != null && okHttpClient != null) {
            scope.launch {
                loadFromDisk()
                delay(INITIAL_SYNC_DELAY_MS)
                while (isActive) {
                    if (!enabled.value) {
                        enabled.filter { it }.first()
                        continue
                    }
                    val elapsed = System.currentTimeMillis() - _lastUpdatedAtMs.value
                    if (index.audioUrls.isNotEmpty() && elapsed in 0 until SYNC_INTERVAL_MS) {
                        delay(SYNC_INTERVAL_MS - elapsed)
                        continue
                    }
                    try {
                        refreshNow()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                        Log.w(TAG, "Background index sync failed", e)
                    }
                    delay(SYNC_INTERVAL_MS)
                }
            }
        }
    }

    private fun loadFromDisk() {
        val file = diskCacheFile ?: return
        if (!file.isFile || file.length() == 0L) return
        val raw = runCatching { file.readText() }.getOrNull() ?: return
        val restoredSources = parseStoredSourcesV2(raw, json)
        val parsed = if (restoredSources != null) {
            sourceRawByUrl.clear()
            sourceIndexByUrl.clear()
            for ((url, body) in restoredSources) {
                val part = parseIndex(body, json)
                if (part.audioUrls.isNotEmpty() || part.lyricsUrls.isNotEmpty()) {
                    sourceRawByUrl[url] = body
                    sourceIndexByUrl[url] = part
                }
            }
            val ordered = indexSources.mapNotNull { sourceIndexByUrl[it] } +
                sourceIndexByUrl.filterKeys { it !in indexSources }.values
            mergeIndices(ordered)
        } else {
            parseStoredPayload(raw, json)
        }
        if (parsed.audioUrls.isEmpty()) return
        prefs?.all?.forEach { (k, v) ->
            if (k.startsWith(KEY_ETAG_PREFIX) && v is String && v.isNotBlank()) {
                etags[k.removePrefix(KEY_ETAG_PREFIX)] = v
            }
        }
        index = parsed
        _trackCount.value = parsed.audioUrls.size
        _lastUpdatedAtMs.value = prefs?.getLong(KEY_LAST_UPDATED_MS, file.lastModified()) ?: file.lastModified()
    }

    /** Seeds an in-memory index directly (for unit tests). */
    internal fun setIndexForTest(newIndex: Index) {
        index = newIndex
        _trackCount.value = newIndex.audioUrls.size
    }

    private sealed interface FetchResult {
        data class Body(val content: String) : FetchResult
        data object NotModified : FetchResult
        data object Failed : FetchResult
    }

    suspend fun refreshNow(): Boolean = withContext(Dispatchers.IO) {
        val client = okHttpClient ?: return@withContext false
        syncMutex.withLock {
            var anyUpdated = false
            var anyNotModified = false
            for (url in indexSources) {
                val hasCachedPart = sourceIndexByUrl.containsKey(url)
                when (val outcome = fetchWithMirrorFallback(client, url, hasCachedPart)) {
                    is FetchResult.Body -> {
                        val parsed = parseIndex(outcome.content, json)
                        if (parsed.audioUrls.isNotEmpty() || parsed.lyricsUrls.isNotEmpty()) {
                            sourceRawByUrl[url] = outcome.content
                            sourceIndexByUrl[url] = parsed
                            anyUpdated = true
                        }
                    }
                    FetchResult.NotModified -> anyNotModified = true
                    FetchResult.Failed -> Unit // Keep previously cached part for this source
                }
            }
            if (!anyUpdated) {
                if (anyNotModified && index.audioUrls.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    prefs?.edit { putLong(KEY_LAST_UPDATED_MS, now) }
                    _lastUpdatedAtMs.value = now
                    return@withLock true
                }
                return@withLock false
            }
            val orderedParts = indexSources.mapNotNull { sourceIndexByUrl[it] }
            val merged = mergeIndices(orderedParts)
            if (merged.audioUrls.isEmpty()) return@withLock false

            diskCacheFile?.let { target ->
                runCatching {
                    target.parentFile?.mkdirs()
                    val sourcesObj = JsonObject(
                        indexSources.mapNotNull { u -> sourceRawByUrl[u]?.let { u to JsonPrimitive(it) } }.toMap()
                    )
                    val envelope = JsonObject(mapOf("v" to JsonPrimitive(2), "sources" to sourcesObj))
                    val encoded = json.encodeToString(JsonObject.serializer(), envelope)
                    val tmp = File(target.parentFile, "$INDEX_FILE_NAME.${System.nanoTime()}.tmp")
                    tmp.writeText(encoded)
                    if (!tmp.renameTo(target)) {
                        tmp.copyTo(target, overwrite = true)
                        tmp.delete()
                    }
                }
            }
            val now = System.currentTimeMillis()
            prefs?.edit { putLong(KEY_LAST_UPDATED_MS, now) }
            index = merged
            _trackCount.value = merged.audioUrls.size
            _lastUpdatedAtMs.value = now
            true
        }
    }

    private suspend fun fetchWithMirrorFallback(
        client: OkHttpClient,
        primaryUrl: String,
        allowNotModified: Boolean
    ): FetchResult {
        // Prefer cdn.jsdelivr.net first to avoid slow/hanging raw.githubusercontent.com timeouts.
        val candidates = listOfNotNull(toJsDelivrMirror(primaryUrl), primaryUrl).distinct()
        for (url in candidates) {
            when (val res = fetchSingleUrl(client, url, allowNotModified)) {
                is FetchResult.Body, FetchResult.NotModified -> return res
                FetchResult.Failed -> Unit
            }
        }
        return FetchResult.Failed
    }

    private suspend fun fetchSingleUrl(
        client: OkHttpClient,
        url: String,
        allowNotModified: Boolean
    ): FetchResult {
        val reqBuilder = Request.Builder().url(url)
        if (allowNotModified) {
            etags[url]?.let { reqBuilder.header("If-None-Match", it) }
        }
        val call = client.newCall(reqBuilder.build())
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        return try {
            call.execute().use { response ->
                if (response.code == 304) return@use FetchResult.NotModified
                if (!response.isSuccessful) return@use FetchResult.Failed
                response.header("ETag")?.takeIf { it.isNotBlank() }?.let { tag ->
                    etags[url] = tag
                    prefs?.edit { putString("$KEY_ETAG_PREFIX$url", tag) }
                }
                val text = response.body.string().takeIf { it.isNotBlank() }
                if (text != null) FetchResult.Body(text) else FetchResult.Failed
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Log.w(TAG, "Index fetch failed for $url", e)
            FetchResult.Failed
        } finally {
            cancelHandle?.dispose()
        }
    }

    fun audioUrlFor(trackId: String): String? {
        if (!enabled.value) return null
        val cleanId = trackId.substringBefore(':').trim()
        return index.audioUrls[cleanId]
    }

    /** 3-tier resolution: exact `idString` -> `realId` -> normalized `(artist, title, durationMs ±6s)`. */
    fun resolveUrls(track: TrackDetailsDto): List<String> {
        if (!enabled.value) return emptyList()
        val cleanId = track.idString.substringBefore(':').trim()
        index.allAudioUrls[cleanId]?.takeIf { it.isNotEmpty() }?.let { return it }

        val cleanRealId = track.realId?.substringBefore(':')?.trim()?.takeIf { it.isNotEmpty() && it != cleanId }
        if (cleanRealId != null) {
            index.allAudioUrls[cleanRealId]?.takeIf { it.isNotEmpty() }?.let { return it }
        }

        val matchedId = matchByMetadata(track) ?: return emptyList()
        return index.allAudioUrls[matchedId].orEmpty()
    }

    fun audioUrlFor(track: TrackDetailsDto): String? = resolveUrls(track).firstOrNull()

    fun nextFallbackUrl(track: TrackDetailsDto, triedUrls: Set<String>): String? =
        resolveUrls(track).firstOrNull { it !in triedUrls }

    /** Playback variant ordering that prioritizes cdn.jsdelivr.net CDN mirrors before raw GitHub origins. */
    fun nextPreferredFallbackUrl(track: TrackDetailsDto, triedUrls: Set<String>): String? {
        val urls = resolveUrls(track)
        if (urls.isEmpty()) return null
        val prioritized = urls.sortedBy { url ->
            when {
                url.contains("cdn.jsdelivr.net") -> 0
                url.contains("huggingface.co") -> 1
                else -> 2
            }
        }
        return prioritized.firstOrNull { it !in triedUrls }
    }

    private fun matchByMetadata(track: TrackDetailsDto): String? {
        val rawTitle = track.title?.takeIf { it.isNotBlank() } ?: return null
        val normTitle = normalizeTitle(rawTitle)
        if (normTitle.isEmpty()) return null
        val targetMarkers = versionMarkers(rawTitle)
        val trackDuration = track.durationMs?.takeIf { it > 0L }

        val artistCandidates = track.artists.mapNotNull { it.name?.let(::normalizeArtist) }.filter { it.isNotEmpty() }
        for (artistKey in artistCandidates) {
            val candidateIds = index.idsByMetaKey["$artistKey|$normTitle"] ?: continue
            for (candidateId in candidateIds) {
                val meta = index.metaById[candidateId] ?: continue
                val metaTitle = meta.title ?: continue
                if (versionMarkers(metaTitle) != targetMarkers) continue
                val metaDuration = meta.durationMs?.takeIf { it > 0L }
                if (trackDuration != null && metaDuration != null && abs(trackDuration - metaDuration) > DURATION_TOLERANCE_MS) {
                    continue
                }
                return candidateId
            }
        }
        return null
    }

    fun hasLyricsFor(trackId: String): Boolean {
        if (!enabled.value) return false
        val cleanId = trackId.substringBefore(':').trim()
        return cleanId in index.lyricsUrls
    }

    suspend fun fetchLyrics(trackId: String): String? = withContext(Dispatchers.IO) {
        if (!enabled.value) return@withContext null
        val cleanId = trackId.substringBefore(':').trim()
        val url = index.lyricsUrls[cleanId] ?: return@withContext null
        val cached = lyricsCacheDir?.let { File(it, "$cleanId.lrc") }
        if (cached != null && cached.isFile && cached.length() > 0L) {
            return@withContext runCatching { cached.readText() }.getOrNull()
        }
        val client = okHttpClient ?: return@withContext null
        val candidates = listOfNotNull(toJsDelivrMirror(url), url).distinct()
        for (candidate in candidates) {
            val lrc = runCatching {
                client.newCall(Request.Builder().url(candidate).build()).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    response.body.string().takeIf { it.isNotBlank() }
                }
            }.onFailure {
                if (it is CancellationException) throw it
            }.getOrNull()
            if (lrc != null) {
                cached?.let { file ->
                    runCatching {
                        file.parentFile?.mkdirs()
                        file.writeText(lrc)
                    }
                }
                return@withContext lrc
            }
        }
        null
    }

    companion object {
        private const val TAG = "CensorBypassRepository"
        private const val FK_INDEX_URL = "https://raw.githubusercontent.com/fcensor-data/FkCensorData/main/list_v2.json"
        private const val ADDITIONAL_INDEX_URL = "https://raw.githubusercontent.com/seuyh/FckCensorDataAdditional/main/list_v2.json"
        private const val LIBERTY_INDEX_URL = "https://raw.githubusercontent.com/gagayhhad-tech/ym-liberty-db/main/list.json"
        internal val DEFAULT_INDEX_SOURCES = listOf(FK_INDEX_URL, ADDITIONAL_INDEX_URL, LIBERTY_INDEX_URL)

        private val NON_ALNUM_SPACES = Regex("[^\\p{L}\\p{N}\\s]")
        private val MULTI_SPACE = Regex("\\s+")
        private val FEAT_PARENS = Regex("\\((feat\\.|ft\\.)[^)]*\\)", RegexOption.IGNORE_CASE)
        private val FEAT_TAIL = Regex("(feat\\.|ft\\.).*$", RegexOption.IGNORE_CASE)
        private val SPLIT_NON_ALNUM = Regex("[^\\p{L}\\p{N}]+")

        private const val INDEX_FILE_NAME = "original_tracks_index.json"
        private const val LYRICS_DIR_NAME = "original_lyrics"
        private const val PREFS_NAME = "original_tracks_cache"
        private const val KEY_LAST_UPDATED_MS = "last_updated_ms"
        private const val KEY_ETAG_PREFIX = "etag_"
        private const val INITIAL_SYNC_DELAY_MS = 3_000L
        private const val SYNC_INTERVAL_MS = 6L * 3_600_000L
        internal const val DURATION_TOLERANCE_MS = 6_000L

        private val BYPASS_URL_PREFIXES = listOf(
            "https://raw.githubusercontent.com/fcensor-data/",
            "https://raw.githubusercontent.com/seuyh/FckCensorDataAdditional/",
            "https://raw.githubusercontent.com/gagayhhad-tech/ym-liberty-db/",
            "https://cdn.jsdelivr.net/gh/fcensor-data/",
            "https://cdn.jsdelivr.net/gh/seuyh/FckCensorDataAdditional",
            "https://cdn.jsdelivr.net/gh/gagayhhad-tech/ym-liberty-db",
            "https://huggingface.co/datasets/naloz/YMliberty/"
        )

        private val VERSION_MARKERS = setOf(
            "remix", "live", "acoustic", "instrumental", "karaoke",
            "slowed", "speed", "sped", "edit", "cover", "mix",
            "ремикс", "концерт", "акустика", "минус", "караоке"
        )

        fun isBypassUrl(url: String): Boolean = BYPASS_URL_PREFIXES.any { url.startsWith(it, ignoreCase = true) }

        /** Converts raw.githubusercontent.com URL (with or without refs/heads/) to cdn.jsdelivr.net mirror. */
        internal fun toJsDelivrMirror(rawUrl: String): String? {
            val prefix = "https://raw.githubusercontent.com/"
            if (!rawUrl.startsWith(prefix, ignoreCase = true)) return null
            val rest = rawUrl.substring(prefix.length)
            val queryIdx = rest.indexOf('?')
            val pathPart = if (queryIdx >= 0) rest.substring(0, queryIdx) else rest
            val queryPart = if (queryIdx >= 0) rest.substring(queryIdx) else ""
            val segs = pathPart.split('/').filter { it.isNotEmpty() }
            if (segs.size < 4) return null
            val owner = segs[0]
            val repo = segs[1]
            val (branch, fileSegs) = if (segs.size >= 6 && segs[2] == "refs" && segs[3] == "heads") {
                segs[4] to segs.drop(5)
            } else {
                segs[2] to segs.drop(3)
            }
            if (fileSegs.isEmpty()) return null
            return "https://cdn.jsdelivr.net/gh/$owner/$repo@$branch/${fileSegs.joinToString("/")}$queryPart"
        }

        private fun normalizeUrl(raw: String): String {
            val trimmed = raw.trim()
            return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "https://$trimmed"
        }

        private fun isAllowedLibertyUrl(url: String): Boolean =
            url.startsWith("https://huggingface.co/datasets/naloz/YMliberty/", ignoreCase = true) ||
                url.startsWith("https://raw.githubusercontent.com/", ignoreCase = true) ||
                url.startsWith("https://cdn.jsdelivr.net/gh/", ignoreCase = true)

        internal fun normalizeArtist(raw: String): String =
            raw.lowercase(Locale.ROOT)
                .replace('ё', 'е')
                .replace(NON_ALNUM_SPACES, " ")
                .replace(MULTI_SPACE, " ")
                .trim()

        internal fun normalizeTitle(raw: String): String {
            val noFeat = raw
                .replace(FEAT_PARENS, " ")
                .replace(FEAT_TAIL, " ")
            return noFeat.lowercase(Locale.ROOT)
                .replace('ё', 'е')
                .replace(NON_ALNUM_SPACES, " ")
                .replace(MULTI_SPACE, " ")
                .trim()
        }

        internal fun versionMarkers(rawTitle: String): Set<String> {
            val tokens = rawTitle.lowercase(Locale.ROOT)
                .replace('ё', 'е')
                .split(SPLIT_NON_ALNUM)
                .filter { it.isNotEmpty() }
            return tokens.filterTo(mutableSetOf()) { it in VERSION_MARKERS }
        }

        private fun parseStoredSourcesV2(raw: String, json: Json): Map<String, String>? {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("{")) return null
            val obj = runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: return null
            val version = (obj["v"] as? JsonPrimitive)?.intOrNull ?: return null
            if (version != 2) return null
            val sourcesObj = obj["sources"] as? JsonObject ?: return null
            return sourcesObj.mapNotNull { (k, v) ->
                (v as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { k to it }
            }.toMap()
        }

        internal fun parseStoredPayload(raw: String, json: Json): Index {
            val trimmed = raw.trim()
            parseStoredSourcesV2(trimmed, json)?.let { map ->
                return mergeIndices(map.values.map { parseIndex(it, json) })
            }
            if (trimmed.startsWith("[")) {
                val arr = runCatching { json.parseToJsonElement(trimmed) as? JsonArray }.getOrNull() ?: return Index()
                val parts = arr.mapNotNull { el -> (el as? JsonPrimitive)?.contentOrNull?.let { parseIndex(it, json) } }
                return mergeIndices(parts)
            }
            return mergeIndices(listOf(parseIndex(trimmed, json)))
        }

        internal fun mergeIndices(parts: List<Index>): Index {
            if (parts.isEmpty()) return Index()
            val primaryAudio = LinkedHashMap<String, String>(2600)
            val allAudio = LinkedHashMap<String, MutableList<String>>(2600)
            val lyricsUrls = LinkedHashMap<String, String>(1000)
            val metaById = LinkedHashMap<String, TrackMeta>(1500)
            val idsByMetaKey = LinkedHashMap<String, MutableList<String>>(1500)

            for (part in parts) {
                for ((id, urls) in part.allAudioUrls) {
                    val bucket = allAudio.getOrPut(id) { mutableListOf() }
                    urls.forEach { appendUrlWithMirror(bucket, it) }
                    if (id !in primaryAudio && bucket.isNotEmpty()) primaryAudio[id] = bucket.first()
                }
                for ((id, url) in part.audioUrls) {
                    val bucket = allAudio.getOrPut(id) { mutableListOf() }
                    appendUrlWithMirror(bucket, url)
                    if (id !in primaryAudio && bucket.isNotEmpty()) primaryAudio[id] = bucket.first()
                }
                part.lyricsUrls.forEach { (id, lyricUrl) -> lyricsUrls.putIfAbsent(id, lyricUrl) }
                part.metaById.forEach { (id, meta) -> metaById[id] = mergeTrackMeta(metaById[id], meta) }
            }

            metaById.forEach { (id, meta) ->
                if (id in allAudio) registerMetaKeys(id, meta, idsByMetaKey)
            }

            return Index(
                audioUrls = primaryAudio,
                lyricsUrls = lyricsUrls,
                allAudioUrls = allAudio,
                metaById = metaById,
                idsByMetaKey = idsByMetaKey
            )
        }

        private fun appendUrlWithMirror(bucket: MutableList<String>, url: String) {
            if (url !in bucket) bucket += url
            toJsDelivrMirror(url)?.let { mirror -> if (mirror !in bucket) bucket += mirror }
        }

        private fun mergeTrackMeta(existing: TrackMeta?, incoming: TrackMeta): TrackMeta =
            if (existing == null) {
                incoming
            } else {
                TrackMeta(
                    id = incoming.id,
                    durationMs = existing.durationMs ?: incoming.durationMs,
                    title = existing.title ?: incoming.title,
                    artists = existing.artists.ifEmpty { incoming.artists }
                )
            }

        private fun registerMetaKeys(
            id: String,
            meta: TrackMeta,
            idsByMetaKey: MutableMap<String, MutableList<String>>
        ) {
            val title = meta.title?.let(::normalizeTitle)?.takeIf { it.isNotEmpty() } ?: return
            for (artist in meta.artists) {
                val normArtist = normalizeArtist(artist)
                if (normArtist.isEmpty()) continue
                val list = idsByMetaKey.getOrPut("$normArtist|$title") { mutableListOf() }
                if (id !in list) list += id
            }
        }

        internal fun parseIndex(rawJson: String, json: Json): Index {
            val root = try {
                json.parseToJsonElement(rawJson).jsonObject
            } catch (_: SerializationException) {
                return Index()
            } catch (_: IllegalArgumentException) {
                return Index()
            }
            // Variant B: YM-Liberty format { "tracks": { "<id>": "<https-url>" } }
            val sourcesEl = root["sources"]
            if (sourcesEl == null) {
                val libertyTracks = root["tracks"] as? JsonObject ?: return Index()
                val audioUrls = LinkedHashMap<String, String>(libertyTracks.size)
                val allAudio = LinkedHashMap<String, MutableList<String>>(libertyTracks.size)
                for ((rawId, urlEl) in libertyTracks) {
                    val id = rawId.trim()
                    val url = (urlEl as? JsonPrimitive)?.contentOrNull?.let(::normalizeUrl) ?: continue
                    if (id.isNotEmpty() && isAllowedLibertyUrl(url)) {
                        audioUrls[id] = url
                        allAudio[id] = mutableListOf(url)
                    }
                }
                return Index(audioUrls = audioUrls, allAudioUrls = allAudio)
            }

            // Variant A: list_v2.json (FkCensorData / FckCensorDataAdditional)
            val sources = sourcesEl as? JsonArray ?: return Index()
            val audioUrls = LinkedHashMap<String, String>(2500)
            val allAudio = LinkedHashMap<String, MutableList<String>>(2500)
            val lyricsUrls = LinkedHashMap<String, String>(900)
            val metaById = LinkedHashMap<String, TrackMeta>(1500)

            for (sourceEl in sources) {
                val sourceObj = sourceEl as? JsonObject ?: continue
                parseSourceStorages(sourceObj, audioUrls, allAudio, metaById)
                parseSourceTracksMeta(sourceObj, lyricsUrls, metaById)
            }
            return mergeIndices(
                listOf(
                    Index(
                        audioUrls = audioUrls,
                        lyricsUrls = lyricsUrls,
                        allAudioUrls = allAudio,
                        metaById = metaById
                    )
                )
            )
        }

        private fun parseSourceStorages(
            sourceObj: JsonObject,
            audioUrls: MutableMap<String, String>,
            allAudio: MutableMap<String, MutableList<String>>,
            metaById: MutableMap<String, TrackMeta>
        ) {
            val storages = sourceObj["tracksStorages"] as? JsonArray ?: return
            for (storageEl in storages) {
                val storage = storageEl as? JsonObject ?: continue
                val template = (storage["urlTemplate"] as? JsonPrimitive)?.contentOrNull ?: continue
                val normalizedTemplate = normalizeUrl(template)
                val trackIds = storage["trackIds"] as? JsonArray ?: continue
                for (entry in trackIds) {
                    val (id, durationMs, version) = extractStorageEntry(entry)
                    if (id.isEmpty()) continue
                    val baseUrl = normalizedTemplate.replace("%%", id)
                    val versionedUrl = if (version != null && !baseUrl.contains("?")) "$baseUrl?v=$version" else baseUrl
                    audioUrls.putIfAbsent(id, versionedUrl)
                    val list = allAudio.getOrPut(id) { mutableListOf() }
                    if (versionedUrl !in list) list += versionedUrl
                    if (durationMs != null && durationMs > 0L) {
                        val prev = metaById[id]
                        metaById[id] = prev?.copy(durationMs = prev.durationMs ?: durationMs) ?: TrackMeta(id = id, durationMs = durationMs)
                    }
                }
            }
        }

        private data class StorageEntry(val id: String, val durationMs: Long?, val version: Long?)

        private fun extractStorageEntry(entry: kotlinx.serialization.json.JsonElement): StorageEntry = when (entry) {
            is JsonPrimitive -> StorageEntry(entry.content.trim(), null, null)
            is JsonObject -> StorageEntry(
                id = (entry["id"] as? JsonPrimitive)?.content?.trim().orEmpty(),
                durationMs = (entry["durationMs"] as? JsonPrimitive)?.longOrNull,
                version = (entry["v"] as? JsonPrimitive)?.longOrNull
                    ?: (entry["v"] as? JsonPrimitive)?.intOrNull?.toLong()
            )
            else -> StorageEntry("", null, null)
        }

        private fun parseSourceTracksMeta(
            sourceObj: JsonObject,
            lyricsUrls: MutableMap<String, String>,
            metaById: MutableMap<String, TrackMeta>
        ) {
            val tracks = sourceObj["tracks"] as? JsonObject ?: return
            for ((rawId, trackEl) in tracks) {
                val id = rawId.trim()
                val trackObj = trackEl as? JsonObject ?: continue
                val meta = trackObj["__fckCensor"] as? JsonObject
                val lyricsRaw = (meta?.get("lyrics") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                if (lyricsRaw != null) {
                    lyricsUrls[id] = normalizeUrl(lyricsRaw)
                }
                val title = (trackObj["title"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                val artists = (trackObj["artists"] as? JsonArray)?.mapNotNull { artistEl ->
                    ((artistEl as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                }.orEmpty()
                if (title != null || artists.isNotEmpty()) {
                    val prev = metaById[id]
                    metaById[id] = TrackMeta(
                        id = id,
                        durationMs = prev?.durationMs,
                        title = title ?: prev?.title,
                        artists = artists.ifEmpty { prev?.artists.orEmpty() }
                    )
                }
            }
        }
    }
}
