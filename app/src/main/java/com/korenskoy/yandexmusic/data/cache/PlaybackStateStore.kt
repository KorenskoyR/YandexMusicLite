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
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.Json
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** Last playback session, persisted so the app can show and resume it after the process dies. */
@OptIn(ExperimentalSerializationApi::class)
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
    @JsonNames("originalOrder") val originalOrderIds: List<String>? = null,
    val queueName: String? = null
)

@Singleton
class PlaybackStateStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val json: Json
) {
    private val ioMutex = Mutex()
    private val file: File
        get() = File(context.filesDir, "playback_state.json")

    suspend fun save(snapshot: PlaybackSnapshot) = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            try {
                // Write-then-rename so a crash mid-write never leaves a corrupt session file.
                val tmp = File(context.filesDir, "playback_state.json.tmp")
                tmp.writeText(json.encodeToString(PlaybackSnapshot.serializer(), snapshot))
                if (!tmp.renameTo(file)) {
                    tmp.copyTo(file, overwrite = true)
                    tmp.delete()
                }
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
                if (file.exists()) json.decodeFromString(PlaybackSnapshot.serializer(), file.readText()) else null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("PlaybackStateStore", "Could not read the saved session", e)
                null
            }
        }
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            file.delete()
            Unit
        }
    }
}
