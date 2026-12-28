package com.korenskoy.yandexmusic.data.history

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.dto.TrackAlbumDto
import com.korenskoy.yandexmusic.data.dto.AlbumKind
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonPrimitive

internal const val HISTORY_KEEP_MS = 30L * 24 * 60 * 60 * 1000

@Entity(indices = [Index("uid", "heardAt")])
internal data class ListenEvent(
    @PrimaryKey(autoGenerate = true) val event: Long = 0,
    val uid: String,
    val heardAt: Long,
    val trackId: String,
    val title: String,
    val artist: String,
    val albumId: String?,
    val cover: String?,
    val source: String,
    val duration: Long,
    val explicit: Boolean,
    val available: Boolean?,
    val local: Boolean
) {
    fun track() = TrackDetailsDto(
        id = JsonPrimitive(trackId), title = title, available = available,
        artists = listOf(ArtistDto(name = artist)), coverUri = cover, durationMs = duration,
        contentWarning = if (explicit) "explicit" else null,
        albums = listOfNotNull(albumId?.let { TrackAlbumDto(id = JsonPrimitive(it)) })
    )

    companion object {
        fun from(uid: String, track: TrackDetailsDto, source: String, now: Long) = ListenEvent(
            uid = uid, heardAt = now, trackId = track.idString, title = track.title.orEmpty(),
            artist = track.artists.mapNotNull { it.name }.joinToString(", "),
            albumId = track.albumId, local = track.isLocal, source = source,
            cover = track.coverUri?.takeIf { !track.isLocal && '?' !in it && '@' !in it &&
                it.removePrefix("https://").startsWith("avatars.yandex.net/") },
            duration = track.durationMs ?: 0L, explicit = track.isExplicit, available = track.available
        )
    }
}

@Entity(primaryKeys = ["uid", "partId"], indices = [Index("uid", "albumId", "updatedAt")])
internal data class SpokenPoint(
    val uid: String, val partId: String, val albumId: String,
    val position: Long, val duration: Long, val updatedAt: Long,
    val finished: Boolean, val dirty: Boolean = true
)

/** DAO rows are in edit order. A rewind to zero is a valid choice of chapter. */
internal fun List<SpokenPoint>.resumePoint(parts: Set<String>): SpokenPoint? =
    firstOrNull { !it.finished && it.partId in parts && it.position in 0 until it.duration }

internal data class SpokenStart(val partId: String, val position: Long)

/** A book follows its chapter order. Podcast episodes and explicit selections are independent. */
internal class SpokenSelection(tracks: List<TrackDetailsDto>, private val selected: String? = null) {
    private val ids = tracks.mapTo(linkedSetOf()) { it.idString }
    private val book = tracks.firstOrNull()?.spokenKind == AlbumKind.BOOK
    val valid get() = ids.isNotEmpty() && (selected == null || selected in ids)

    fun start(points: List<SpokenPoint>): SpokenStart? {
        if (!valid) return null
        if (selected != null) return SpokenStart(selected, points.resumePoint(setOf(selected))?.position ?: 0L)
        val unfinished = points.resumePoint(ids)
        if (book) {
            val finished = points.firstOrNull { it.finished && it.partId in ids }
            // Only a strictly newer completion overrides a bookmark, including a deliberate rewind to zero.
            if (finished != null && (unfinished == null || finished.updatedAt > unfinished.updatedAt)) {
                val next = ids.asSequence().dropWhile { it != finished.partId }.drop(1).firstOrNull()
                return SpokenStart(next ?: ids.first(), 0L)
            }
        }
        return SpokenStart(unfinished?.partId ?: ids.first(), unfinished?.position ?: 0L)
    }
}

@Entity
internal data class HistoryOption(@PrimaryKey val uid: String, val paused: Boolean)

@Dao
internal interface ListeningDao {
    @Query("SELECT * FROM ListenEvent WHERE uid=:uid AND heardAt>=:after ORDER BY heardAt DESC, event DESC LIMIT :limit")
    fun observe(uid: String, after: Long, limit: Int): Flow<List<ListenEvent>>

    @Query("SELECT paused FROM HistoryOption WHERE uid=:uid")
    fun paused(uid: String): Flow<Boolean?>

    @Query("SELECT paused FROM HistoryOption WHERE uid=:uid")
    suspend fun isPaused(uid: String): Boolean?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun setOption(option: HistoryOption)

    @Insert
    suspend fun add(event: ListenEvent)

    @Query("DELETE FROM ListenEvent WHERE uid=:uid AND (heardAt<:after OR event NOT IN (SELECT event FROM ListenEvent WHERE uid=:uid ORDER BY heardAt DESC, event DESC LIMIT 1000))")
    suspend fun trim(uid: String, after: Long)

    @Query("DELETE FROM ListenEvent WHERE uid=:uid AND event=:event")
    suspend fun remove(uid: String, event: Long)

    @Query("DELETE FROM ListenEvent WHERE uid=:uid")
    suspend fun clear(uid: String)

    @Query("DELETE FROM HistoryOption WHERE uid=:uid")
    suspend fun clearOption(uid: String)

    @Query("DELETE FROM SpokenPoint WHERE uid=:uid")
    suspend fun clearPositions(uid: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun save(point: SpokenPoint)

    @Query("UPDATE SpokenPoint SET albumId=:album WHERE uid=:uid AND albumId='' AND partId IN (:parts)")
    suspend fun bindParts(uid: String, album: String, parts: List<String>)

    @Query("SELECT * FROM SpokenPoint WHERE uid=:uid ORDER BY updatedAt DESC")
    fun positions(uid: String): Flow<List<SpokenPoint>>

    @Query("SELECT * FROM SpokenPoint WHERE uid=:uid AND partId=:id")
    suspend fun point(uid: String, id: String): SpokenPoint?
}

@Database(entities = [ListenEvent::class, SpokenPoint::class, HistoryOption::class], version = 1)
internal abstract class ListeningDatabase : RoomDatabase() {
    abstract fun listening(): ListeningDao
}

/** Separate from the disposable music cache. Serialize profile removal with in-flight writes. */
internal class ListeningStore(val dao: ListeningDao) {
    private val lock = Mutex()
    val revision = MutableStateFlow(0L)

    suspend fun record(event: ListenEvent, ticket: Long, valid: () -> Boolean) = lock.withLock {
        if (revision.value != ticket || dao.isPaused(event.uid) == true || !valid()) return@withLock
        dao.add(event)
        dao.trim(event.uid, event.heardAt - HISTORY_KEEP_MS)
    }

    suspend fun pause(uid: String, paused: Boolean) = lock.withLock {
        dao.setOption(HistoryOption(uid, paused))
        revision.value++
    }

    suspend fun clear(uid: String, profileRemoved: Boolean = false) = lock.withLock {
        revision.value++
        dao.clear(uid)
        if (profileRemoved) {
            dao.clearOption(uid)
            dao.clearPositions(uid)
        }
    }

    suspend fun acknowledge(sent: SpokenPoint, valid: () -> Boolean) = lock.withLock {
        if (dao.point(sent.uid, sent.partId) == sent && valid()) dao.save(sent.copy(dirty = false))
    }

    // A GET may outlive a seek or a pause. Compare under the same lock as the local writer.
    suspend fun importPoint(before: SpokenPoint?, point: SpokenPoint, valid: () -> Boolean) = lock.withLock {
        if (dao.point(point.uid, point.partId) == before && valid()) dao.save(point)
    }

    suspend fun bindParts(uid: String, album: String, parts: List<String>, valid: () -> Boolean) = lock.withLock {
        if (album.isBlank()) return@withLock
        for (page in parts.chunked(500)) {
            if (!valid()) return@withLock
            dao.bindParts(uid, album, page)
        }
    }

    suspend fun save(point: SpokenPoint, valid: () -> Boolean) = lock.withLock {
        val existing = dao.point(point.uid, point.partId)
        if (valid() && (existing == null || existing.updatedAt <= point.updatedAt)) dao.save(point)
    }

    companion object {
        @Volatile private var instance: ListeningStore? = null

        fun get(context: Context): ListeningStore = instance ?: synchronized(this) {
            instance ?: ListeningStore(
                Room.databaseBuilder(context.applicationContext, ListeningDatabase::class.java, "listening.db")
                    .build().listening()
            ).also { instance = it }
        }
    }
}
