package com.korenskoy.yandexmusic.data.reserve

import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.Flow
import com.korenskoy.yandexmusic.di.StreamClient
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import com.korenskoy.yandexmusic.data.download.CardStorage
import android.annotation.SuppressLint
import android.os.StatFs
import kotlinx.coroutines.CompletableDeferred
import android.content.Context
import android.util.Log
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.EncrawDecryptor
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.ResolvedStream
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.StreamQuality
import java.util.concurrent.ConcurrentHashMap
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class ReserveEntry(
    val track: TrackDetailsDto,
    val sizeBytes: Long,
    val codec: String,
    val bitrateKbps: Int,
    val addedAtMs: Long,
    val playedAtMs: Long? = null
) {
    val id: String get() = track.idString
}

/** What to throw out and what to play from the road reserve. Pure; unit-tested. */
object ReservePolicy {
    /** A track at 192 kbit/s; a reserve size in the settings is explained in these. */
    const val AVERAGE_TRACK_BYTES = 5L * 1024 * 1024

    /**
     * What to remove so that [incomingBytes] fit into [limitBytes]: what was played long ago first, then
     * tracks that never played and left the queue. Null when even that is not enough.
     */
    fun toEvict(entries: Collection<ReserveEntry>, limitBytes: Long, incomingBytes: Long, keep: Set<String>): List<String>? =
        toEvictWithWindow(entries, limitBytes, incomingBytes, hardKeep = keep, softKeep = emptySet(), allowEvictSoft = false)

    /**
     * Evicts oldest entries outside `[hardKeep] ∪ [softKeep]` first (played oldest -> unplayed oldest).
     * When [allowEvictSoft] is true (e.g. read-through caching the active FLAC track under a tight 100 MB cap),
     * allows trimming [softKeep] if needed while NEVER evicting [hardKeep].
     */
    fun toEvictWithWindow(
        entries: Collection<ReserveEntry>,
        limitBytes: Long,
        incomingBytes: Long,
        hardKeep: Set<String>,
        softKeep: Set<String>,
        allowEvictSoft: Boolean = false
    ): List<String>? {
        if (limitBytes <= 0L || incomingBytes > limitBytes) return null
        var excess = entries.sumOf { it.sizeBytes } + incomingBytes - limitBytes
        if (excess <= 0) return emptyList()
        val evicted = mutableListOf<String>()
        val protectedAll = hardKeep + softKeep
        val tierOne = entries.filter { it.id !in protectedAll }
            .sortedWith(compareBy({ it.playedAtMs == null }, { it.playedAtMs ?: it.addedAtMs }))
        for (entry in tierOne) {
            if (excess <= 0) break
            evicted += entry.id
            excess -= entry.sizeBytes
        }
        if (excess > 0 && allowEvictSoft && softKeep.isNotEmpty()) {
            val tierTwo = entries.filter { it.id in softKeep && it.id !in hardKeep }
                .sortedWith(compareBy({ it.playedAtMs == null }, { it.playedAtMs ?: it.addedAtMs }))
            for (entry in tierTwo) {
                if (excess <= 0) break
                evicted += entry.id
                excess -= entry.sizeBytes
            }
        }
        return if (excess > 0) null else evicted
    }

    /** The reserve in the order to play it with no signal: what has not been heard first, then the longest ago. */
    fun playOrder(entries: Collection<ReserveEntry>, heardLately: (String) -> Boolean): List<ReserveEntry> =
        entries.sortedWith(compareBy({ heardLately(it.id) || it.playedAtMs != null }, { it.playedAtMs ?: it.addedAtMs }))
}

/** Where the reserve lives: a folder, and the key its files are encrypted with (null: plain, the phone's own cache). */
class ReservePlace(val dir: File, val key: ByteArray? = null)

/**
 * The road reserve: tracks saved ahead while the music plays, to fall back on when the link is weak or
 * gone. It lives in the app's cache, apart from the user's downloads, and rolls over by itself — or, chosen in the
 * settings, encrypted on the SD card or the flash drive of the downloads (a head unit with little memory).
 *
 * It only ever holds the ordinary stream the service offers this app, so its size stays predictable.
 */
@Singleton
class RoadReserve(
    context: Context,
    private val okHttpClient: OkHttpClient,
    private val json: Json,
    /** Wants the reserve on the drive. */
    onDrive: Flow<Boolean> = flowOf(false),
    /** The reserve's folder on the drive with its key; null — no drive to write to (taken out, no key). */
    private val drivePlace: () -> ReservePlace? = { null }
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        @StreamClient okHttpClient: OkHttpClient,
        json: Json,
        settings: SettingsRepository,
        card: CardStorage
    ) : this(context, okHttpClient, json, settings.roadReserveOnDrive, {
        val root = card.cardRoot()
        val key = card.key()
        if (root != null && key != null) ReservePlace(File(root, "road_reserve"), key) else null
    })

    private val internal = ReservePlace(File(context.cacheDir, "road_reserve"))

    @Volatile
    private var place = internal
    private val dir: File get() = place.dir
    private val indexFile: File get() = File(dir, "index.json")
    private val mutex = Mutex()
    private val stateLock = Any()
    private val inFlightWrites = ConcurrentHashMap.newKeySet<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun tryAcquireWrite(trackId: String): Boolean = inFlightWrites.add(trackId)

    fun releaseWrite(trackId: String) {
        inFlightWrites.remove(trackId)
    }

    fun tempDirFor(): File = place.dir.apply { mkdirs() }

    /** Returns the active reserve directory path without touching disk (for ExoPlayer thread). */
    fun tempDirPath(): File = place.dir

    private val _entries = MutableStateFlow<Map<String, ReserveEntry>>(emptyMap())
    val entries: StateFlow<Map<String, ReserveEntry>> = _entries.asStateFlow()

    private val _usedBytes = MutableStateFlow(0L)
    val usedBytes: StateFlow<Long> = _usedBytes.asStateFlow()

    /** Nothing is written before the index is read: reading it clears files the index does not know. */
    private val loaded = CompletableDeferred<Unit>()
    @Volatile
    private var lastWanted = false

    init {
        scope.launch {
            try {
                mutex.withLock {
                    lastWanted = runCatching { onDrive.first() }.getOrDefault(false)
                    val initial = placeFor(lastWanted)
                    load(initial)
                    place = initial
                }
            } finally {
                loaded.complete(Unit)
            }
            // Moved between the phone and the drive: it starts afresh there, what was on the old place goes
            onDrive.distinctUntilChanged().collect { wanted ->
                lastWanted = wanted
                mutex.withLock {
                    val next = placeFor(wanted)
                    if (next.dir == place.dir) return@withLock
                    runCatching { place.dir.listFiles()?.forEach { it.delete() } }
                    // Update entries/usedBytes before flipping volatile `place` so `onDrive` observers never see stale entries
                    load(next)
                    place = next
                }
            }
        }
    }

    /** Re-checks whether the removable drive became available (mounted after boot/sleep) and switches to it. */
    fun refreshPlace() {
        scope.launch {
            loaded.await()
            mutex.withLock {
                val next = placeFor(lastWanted)
                if (next.dir == place.dir) return@withLock
                load(next)
                place = next
            }
        }
    }

    /** The drive when wanted and there (with a key to encrypt with), else the phone's cache. */
    private fun placeFor(wanted: Boolean): ReservePlace =
        if (wanted) runCatching { drivePlace() }.getOrNull()?.takeIf { it.dir.isDirectory || it.dir.mkdirs() } ?: internal else internal

    /** The reserve is encrypted on a drive now. */
    val onDrive: Boolean get() = place.key != null

    fun has(trackId: String): Boolean = trackId in _entries.value

    fun evictInMemory(trackId: String) {
        synchronized(stateLock) {
            val current = _entries.value
            if (trackId !in current) return
            val updated = current - trackId
            _entries.value = updated
            _usedBytes.value = updated.values.sumOf { it.sizeBytes }
        }
    }

    fun canFit(
        limitBytes: Long,
        incomingBytes: Long,
        hardKeep: Set<String>,
        softKeep: Set<String>,
        allowEvictSoft: Boolean = false
    ): Boolean = ReservePolicy.toEvictWithWindow(
        _entries.value.values,
        limitBytes,
        incomingBytes,
        hardKeep,
        softKeep,
        allowEvictSoft
    ) != null

    fun fileOf(trackId: String): File? = if (has(trackId)) fileFor(trackId).takeIf { it.isFile } else null

    fun qualityOf(trackId: String): StreamQuality? =
        _entries.value[trackId]?.let { StreamQuality(it.codec, it.bitrateKbps) }

    /** Space that is really free: combines StatFs (reliable on FAT32/FUSE head units) and File.usableSpace. */
    @SuppressLint("UsableSpace")
    fun freeBytes(): Long {
        val target = dir.apply { mkdirs() }
        val stat = runCatching { StatFs(target.path).availableBytes }.getOrDefault(0L)
        return maxOf(stat, target.usableSpace)
    }

    fun markPlayed(trackId: String) {
        scope.launch {
            loaded.await()
            mutex.withLock {
                val entry = _entries.value[trackId] ?: return@launch
                publish(_entries.value + (trackId to entry.copy(playedAtMs = System.currentTimeMillis())))
            }
        }
    }

    /** Saves [track] from [stream]; waits while [yieldTo] says so before opening the HTTP socket. */
    suspend fun store(
        track: TrackDetailsDto,
        stream: ResolvedStream,
        canAcceptSize: (Long) -> Boolean = { true },
        yieldTo: () -> Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        val id = track.idString
        loaded.await()
        if (!tryAcquireWrite(id)) return@withContext false
        val target = place
        val temp = File(target.dir, "$id.${System.nanoTime()}.part")
        target.dir.mkdirs()
        try {
            while (yieldTo()) {
                ensureActive()
                delay(YIELD_POLL_MS)
            }
            val rawUrl = stream.url
            val encrawKey = if (rawUrl.contains("#encraw_key=")) {
                rawUrl.substringAfter("#encraw_key=").takeIf { it.isNotBlank() }
            } else null
            val cleanUrl = if (encrawKey != null) rawUrl.substringBefore("#encraw_key=") else rawUrl

            val call = okHttpClient.newCall(Request.Builder().url(cleanUrl).build())
            val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }
            val saved = try {
                call.execute().use { response ->
                    if (!response.isSuccessful) return@use false
                    val body = response.body
                    val expectedLength = body.contentLength()
                    if (expectedLength > 0L && !canAcceptSize(expectedLength)) {
                        Log.d(TAG, "Skipping $id: size $expectedLength does not fit reserve quota")
                        return@use false
                    }
                    val headerBuf = ByteArray(16)
                    var headerSize = 0
                    var plainBytesWritten = 0L

                    val rawStream = body.byteStream()
                    val input = if (encrawKey != null) EncrawDecryptor.wrapInputStream(rawStream, encrawKey) else rawStream
                    input.use { streamIn ->
                        val bufferedFile = BufferedOutputStream(FileOutputStream(temp), WRITE_BUFFER_BYTES)
                        val output = if (target.key != null) {
                            BufferedOutputStream(CardStorage.encrypting(target.key, bufferedFile), WRITE_BUFFER_BYTES)
                        } else {
                            bufferedFile
                        }
                        output.use { out ->
                            val buffer = ByteArray(BUFFER_BYTES)
                            while (true) {
                                ensureActive()
                                val read = streamIn.read(buffer)
                                if (read < 0) break
                                if (headerSize < headerBuf.size) {
                                    val take = minOf(read, headerBuf.size - headerSize)
                                    System.arraycopy(buffer, 0, headerBuf, headerSize, take)
                                    headerSize += take
                                }
                                out.write(buffer, 0, read)
                                plainBytesWritten += read
                            }
                            out.flush()
                        }
                    }
                    if (expectedLength > 0L && plainBytesWritten != expectedLength) {
                        Log.w(TAG, "Truncated download for $id: expected $expectedLength, got $plainBytesWritten")
                        return@use false
                    }
                    if (AudioHeaderValidator.looksLikeErrorPayload(headerBuf, headerSize)) {
                        Log.w(TAG, "Rejected error payload stored instead of audio for $id")
                        return@use false
                    }
                    if (plainBytesWritten < AudioHeaderValidator.MIN_REAL_AUDIO_BYTES ||
                        !AudioHeaderValidator.isValidAudio(headerBuf, headerSize, stream.quality.codec)
                    ) {
                        Log.w(TAG, "Rejected invalid audio payload for $id (${stream.quality.codec}, $plainBytesWritten B)")
                        return@use false
                    }
                    true
                }
            } finally {
                cancelHandle?.dispose()
            }
            if (!saved) {
                temp.delete()
                return@withContext false
            }
            if (target !== place) {
                // The place changed while it downloaded
                temp.delete()
                return@withContext false
            }
            adopt(track, temp, stream.quality, encrypted = target.key != null)
        } catch (e: CancellationException) {
            temp.delete()
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Could not save $id", e)
            temp.delete()
            false
        } finally {
            releaseWrite(id)
        }
    }

    /** Takes the finished [temp] file in as the copy of [track]; a plain one is encrypted when the reserve is on a drive. */
    internal suspend fun adopt(track: TrackDetailsDto, temp: File, quality: StreamQuality, encrypted: Boolean = false): Boolean {
        loaded.await()
        val target = place
        target.dir.mkdirs()
        if (temp.length() == 0L) {
            temp.delete()
            return false
        }
        val key = target.key
        val staged = if (key != null && !encrypted) {
            val encTemp = File(target.dir, "${track.idString}.enc.${System.nanoTime()}.part")
            if (!encryptInto(key, temp, encTemp)) {
                temp.delete()
                encTemp.delete()
                return false
            }
            encTemp
        } else {
            temp
        }
        return mutex.withLock {
            if (target !== place) {
                staged.delete()
                return@withLock false
            }
            val file = fileFor(track.idString, target)
            if (!moveFile(staged, file)) {
                staged.delete()
                file.delete()
                return@withLock false
            }
            val entry = ReserveEntry(track, file.length(), quality.codec, quality.bitrateKbps, System.currentTimeMillis())
            publish(_entries.value + (track.idString to entry))
            true
        }
    }

    /** Makes room for [incomingBytes] within [limitBytes]; false when only [keep] tracks are left to remove. */
    suspend fun makeRoom(limitBytes: Long, incomingBytes: Long, keep: Set<String>): Boolean =
        makeRoomWithWindow(limitBytes, incomingBytes, hardKeep = keep, softKeep = emptySet(), allowEvictSoft = false)

    suspend fun makeRoomWithWindow(
        limitBytes: Long,
        incomingBytes: Long,
        hardKeep: Set<String>,
        softKeep: Set<String>,
        allowEvictSoft: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        loaded.await()
        mutex.withLock {
            val evict = ReservePolicy.toEvictWithWindow(
                _entries.value.values,
                limitBytes,
                incomingBytes,
                hardKeep,
                softKeep,
                allowEvictSoft
            ) ?: return@withLock false
            removeLocked(evict)
            true
        }
    }

    suspend fun remove(trackId: String) = withContext(Dispatchers.IO) {
        loaded.await()
        mutex.withLock { removeLocked(listOf(trackId)) }
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        loaded.await()
        mutex.withLock {
            val active = inFlightWrites.toSet()
            dir.listFiles()?.forEach { file ->
                val isActivePart = file.extension == "part" &&
                    active.any { id -> file.name.startsWith("$id.") || file.name.startsWith("${id}_") }
                if (!isActivePart) file.delete()
            }
            publish(emptyMap())
        }
    }

    private fun removeLocked(ids: List<String>) {
        if (ids.isEmpty()) return
        ids.forEach { fileFor(it).delete() }
        publish(_entries.value - ids.toSet())
    }

    /** On a drive "<id>.enc": the player reads such a file through the downloads' decryption. */
    private fun fileFor(trackId: String, target: ReservePlace = place) =
        File(target.dir, "$trackId." + if (target.key != null) CardStorage.EXTENSION else "audio")

    private fun encryptInto(key: ByteArray, plain: File, target: File): Boolean = runCatching {
        plain.inputStream().use { input ->
            BufferedOutputStream(
                CardStorage.encrypting(key, BufferedOutputStream(FileOutputStream(target), WRITE_BUFFER_BYTES)),
                WRITE_BUFFER_BYTES
            ).use { output ->
                input.copyTo(output, BUFFER_BYTES)
                output.flush()
            }
        }
        plain.delete()
        true
    }.onFailure { Log.w(TAG, "Could not encrypt ${plain.name}", it) }.getOrDefault(false)

    private fun load(target: ReservePlace = place) {
        val targetIndex = File(target.dir, "index.json")
        val saved = runCatching { json.decodeFromString<List<ReserveEntry>>(targetIndex.readText()) }.getOrDefault(emptyList())
        val present = saved.filter { fileFor(it.id, target).isFile }.associateBy { it.id }
        // Temp files of a download that did not finish (.part / .tmp), and files the index lost track of
        target.dir.listFiles()?.filter {
            it != targetIndex && (it.extension == "part" || it.extension == "tmp" || it.nameWithoutExtension !in present)
        }?.forEach { it.delete() }
        synchronized(stateLock) {
            _entries.value = present
            _usedBytes.value = present.values.sumOf { it.sizeBytes }
        }
    }

    /** Renames [src] to [dst] with copy+delete fallback for FAT32 / FUSE head-unit filesystems. */
    private fun moveFile(src: File, dst: File): Boolean {
        if (src.renameTo(dst)) return true
        return runCatching {
            if (dst.exists()) dst.delete()
            src.copyTo(dst, overwrite = true)
            src.delete()
            dst.isFile && dst.length() > 0L
        }.onFailure { Log.w(TAG, "Copy fallback failed for ${dst.name}", it) }.getOrDefault(false)
    }

    private fun publish(new: Map<String, ReserveEntry>) {
        synchronized(stateLock) {
            _entries.value = new
            _usedBytes.value = new.values.sumOf { it.sizeBytes }
        }
        dir.mkdirs()
        runCatching {
            val temp = File(dir, "index.tmp")
            temp.writeText(json.encodeToString<List<ReserveEntry>>(new.values.toList()))
            // Not every file system renames over an existing file
            if (!moveFile(temp, indexFile)) {
                indexFile.delete()
                moveFile(temp, indexFile)
            }
        }.onFailure { Log.w(TAG, "Could not save the index", it) }
    }

    private companion object {
        const val TAG = "RoadReserve"
        const val BUFFER_BYTES = 32 * 1024
        const val WRITE_BUFFER_BYTES = 64 * 1024
        const val YIELD_POLL_MS = 500L
    }
}
