package com.korenskoy.yandexmusic.data.podcast

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException

/** User-managed bookmarks, independent of RSS subscriptions, progress, downloads, accounts and backup. */
internal class PodcastFavorites(context: Context, scope: CoroutineScope) {
    enum class Result { Added, Removed, Limit, StorageError }

    private val file = File(context.noBackupFilesDir, "rss-favorites-v1.json")
    private val workingCopy = File(file.parentFile, file.name + ".pending")
    private val json = Json { ignoreUnknownKeys = true }
    private val writes = Mutex()
    private val items = MutableStateFlow<List<PodcastHistoryEntry>>(emptyList())
    val entries = items.asStateFlow()
    private var unreadable = false
    private val initialized = scope.launch {
        val existing = withContext(Dispatchers.IO) { read() }
        // Never replace an unreadable list with an empty one.
        if (existing == null) unreadable = true else items.value = existing
    }

    suspend fun toggle(entry: PodcastHistoryEntry): Result = writes.withLock {
        initialized.join()
        if (unreadable) return@withLock Result.StorageError
        val current = items.value
        val present = current.any(entry::matches)
        if (!present && current.size >= MAX_EPISODES) return@withLock Result.Limit
        val updated = if (present) current.filterNot(entry::matches)
            else listOf(entry.copy(positionMs = 0, durationMs = 0, completed = false)) + current
        withContext(NonCancellable) {
            val result = withContext(Dispatchers.IO) { save(updated, present) }
            if (result == Result.Added || result == Result.Removed) items.value = updated
            result
        }
    }

    private fun read(): List<PodcastHistoryEntry>? = try {
        file.inputStream().use { source ->
            if (source.channel.size() !in 2..MAX_BYTES.toLong()) throw IOException("Invalid bookmark data size")
            val entries = json.decodeFromString<List<PodcastHistoryEntry>>(source.bufferedReader(Charsets.UTF_8).readText())
            if (entries.size > MAX_EPISODES) throw IOException("Too many bookmarks")
            entries.distinctBy { it.feedUrl to it.episodeKey }
        }
    } catch (_: FileNotFoundException) {
        if (file.exists() || !file.parentFile!!.canRead()) null else emptyList()
    } catch (_: SerializationException) {
        null
    } catch (_: IOException) {
        null
    }

    private fun save(updated: List<PodcastHistoryEntry>, removal: Boolean): Result = try {
        val bytes = json.encodeToString(updated).toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BYTES) Result.Limit
        else {
            // Write alongside the destination so the final rename is a single atomic operation.
            // A failed write or rename leaves the last committed file and visible list untouched.
            FileOutputStream(workingCopy).use {
                it.write(bytes)
                it.fd.sync()
            }
            if (!workingCopy.renameTo(file)) throw IOException("Cannot replace bookmarks file")
            if (removal) Result.Removed else Result.Added
        }
    } catch (_: SerializationException) {
        Result.StorageError
    } catch (_: IOException) {
        Result.StorageError
    } finally {
        if (workingCopy.isFile) workingCopy.delete()
    }

    private companion object {
        const val MAX_EPISODES = 200
        const val MAX_BYTES = 4 * 1024 * 1024
    }
}
