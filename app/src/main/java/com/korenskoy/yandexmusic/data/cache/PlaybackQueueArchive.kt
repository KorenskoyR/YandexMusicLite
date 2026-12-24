package com.korenskoy.yandexmusic.data.cache

import android.util.Log
import android.util.LruCache
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.PlaybackQueue
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** One immutable generation per finite queue, independent of the frequently saved position.
 * All file operations run under PlaybackStateStore's IO mutex. The small JSON window is also
 * a recovery path if storage is exhausted, a generation is damaged or an older app opens it.
 */
internal class PlaybackQueueArchive(private val directory: File, json: Json) {
    private val codec = Json(json) { prettyPrint = false }
    private var lastQueue = WeakReference<List<TrackDetailsDto>>(null)
    private var lastKey: String? = null
    private var lastOwner: String? = null

    @Serializable
    private data class Header(val owner: String, val key: String, val count: Int)

    @Serializable
    private data class Entry(val id: String, val encoded: String)

    fun prepare(snapshot: PlaybackSnapshot): PlaybackSnapshot {
        val queue = snapshot.queue
        val index = snapshot.resolveIndex()
        if (index < 0) return snapshot
        val window = PlaybackQueue.snapshotWindow(queue, index)
        val start = (index - PlaybackQueue.SNAPSHOT_BEFORE).coerceAtLeast(0)
        if (window.size == queue.size) return snapshot
        val finite = snapshot.source != PlaylistSource.VIBE.name && snapshot.source != PlaylistSource.RADIO.name
        val key = if (finite) saveOrder(snapshot.userFolder, queue) else null
        return snapshot.copy(queue = window, currentIndex = index - start, archiveKey = key, windowStart = if (finite) start else 0)
    }

    private fun saveOrder(owner: String, queue: List<TrackDetailsDto>): String {
        val previous = lastKey
        val unchanged = owner == lastOwner && lastQueue.get() === queue
        if (unchanged && previous != null && file(previous).isFile) return previous
        val key = UUID.randomUUID().toString()
        directory.mkdirs()
        // The generation is invisible until the session manifest is atomically renamed.
        GZIPOutputStream(file(key).outputStream().buffered()).bufferedWriter().use { writer ->
            writer.appendLine(codec.encodeToString(Header.serializer(), Header(owner, key, queue.size)))
            for (track in queue) {
                val entry = Entry(track.idString, codec.encodeToString(TrackDetailsDto.serializer(), track))
                writer.appendLine(codec.encodeToString(Entry.serializer(), entry))
            }
        }
        remember(owner, key, queue)
        return key
    }

    fun expand(snapshot: PlaybackSnapshot): PlaybackSnapshot {
        val key = snapshot.archiveKey ?: return snapshot
        val fallback = snapshot.copy(archiveKey = null, windowStart = 0)
        return try {
            val rows = read(snapshot.userFolder, key)
            val start = snapshot.windowStart
            require(start >= 0 && start <= rows.size - snapshot.queue.size)
            require(snapshot.queue.indices.all { snapshot.queue[it].idString == rows[start + it].id })
            val localIndex = snapshot.resolveIndex()
            require(localIndex >= 0)
            val full = IndexedQueue(codec, rows, start, snapshot.queue)
            remember(snapshot.userFolder, key, full)
            fallback.copy(queue = full, currentIndex = start + localIndex)
        } catch (e: IOException) {
            Log.w(TAG, "Queue unavailable, keeping the playback window", e)
            fallback
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Queue does not match the saved session", e)
            fallback
        }
    }

    private fun read(owner: String, key: String): List<Entry> {
        require(UUID.fromString(key).toString() == key)
        return GZIPInputStream(file(key).inputStream().buffered()).bufferedReader().use { reader ->
            val header = codec.decodeFromString(Header.serializer(), requireNotNull(reader.readLine()))
            require(header.owner == owner && header.key == key)
            val entries = reader.lineSequence().map { codec.decodeFromString(Entry.serializer(), it) }.toList()
            require(entries.size == header.count)
            entries
        }
    }

    private fun file(key: String) = File(directory, "$key.gz")

    private fun remember(owner: String, key: String, queue: List<TrackDetailsDto>) {
        lastOwner = owner
        lastQueue = WeakReference(queue)
        lastKey = key
    }

    fun discardExcept(key: String?) {
        directory.listFiles()?.forEach { if (it.name != "$key.gz") it.delete() }
        if (key == null) {
            lastQueue.clear()
            lastKey = null
            lastOwner = null
        }
    }

    /** No disk access from the UI. Decode distant metadata only when a track actually comes into view. */
    private class IndexedQueue(
        private val codec: Json,
        private val entries: List<Entry>,
        private val start: Int,
        private val window: List<TrackDetailsDto>
    ) : AbstractList<TrackDetailsDto>(), RandomAccess {
        private val recentlyUsed = object : LruCache<Int, TrackDetailsDto>(PlaybackQueue.SNAPSHOT_BEFORE) {
            override fun create(key: Int): TrackDetailsDto =
                codec.decodeFromString(TrackDetailsDto.serializer(), entries[key].encoded)
        }
        override val size get() = entries.size
        override fun get(index: Int): TrackDetailsDto = window.getOrNull(index - start) ?: checkNotNull(recentlyUsed.get(index))
    }

    private companion object {
        const val TAG = "PlaybackQueueArchive"
    }
}
