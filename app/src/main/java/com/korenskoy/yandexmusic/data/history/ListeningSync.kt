package com.korenskoy.yandexmusic.data.history

import android.content.Context
import android.os.SystemClock
import com.korenskoy.yandexmusic.data.dto.AlbumDto
import com.korenskoy.yandexmusic.data.dto.AlbumKind
import com.korenskoy.yandexmusic.data.dto.ResponseWrapper
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.dto.parseIsoMillis
import com.korenskoy.yandexmusic.data.network.TimeSync
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.domain.repository.AccountSession
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.ResponseBody
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.http.*
import kotlin.math.roundToLong
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
internal data class ShelfPage(val entities: List<ShelfEntity>? = null, val pager: ShelfPager? = null)
@Serializable
internal data class ShelfPager(val total: Int? = null)
@Serializable
internal data class ShelfEntity(val album: AlbumDto? = null, val track: TrackDetailsDto? = null)

/** A partially understood shelf can add or enrich albums but cannot prove a removal. */
internal data class SpokenShelf(val albums: List<AlbumDto>, val complete: Boolean)

private fun ShelfEntity.spokenAlbum(): AlbumDto? =
    album?.takeIf { it.kind != AlbumKind.MUSIC && !it.idString.isNullOrBlank() }

@Serializable
internal data class ProgressQuery(
    val lastSyncTimestamp: String,
    val trackStreams: List<StreamPoint>
)

@Serializable
internal data class ProgressPage(
    val lastSyncTimestamp: String? = null,
    val trackStreams: List<StreamPoint>? = null
) {
    // The service omits the array on an empty profile. A missing envelope is a failed read.
    fun entries(): List<StreamPoint>? = trackStreams ?: if (parseIsoMillis(lastSyncTimestamp) != null) emptyList() else null
}

@Serializable
internal data class StreamPoint(
    val trackId: kotlinx.serialization.json.JsonElement? = null, val positionSec: Double? = null, val trackLengthSec: Double? = null,
    val finished: Boolean? = null, val timestamp: String? = null
) {
    fun point(owner: String, previous: SpokenPoint?, now: Long): SpokenPoint? {
        val id = (trackId as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) } ?: return null
        val updated = parseIsoMillis(timestamp) ?: return null
        val pos = positionSec?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
        val duration = trackLengthSec?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        if (pos > duration + 1 || finished == null) return null
        if (updated !in 1..(now + 60_000)) return null
        return SpokenPoint(owner, id, previous?.albumId.orEmpty(), (pos * 1000).roundToLong(),
            (duration * 1000).roundToLong(), updated, finished, dirty = false)
    }
}

internal interface ListeningApi {
    @GET("non-music/bookshelf/liked")
    suspend fun shelf(@Tag session: AccountSession, @Query("page") page: Int,
        @Query("pageSize") size: Int): ResponseWrapper<ShelfPage>

    @GET("music-history")
    suspend fun history(@Tag session: AccountSession, @Query("fullModelsCount") count: Int): ResponseWrapper<JsonObject>

    @POST("streams/progress/sync")
    suspend fun progress(@Tag session: AccountSession, @Body query: ProgressQuery): ResponseWrapper<ProgressPage>

    @POST("streams/progress/save-current")
    suspend fun save(@Tag session: AccountSession, @Query("trackId") id: String,
        @Query("positionSec") position: Double, @Query("trackLengthSec") length: Double,
        @Query("finished") finished: Boolean, @Query("timestamp") timestamp: String): Response<ResponseBody>
}

// A successful save may have no body. A negative acknowledgement must remain retryable.
private fun Response<ResponseBody>.accepted(): Boolean {
    if (!isSuccessful) {
        errorBody()?.close()
        return false
    }
    val raw = body()?.use { it.string() }.orEmpty()
    if (raw.isBlank()) return true
    val envelope = Json.parseToJsonElement(raw) as? JsonObject ?: return false
    if (envelope["error"]?.let { it != JsonNull } == true) return false
    return when (val result = envelope["result"]) {
        null, JsonNull -> false
        is JsonPrimitive -> result.content == "ok" || result.content == "true"
        is JsonObject -> result["error"].let { it == null || it == JsonNull } &&
            (result["success"] as? JsonPrimitive)?.contentOrNull == "true"
        else -> false
    }
}

private fun SpokenPoint.canUpload(): Boolean {
    if (partId.isEmpty() || !partId.all(Char::isDigit)) return false
    return duration > 0 && position in 0L..duration
}

internal fun choosePoint(local: SpokenPoint?, remote: SpokenPoint): SpokenPoint =
    if (local != null && local.updatedAt >= remote.updatedAt) local else remote

/** Requests share the existing authenticated client. Never submit local audio or guess a listening time. */
@Singleton
class ListeningSync @Inject constructor(
    retrofit: Retrofit,
    private val auth: AuthRepository,
    @param:ApplicationContext private val context: Context
) {
    internal val api = retrofit.create(ListeningApi::class.java)
    private val catalog by lazy { retrofit.create(YandexMusicApi::class.java) }
    private val lock = Mutex()

    // A successful merge covers every part, including parts not linked to an album yet.
    // Reuse only within this login, and never skip the read before an upload.
    private data class Merged(val uid: String, val generation: Long, val atMs: Long)
    @Volatile private var lastMerge: Merged? = null

    private fun recentlyMerged(owner: AccountSession): Boolean {
        val merge = lastMerge ?: return false
        return merge.uid == owner.uid && merge.generation == auth.sessionGeneration &&
            SystemClock.elapsedRealtime() - merge.atMs in 0L..2_000L
    }

    internal suspend fun beforePlayback(uid: String) {
        val owner = session()?.takeIf { it.uid == uid } ?: return
        if (recentlyMerged(owner)) return
        // An album refresh may already hold the mutex. Recheck after it releases
        // and fall back to Room if the service cannot respond in time.
        withTimeoutOrNull(2_000L) { reconcile(owner, upload = false, reuseRecent = true) }
    }

    private val store by lazy { ListeningStore.get(context) }

    internal fun session(): AccountSession? =
        AccountSession.capture(auth)?.takeIf { it.uid != "me" && auth.getActiveAccount()?.hasVerifiedActivePlus() == true }

    private suspend fun <T> optional(block: suspend () -> T): T? = try {
        withTimeoutOrNull(12_000) { block() }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    internal suspend fun shelf(uid: String): SpokenShelf? = optional {
        val owner = session()?.takeIf { it.uid == uid } ?: return@optional null
        val result = mutableListOf<AlbumDto>()
        var count = 0
        var complete = true
        for (page in 0 until 40) {
            val response = api.shelf(owner, page, 50).takeIf { it.error == null }?.result
                ?: return@optional null
            owner.checkCurrent()
            val entries = response.entities ?: if (response.pager?.total == 0) emptyList() else return@optional null
            for (entry in entries) {
                val album = entry.spokenAlbum()
                if (album != null) {
                    result.add(album.copy(volumes = emptyList()))
                } else if (entry.album != null || entry.track?.idString.isNullOrBlank()) {
                    complete = false
                }
            }
            count += entries.size
            val total = response.pager?.total
            val lastPage = if (total != null) count >= total else entries.size < 50
            if (lastPage) {
                return@optional SpokenShelf(result.distinctBy { it.idString }, complete && (total == null || count == total))
            }
            if (entries.isEmpty()) return@optional null
        }
        null
    }

    internal suspend fun readProgress(owner: AccountSession) =
        api.progress(owner, ProgressQuery("1970-01-01T00:00:00.000Z", emptyList()))
            .takeIf { it.error == null }?.result?.entries()

    /** Opening an album never waits for a network round trip to display the local bookmark. */
    internal suspend fun refreshAlbum(uid: String, album: String, ids: List<String>) {
        val owner = session()?.takeIf { it.uid == uid } ?: return
        if (ids.isEmpty() || album.isBlank()) return
        store.bindParts(uid, album, ids, owner::current)
        withTimeoutOrNull(4500) { reconcile(owner, upload = false) }
        store.bindParts(uid, album, ids, owner::current)
    }

    /** Progress received on another device contains track IDs only. Resolve one bounded batch on demand. */
    internal suspend fun resolveRecent(uid: String, albums: Set<String>, includeFinished: Boolean = false) {
        val owner = session()?.takeIf { it.uid == uid } ?: return
        if (albums.isEmpty()) return
        val ids = store.dao.positions(uid).first().asSequence()
            .filter { if (it.finished) includeFinished else it.position in 0 until it.duration }
            .takeWhile { it.albumId !in albums }
            .filter { it.albumId.isBlank() && it.partId.isNotBlank() && it.partId.all(Char::isDigit) }
            .take(24).map { it.partId }.toList()
        if (ids.isEmpty()) return
        val tracks = withTimeoutOrNull(2500) {
            optional { catalog.getTracksMetadata(ids, owner).takeIf { it.error == null }?.result }
        } ?: return
        owner.checkCurrent()
        for ((id, rows) in tracks.filter { it.idString in ids }.groupBy { it.idString }) {
            val parent = rows.flatMap { it.albums }.mapNotNull { (it.id as? JsonPrimitive)?.contentOrNull }
                .distinct().singleOrNull() ?: continue
            if (parent in albums) store.bindParts(uid, parent, listOf(id), owner::current)
        }
    }

    internal suspend fun reconcile() {
        val owner = session() ?: return
        reconcile(owner, upload = true)
    }

    // Under lock. Retry missing items after fresh edits, oldest failure first. A new edit of the same
    // part is a different point. Keep the durable row dirty until it is actually acknowledged.
    private val unavailable = linkedSetOf<SpokenPoint>()
    private var retryGeneration: Long? = null

    private fun nextBatch(pending: Sequence<SpokenPoint>, generation: Long): List<SpokenPoint> {
        if (retryGeneration != generation) {
            unavailable.clear()
            retryGeneration = generation
        }
        if (unavailable.isEmpty()) return pending.take(12).toList()
        val current = pending.toSet()
        unavailable.retainAll(current)
        return (current.asSequence().filterNot { it in unavailable } + unavailable.asSequence()).take(12).toList()
    }

    private suspend fun reconcile(owner: AccountSession, upload: Boolean, reuseRecent: Boolean = false) = lock.withLock {
        if (!owner.current() || (reuseRecent && recentlyMerged(owner))) return@withLock
        val generation = auth.sessionGeneration
        val local = store.dao.positions(owner.uid).first().associateBy { it.partId }
        // Slow replies must not renew the cache as if the snapshot were taken on arrival.
        val requestedAt = SystemClock.elapsedRealtime()
        val rows = optional { readProgress(owner) } ?: return@withLock
        owner.checkCurrent()
        val uncertain = mutableSetOf<String>()
        val remote = rows.mapNotNull { row ->
            val id = (row.trackId as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            row.point(owner.uid, local[id], TimeSync.currentTimeMillis()) ?: run { uncertain.add(id); null }
        }.sortedBy { it.updatedAt }.associateBy { it.partId }
        for ((id, point) in remote) {
            val previous = local[id]
            if (previous?.dirty == true && previous.copy(dirty = false) == point && id !in uncertain) {
                // A previous response may have been lost after the server committed this exact edit.
                store.acknowledge(previous, owner::current)
            } else if (choosePoint(previous, point) == point && previous != point) {
                store.importPoint(previous, point, owner::current)
            }
        }
        owner.checkCurrent()
        if (uncertain.isEmpty()) lastMerge = Merged(owner.uid, generation, requestedAt)
        if (!upload) return@withLock
        // Never push a stale offline cursor over a newer deliberate rewind. A failed transfer stays dirty.
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val pending = local.values.asSequence().filter { it.dirty && it.canUpload() }
            .filter { it.partId !in uncertain && it.updatedAt > (remote[it.partId]?.updatedAt ?: 0L) }
        for (point in nextBatch(pending, generation)) {
            val id = point.partId
            owner.checkCurrent()
            if (store.dao.point(owner.uid, id) != point) continue
            val saved = optional {
                api.save(owner, id, point.position / 1000.0, point.duration / 1000.0,
                    point.finished, format.format(Date(point.updatedAt))).let { it.code() to it.accepted() }
            } ?: break
            when {
                saved.second -> {
                    store.acknowledge(point, owner::current)
                    unavailable.remove(point)
                }
                saved.first == 404 || saved.first == 410 -> {
                    unavailable.remove(point)
                    unavailable.add(point)
                }
                else -> break // Session, service or network failure.
            }
        }
    }
}
