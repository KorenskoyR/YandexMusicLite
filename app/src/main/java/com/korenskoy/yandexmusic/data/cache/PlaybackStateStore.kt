package com.korenskoy.yandexmusic.data.cache

import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import android.content.Context
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** Last playback session, persisted so the app can show and resume it after the process dies. */
@Serializable
data class PlaybackSnapshot(
    val userFolder: String,
    val source: String,
    val queue: List<TrackDetailsDto>,
    val currentTrackId: String,
    val positionMs: Long,
    /** The track a "wave by track" was started from; null for My Wave and everything else. */
    val waveSeed: TrackDetailsDto? = null,
    val shuffled: Boolean = false,
    val repeatMode: String? = null,
    val originalOrderIds: List<String>? = null,
    /** Relative to queue, including when the on-disk queue is a recovery window. */
    val currentIndex: Int = -1,
    val archiveKey: String? = null,
    val windowStart: Int = 0,
    /** Explicit queue edits survive refreshing the automatic part of My Wave, including after process death. */
    val manualWaveIds: List<String> = emptyList(),
    val waveTuning: String? = null,
    val waveArtistOwners: Map<String, String> = emptyMap()
) {
    fun resolveIndex(): Int = currentIndex.takeIf { queue.getOrNull(it)?.idString == currentTrackId }
        ?: queue.indexOfFirst { it.idString == currentTrackId }
}

@Singleton
class PlaybackStateStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val json: Json
) {
    private val ioMutex = Mutex()
    private val archive by lazy { PlaybackQueueArchive(File(context.filesDir, "playback_queue"), json) }
    private val file: File
        get() = File(context.filesDir, "playback_state.json")

    // Queue producers in invocation order before IO dispatch can reorder saves and clears.
    suspend fun save(snapshot: PlaybackSnapshot) = ioMutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                // Write-then-rename so a crash mid-write never leaves a corrupt session file.
                val tmp = File(context.filesDir, "playback_state.json.tmp")
                val manifest = archive.prepare(snapshot)
                tmp.writeText(json.encodeToString(PlaybackSnapshot.serializer(), manifest))
                if (!tmp.renameTo(file)) throw IOException("Could not replace the playback session")
                archive.discardExcept(manifest.archiveKey)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("PlaybackStateStore", "Could not save the session", e)
            }
        }
    }

    suspend fun load(): PlaybackSnapshot? = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            try {
                if (file.exists()) archive.expand(json.decodeFromString(PlaybackSnapshot.serializer(), file.readText())) else null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("PlaybackStateStore", "Could not read the saved session", e)
                null
            }
        }
    }

    suspend fun clear() = ioMutex.withLock {
        withContext(Dispatchers.IO) {
            file.delete()
            File(context.filesDir, "playback_state.json.tmp").delete()
            archive.discardExcept(null)
            Unit
        }
    }
}
