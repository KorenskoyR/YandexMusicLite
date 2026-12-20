package com.korenskoy.yandexmusic.data.podcast

import android.content.Context
import android.util.AtomicFile
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** Device-private aggregates. Never stores queries, an event log or account information. */
@Singleton
class PodcastVisits @Inject constructor(@ApplicationContext context: Context) {
    private val source = File(context.noBackupFilesDir, "rss-visits-v1.json")
    private val disk = AtomicFile(source)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writes = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private val values = MutableStateFlow<List<PodcastVisit>>(emptyList())
    internal val entries = values.asStateFlow()
    private var canWrite = true
    private val initialized = scope.launch {
        val existing = read()
        if (existing == null) canWrite = false else values.value = existing
    }

    /** Only explicit completed opens enter here; a search edit or a refresh does not. */
    internal fun opened(show: PodcastPersonalShow, fromSearch: Boolean, now: Long = System.currentTimeMillis()) = scope.launch {
        initialized.join()
        writes.withLock {
            val current = values.value
            val updated = recordPodcastVisit(current, show, fromSearch, now)
            if (updated != current) {
                values.value = updated
                if (canWrite) save(updated)
            }
        }
    }

    private fun read(): List<PodcastVisit>? = try {
        disk.openRead().use { input ->
            if (input.channel.size() !in 2..MAX_BYTES) return null
            json.decodeFromString<List<PodcastVisit>>(input.bufferedReader(Charsets.UTF_8).readText()).take(128)
        }
    } catch (_: FileNotFoundException) {
        if (source.exists()) null else emptyList()
    } catch (_: SerializationException) {
        null
    } catch (_: IOException) {
        null
    }

    private fun save(items: List<PodcastVisit>) {
        val bytes = json.encodeToString(items).toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BYTES) return
        val out = try { disk.startWrite() } catch (_: IOException) { return }
        try {
            out.write(bytes)
            disk.finishWrite(out)
        } catch (_: IOException) {
            disk.failWrite(out)
        }
    }

    private companion object { const val MAX_BYTES = 524_288L }
}
