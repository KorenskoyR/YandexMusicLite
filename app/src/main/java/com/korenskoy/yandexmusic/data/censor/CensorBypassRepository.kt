package com.korenskoy.yandexmusic.data.censor

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import com.korenskoy.yandexmusic.di.UpdateClient
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import kotlinx.serialization.SerializationException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Provides uncensored original versions of tracks and LRC lyrics from the community index.
 * All requests strictly use the unauthenticated [UpdateClient] so Yandex OAuth tokens never leave Yandex domains.
 */
@Singleton
class CensorBypassRepository internal constructor(
    private val context: Context?,
    private val okHttpClient: OkHttpClient?,
    private val json: Json,
    val enabled: StateFlow<Boolean>,
    private val diskCacheFile: File?,
    private val lyricsCacheDir: File?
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
        lyricsCacheDir = File(context.cacheDir, LYRICS_DIR_NAME)
    )

    internal data class Index(
        val audioUrls: Map<String, String> = emptyMap(),
        val lyricsUrls: Map<String, String> = emptyMap()
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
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
                    runCatching { refreshNow() }
                    delay(SYNC_INTERVAL_MS)
                }
            }
        }
    }

    private fun loadFromDisk() {
        val file = diskCacheFile ?: return
        if (!file.isFile || file.length() == 0L) return
        val parsed = runCatching { parseIndex(file.readText(), json) }.getOrNull() ?: return
        index = parsed
        _trackCount.value = parsed.audioUrls.size
        _lastUpdatedAtMs.value = prefs?.getLong(KEY_LAST_UPDATED_MS, file.lastModified()) ?: file.lastModified()
    }

    suspend fun refreshNow(): Boolean = withContext(Dispatchers.IO) {
        val client = okHttpClient ?: return@withContext false
        syncMutex.withLock {
            try {
                val requestBuilder = Request.Builder().url(INDEX_URL)
                val cachedEtag = prefs?.getString(KEY_ETAG, null)
                if (!cachedEtag.isNullOrBlank() && index.audioUrls.isNotEmpty()) {
                    requestBuilder.header("If-None-Match", cachedEtag)
                }
                client.newCall(requestBuilder.build()).execute().use { response ->
                    if (response.code == 304) {
                        val now = System.currentTimeMillis()
                        prefs?.edit { putLong(KEY_LAST_UPDATED_MS, now) }
                        _lastUpdatedAtMs.value = now
                        return@withLock true
                    }
                    if (!response.isSuccessful) return@withLock false
                    val body = response.body.string()
                    if (body.isBlank()) return@withLock false
                    val parsed = parseIndex(body, json)
                    if (parsed.audioUrls.isEmpty()) return@withLock false

                    diskCacheFile?.let { target ->
                        target.parentFile?.mkdirs()
                        val tmp = File(target.parentFile, "$INDEX_FILE_NAME.tmp")
                        tmp.writeText(body)
                        if (!tmp.renameTo(target)) {
                            tmp.copyTo(target, overwrite = true)
                            tmp.delete()
                        }
                    }
                    val now = System.currentTimeMillis()
                    prefs?.edit {
                        response.header("ETag")?.let { putString(KEY_ETAG, it) }
                        putLong(KEY_LAST_UPDATED_MS, now)
                    }
                    index = parsed
                    _trackCount.value = parsed.audioUrls.size
                    _lastUpdatedAtMs.value = now
                    true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                Log.w(TAG, "Background index refresh I/O failed", e)
                false
            } catch (e: SerializationException) {
                Log.w(TAG, "Background index refresh parse failed", e)
                false
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Background index refresh failed", e)
                false
            }
        }
    }

    fun audioUrlFor(trackId: String): String? {
        if (!enabled.value) return null
        val cleanId = trackId.substringBefore(':').trim()
        return index.audioUrls[cleanId]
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
        runCatching {
            client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val lrc = response.body.string().takeIf { it.isNotBlank() } ?: return@use null
                cached?.let { file ->
                    file.parentFile?.mkdirs()
                    file.writeText(lrc)
                }
                lrc
            }
        }.onFailure {
            if (it is CancellationException) throw it
        }.getOrNull()
    }

    companion object {
        private const val TAG = "CensorBypassRepository"
        private const val INDEX_URL = "https://raw.githubusercontent.com/fcensor-data/FkCensorData/refs/heads/main/list_v2.json"
        private const val INDEX_FILE_NAME = "original_tracks_index.json"
        private const val LYRICS_DIR_NAME = "original_lyrics"
        private const val PREFS_NAME = "original_tracks_cache"
        private const val KEY_ETAG = "etag"
        private const val KEY_LAST_UPDATED_MS = "last_updated_ms"
        private const val INITIAL_SYNC_DELAY_MS = 3_000L
        private const val SYNC_INTERVAL_MS = 6L * 3_600_000L
        private const val BYPASS_AUDIO_PREFIX = "https://raw.githubusercontent.com/fcensor-data/"

        fun isBypassUrl(url: String): Boolean = url.startsWith(BYPASS_AUDIO_PREFIX)

        private fun normalizeUrl(raw: String): String {
            val trimmed = raw.trim()
            return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "https://$trimmed"
        }

        internal fun parseIndex(rawJson: String, json: Json): Index {
            val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return Index()
            val sources = root["sources"]?.jsonArray ?: return Index()
            val audioUrls = LinkedHashMap<String, String>(2500)
            val lyricsUrls = LinkedHashMap<String, String>(900)
            for (sourceEl in sources) {
                val sourceObj = sourceEl as? JsonObject ?: continue
                parseSourceStorages(sourceObj, audioUrls)
                parseSourceLyrics(sourceObj, lyricsUrls)
            }
            return Index(audioUrls = audioUrls, lyricsUrls = lyricsUrls)
        }

        private fun parseSourceStorages(sourceObj: JsonObject, audioUrls: MutableMap<String, String>) {
            val storages = sourceObj["tracksStorages"]?.jsonArray ?: return
            for (storageEl in storages) {
                val storage = storageEl as? JsonObject ?: continue
                val template = storage["urlTemplate"]?.jsonPrimitive?.content ?: continue
                val normalizedTemplate = normalizeUrl(template)
                val trackIds = storage["trackIds"]?.jsonArray ?: continue
                for (entry in trackIds) {
                    val id = extractTrackId(entry)
                    if (id.isNotEmpty()) audioUrls[id] = normalizedTemplate.replace("%%", id)
                }
            }
        }

        private fun extractTrackId(entry: kotlinx.serialization.json.JsonElement): String = when (entry) {
            is JsonPrimitive -> entry.content
            is JsonObject -> (entry["id"] as? JsonPrimitive)?.content
            else -> null
        }?.trim().orEmpty()

        private fun parseSourceLyrics(sourceObj: JsonObject, lyricsUrls: MutableMap<String, String>) {
            val tracks = sourceObj["tracks"]?.jsonObject ?: return
            for ((trackId, trackEl) in tracks) {
                val trackObj = trackEl as? JsonObject ?: continue
                val meta = trackObj["__fckCensor"] as? JsonObject ?: continue
                val lyricsRaw = (meta["lyrics"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() } ?: continue
                lyricsUrls[trackId.trim()] = normalizeUrl(lyricsRaw)
            }
        }
    }
}
