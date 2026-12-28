package com.korenskoy.yandexmusic.data.reserve

import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.Flow
import com.korenskoy.yandexmusic.di.StreamClient
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import com.korenskoy.yandexmusic.data.download.CardStorage
import android.annotation.SuppressLint
import android.os.Build
import android.os.StatFs
import kotlinx.coroutines.CompletableDeferred
import android.content.Context
import android.util.Log
import com.korenskoy.yandexmusic.data.player.TransferProbe
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.ResolvedStream
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.StreamQuality
import java.util.concurrent.ConcurrentHashMap
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class ReserveEntry(
    val track: TrackDetailsDto,
    val sizeBytes: Long,
    val codec: String,
    val bitrateKbps: Int,
    val addedAtMs: Long,
    val playedAtMs: Long? = null,
    /** Zero keeps legacy filenames. A replacement has its own file until the new index is committed. */
    val fileRevision: Long = 0L,
    val owner: String? = null,
    val original: Boolean = false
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
    private val accountId: () -> String? = { null },
    /** The reserve's folder on the drive with its key; null — no drive to write to (taken out, no key). */
    private val drivePlace: () -> ReservePlace? = { null }
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        @StreamClient okHttpClient: OkHttpClient,
        json: Json,
        settings: SettingsRepository,
        card: CardStorage,
        auth: com.korenskoy.yandexmusic.domain.repository.AuthRepository
    ) : this(context, okHttpClient, json, settings.roadReserveOnDrive, { auth.getActiveAccount()?.uid }, {
        val root = card.cardRoot()
        val key = card.key()
        if (root != null && key != null) ReservePlace(File(root, "road_reserve"), key) else null
    })

    private val internal = ReservePlace(File(context.cacheDir, "road_reserve"))

    @Volatile
    private var place = internal
    @Volatile
    var generation: Long = 0L
        private set
    private val dir: File get() = place.dir
    private val mutex = Mutex()
    // Not in the index, but still read by the active decoder. An incoming copy uses a new revision.
    private val retired = mutableMapOf<File, String>()
    private val stateLock = Any()
    private class Writer(var background: Boolean)
    private val inFlightWrites = mutableMapOf<String, Writer>()
    private val activeStores = ConcurrentHashMap<String, Call>()
    private val pendingBytes = mutableMapOf<String, Long>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // One checkpoint per pending track, bounded by the queue depth and a shared byte budget.
    // The writer temporarily owns a detached file. All ownership transitions run under mutex on IO.
    private val prefixes = linkedMapOf<String, PrefetchPrefix>()
    private val expiries = mutableMapOf<String, Job>()
    private var prefixLimit = Long.MAX_VALUE
    private var policyEpoch = 0L

    private fun detachPrefix(id: String): PrefetchPrefix? {
        expiries.remove(id)?.cancel()
        return prefixes.remove(id)
    }

    private fun discardPrefix(id: String) {
        detachPrefix(id)?.file?.delete()
    }

    private fun discardAllPrefixes() = prefixes.keys.toList().forEach(::discardPrefix)

    private fun trimPrefix(limit: Long) {
        val owner = ownerTag()
        prefixes.values.toList().forEach { saved ->
            if (saved.owner != owner || saved.total > limit || saved.remainingMs() == 0L) discardPrefix(saved.id)
        }
        val room = minOf(PrefetchPrefix.MAX_BYTES, (limit - _usedBytes.value).coerceAtLeast(0L))
        while (prefixes.size > 4 || prefixes.values.sumOf { it.file.length() } > room) {
            discardPrefix(prefixes.keys.first())
        }
    }

    internal suspend fun updatePrefetchPolicy(limit: Long, changed: Boolean) = withContext(Dispatchers.IO) {
        mutex.withLock {
            prefixLimit = limit
            if (changed) {
                policyEpoch++
                discardAllPrefixes()
            } else trimPrefix(limit)
        }
    }

    private fun retain(saved: PrefetchPrefix, limit: Long): Boolean {
        discardPrefix(saved.id)
        prefixes[saved.id] = saved
        trimPrefix(limit)
        if (prefixes[saved.id] !== saved) return false
        expiries[saved.id] = scope.launch {
            delay(saved.remainingMs())
            mutex.withLock { if (prefixes[saved.id] === saved) discardPrefix(saved.id) }
        }
        return true
    }

    // Playback must capture byte zero even while a cancelled background socket is unwinding.
    // Under the same lock a preloader either relinquishes ownership or begins atomic publication.
    fun tryAcquireWrite(trackId: String): Boolean = synchronized(pendingBytes) {
        val current = inFlightWrites[trackId]
        if (current != null) {
            if (!current.background) return false
            cancelStore(trackId)
            pendingBytes.remove(trackId)
        }
        inFlightWrites[trackId] = Writer(background = false)
        true
    }

    fun releaseWrite(trackId: String) {
        synchronized(pendingBytes) {
            pendingBytes.remove(trackId)
            inFlightWrites.remove(trackId)
        }
    }

    /** For IO writers only. Bytes already flushed are reflected in the filesystem's free space. */
    fun reserveTemporarySpace(trackId: String, remainingBytes: Long): Boolean =
        reserveTemporarySpace(trackId, remainingBytes, null)

    private fun reserveTemporarySpace(trackId: String, remainingBytes: Long, writer: Writer?): Boolean {
        val free = freeBytes()
        val needed = remainingBytes.coerceAtLeast(0L)
        return synchronized(pendingBytes) {
            if (writer != null && inFlightWrites[trackId] !== writer) return@synchronized false
            val others = pendingBytes.entries.sumOf { (id, bytes) -> if (id == trackId) 0L else bytes }
            // Some removable filesystems return zero when no free-space measurement is available.
            val floor = (if (onDrive) 64L else 128L) * 1024 * 1024
            if (free > 0L && needed > free - others - floor) return@synchronized false
            pendingBytes[trackId] = needed
            true
        }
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
                    if (next.dir == place.dir && next.key.contentEquals(place.key)) return@withLock
                    runCatching { place.dir.listFiles()?.filterNot { it in retired }?.forEach { it.delete() } }
                    // Update entries/usedBytes before flipping volatile `place` so `onDrive` observers never see stale entries
                    load(next)
                    place = next
                    invalidateWrites()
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
                if (next.dir == place.dir && next.key.contentEquals(place.key)) return@withLock
                load(next)
                place = next
                invalidateWrites()
            }
        }
    }

    /** The drive when wanted and there (with a key to encrypt with), else the phone's cache. */
    private fun placeFor(wanted: Boolean): ReservePlace =
        if (wanted) runCatching { drivePlace() }.getOrNull()?.takeIf { it.dir.isDirectory || it.dir.mkdirs() } ?: internal else internal

    /** The reserve is encrypted on a drive now. */
    val onDrive: Boolean get() = place.key != null

    // Do not put an account name or uid in the removable-drive index.
    internal fun ownerTag(): String? = accountId()?.let {
        java.util.UUID.nameUUIDFromBytes("reserve/$it".toByteArray()).toString()
    }

    fun has(trackId: String): Boolean {
        val entry = _entries.value[trackId] ?: return false
        return entry.owner == ownerTag()
    }

    val waitingForDrive: Boolean get() = lastWanted && !onDrive

    internal suspend fun awaitInitialScan() = loaded.await()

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
        allowEvictSoft: Boolean = false,
        replacingId: String? = null
    ): Boolean = ReservePolicy.toEvictWithWindow(
        _entries.value.values.let { current -> if (replacingId == null) current else current.filterNot { it.id == replacingId } },
        limitBytes,
        incomingBytes,
        hardKeep,
        softKeep,
        allowEvictSoft
    ) != null

    fun fileOf(trackId: String): File? {
        val entry = _entries.value[trackId] ?: return null
        if (entry.owner != ownerTag()) return null
        return entryFile(entry, place).takeIf { it.isFile && it.length() == entry.sizeBytes }
    }

    fun qualityOf(trackId: String): StreamQuality? =
        _entries.value[trackId]?.let { StreamQuality(it.codec, it.bitrateKbps, it.original) }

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

    /** A player taking over this track must never wait for socket shutdown on its own thread. */
    fun cancelStore(id: String): Boolean {
        val call = activeStores[id] ?: return false
        return cancelStore(id, call)
    }

    private fun cancelStore(id: String, call: Call): Boolean {
        if (!activeStores.remove(id, call)) return false
        scope.launch { call.cancel() }
        return true
    }

    /** Called under mutex, serialized with registration before execute(). */
    private fun invalidateWrites() {
        discardAllPrefixes()
        generation++
        activeStores.forEach { (id, call) -> cancelStore(id, call) }
    }

    /** Saves [track] from [stream]; waits while [yieldTo] says so before opening the HTTP socket. */
    @OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
    suspend fun store(
        track: TrackDetailsDto,
        stream: ResolvedStream,
        canAcceptSize: (Long) -> Boolean = { true },
        putLimits: (() -> Triple<Long, Set<String>, Set<String>>)? = null,
        allowChunk: (Int) -> Boolean = { true },
        remainingBytes: () -> Long = { Long.MAX_VALUE },
        onRead: ((Int, Long, Long?) -> Unit)? = null,
        resumeOriginal: Boolean = false,
        onDeferred: (Long?) -> Unit = {},
        yieldTo: () -> Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        val id = track.idString
        val started = generation
        val owner = ownerTag()
        loaded.await()
        val writer = Writer(background = true)
        synchronized(pendingBytes) {
            if (id in inFlightWrites) return@withContext false
            inFlightWrites[id] = writer
        }
        val target = place
        val log = TransferProbe.start(id, "prefetch", 0, -1)
        val temp = File(target.dir, "$id.${System.nanoTime()}.part")
        var suspended: PrefetchPrefix? = null
        var policy = -1L
        val transfer = PrefetchTransfer(target, temp, stream, log)
        fun quota() = putLimits?.invoke()?.first ?: Long.MAX_VALUE
        try {
            target.dir.mkdirs()
            while (yieldTo()) {
                if (started != generation || synchronized(pendingBytes) { inFlightWrites[id] !== writer }) return@withContext false
                ensureActive()
                delay(YIELD_POLL_MS)
            }
            if (started != generation || remainingBytes() <= 0L) return@withContext false
            val previous = mutex.withLock {
                if (owner != ownerTag() || started != generation || target !== place) return@withContext false
                policy = policyEpoch
                trimPrefix(minOf(quota(), prefixLimit))
                detachPrefix(id)?.let { candidate ->
                    val sameTrack = candidate.id == id && candidate.generation == started && candidate.quality == stream.quality
                    val intact = candidate.file.isFile && candidate.length == plainSize(candidate.file, target)
                    val sameResource = resumeOriginal || candidate.resource == stream.url
                    if (sameTrack && intact && sameResource) candidate else {
                        candidate.file.delete()
                        null
                    }
                }
            }
            suspended = previous
            // An expiring CDN URL can rotate between resolutions. Range belongs to the original
            // resource only. Keep its paired transport key, never transplant an ETag to a new URL.
            val rawUrl = previous?.resource ?: stream.url
            val encrawKey = if (rawUrl.contains("#encraw_key=")) {
                rawUrl.substringAfter("#encraw_key=").takeIf { it.isNotBlank() }
            } else null
            val cleanUrl = if (encrawKey != null) rawUrl.substringBefore("#encraw_key=") else rawUrl

            val request = Request.Builder().url(cleanUrl).header("Accept-Encoding", "identity")
            previous?.request(request)
            val call = okHttpClient.newCall(request.build())
            fun reserveSpace(length: Long, offset: Long): Boolean {
                if (length == 0L || (length > 0L && !canAcceptSize(length))) return false
                if (length - offset > remainingBytes() || length > quota()) return false
                return reserveTemporarySpace(id, length.takeIf { it > 0 } ?: SPACE_CHECK_BYTES, writer)
            }
            mutex.withLock {
                if (started != generation || target !== place) return@withContext false
                if (policy != policyEpoch || owner != ownerTag()) return@withContext false
                synchronized(pendingBytes) {
                    if (inFlightWrites[id] !== writer) return@withContext false
                    activeStores[id] = call
                }
            }
            // A normal completion handler would wait for the blocking execute()/read() to finish.
            val cancelHandle = coroutineContext[Job]?.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
                if (cause != null) cancelStore(id, call)
            }
            val saved = try {
                ensureActive()
                transfer.receive(call, previous, encrawKey,
                    active = { started == generation && activeStores[id] === call },
                    reserveSpace = ::reserveSpace,
                    reserve = { reserveTemporarySpace(id, it, writer) },
                    quota = ::quota, remainingBytes = remainingBytes, allowChunk = allowChunk, onRead = onRead)
            } finally {
                cancelHandle?.dispose()
            }
            synchronized(pendingBytes) {
                if (!saved || inFlightWrites[id] !== writer) return@withContext false
                if (!activeStores.remove(id, call) || target !== place) return@withContext false
                writer.background = false
            }
            ensureActive()
            adopt(track, temp, stream.quality, encrypted = target.key != null, generation = started, owner = owner,
                allowEvictSoft = false, putLimits = putLimits).also { log?.event(if (it) "saved" else "rejected") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ensureActive()
            log?.event("transfer_error type=" + e.javaClass.simpleName)
            false
        } finally {
            var retained: File? = null
            try {
                val checkpoint = transfer.checkpoint(suspended, id, owner, started)
                if (checkpoint != null) {
                    withContext(NonCancellable) {
                        mutex.withLock {
                            val valid = started == generation && target === place && owner == ownerTag() &&
                                policy == policyEpoch && !_entries.value.containsKey(id)
                            if (valid && reserveTemporarySpace(id, 0L, writer) &&
                                retain(checkpoint, minOf(prefixLimit, quota()))
                            ) retained = checkpoint.file
                        }
                    }
                }
                if (transfer.retryAfterMs != null || retained != null && transfer.interrupted) {
                    onDeferred(transfer.retryAfterMs)
                }
            } finally {
                if (retained != suspended?.file) suspended?.file?.delete()
                synchronized(pendingBytes) {
                    if (inFlightWrites[id] === writer) {
                        activeStores.remove(id)
                        releaseWrite(id)
                    }
                }
                log?.event(if (retained != null) "suspended" else "close")
                if (retained != temp) temp.delete()
            }
        }
    }

    private fun plainSize(file: File, target: ReservePlace): Long =
        if (target.key == null) file.length() else CardStorage.plainLength(file)

    /** Takes the finished [temp] file in as the copy of [track]; a plain one is encrypted when the reserve is on a drive. */
    internal suspend fun adopt(
        track: TrackDetailsDto,
        temp: File,
        quality: StreamQuality,
        encrypted: Boolean = false,
        generation: Long = this.generation,
        owner: String? = ownerTag(),
        limitBytes: Long = Long.MAX_VALUE,
        hard: Set<String> = emptySet(),
        soft: Set<String> = emptySet(),
        allowEvictSoft: Boolean = true,
        putLimits: (() -> Triple<Long, Set<String>, Set<String>>)? = null
    ): Boolean = withContext(Dispatchers.IO) {
        loaded.await()
        val target = place
        val id = track.idString
        var staged = temp
        try {
            if (generation != this@RoadReserve.generation || !temp.isFile || temp.length() <= 0) return@withContext false
            if (temp.length() > limitBytes || (encrypted && target.key == null)) return@withContext false
            target.dir.mkdirs()
            val key = target.key
            if (key != null && !encrypted) {
                if (freeBytes() in 1L until temp.length()) return@withContext false
                staged = File.createTempFile("$id.enc.", ".part", target.dir)
                if (!encryptInto(key, temp, staged)) return@withContext false
            }
            mutex.withLock {
                ensureActive()
                if (generation != this@RoadReserve.generation || target !== place || owner != ownerTag()) return@withLock false
                val size = staged.length()
                if (size <= 0L) return@withLock false
                val old = _entries.value
                val others = old.values.filterNot { it.id == id }
                fun evictions(): List<String>? {
                    val limits = putLimits?.invoke() ?: Triple(limitBytes, hard, soft)
                    return ReservePolicy.toEvictWithWindow(
                        others, limits.first, size, limits.second, limits.third, allowEvictSoft
                    )
                }
                var evict = evictions() ?: return@withLock false
                val revision = if (old.containsKey(id) || fileFor(id, target).exists()) System.nanoTime() else 0L
                val entry = ReserveEntry(
                    track, size, quality.codec, quality.bitrateKbps, System.currentTimeMillis(),
                    fileRevision = revision, owner = owner, original = quality.original
                )
                val file = entryFile(entry, target)
                if (file.exists()) return@withLock false
                // Never overwrite live audio. Only the index replacement makes this complete file visible.
                var committed = false
                try {
                    if (!moveNewFile(staged, file, size)) return@withLock false
                    ensureActive()
                    if (putLimits != null) evict = evictions() ?: return@withLock false
                    val next = (old - evict.toSet()) + (id to entry)
                    if (owner != ownerTag() || !saveIndex(next)) return@withLock false
                    committed = true
                    updateEntries(next)
                    discardPrefix(id)
                    trimPrefix(minOf(putLimits?.invoke()?.first ?: limitBytes, prefixLimit))
                } finally {
                    if (!committed) file.delete()
                }
                (evict + id).forEach { oldId -> old[oldId]?.let { entryFile(it, target).delete() } }
                true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Could not commit reserve file", e)
            false
        } finally {
            staged.delete()
            if (temp != staged) temp.delete()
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
            trimPrefix(limitBytes)
            true
        }
    }

    suspend fun remove(trackId: String) = withContext(Dispatchers.IO) {
        loaded.await()
        mutex.withLock {
            discardPrefix(trackId)
            synchronized(pendingBytes) {
                if (inFlightWrites[trackId]?.background == true) {
                    cancelStore(trackId)
                    releaseWrite(trackId)
                }
            }
            removeLocked(listOf(trackId))
        }
    }

    suspend fun clear() {
        clearForPlayback(null)
    }

    internal suspend fun clearForPlayback(activeId: String?): Boolean = withContext(Dispatchers.IO) {
        loaded.await()
        mutex.withLock {
            invalidateWrites()
            if (activeId != null) fileOf(activeId)?.let { retired[it] = activeId }
            val released = releaseRetiredLocked(activeId)
            val active = synchronized(pendingBytes) { inFlightWrites.keys.toSet() }
            val directory = dir
            val files = directory.listFiles()
            var deleted = released && (files != null || !directory.exists())
            files?.forEach { file ->
                val isActivePart = file.extension == "part" &&
                    active.any { id -> file.name.startsWith("$id.") || file.name.startsWith("${id}_") }
                if (isActivePart || file in retired) return@forEach
                if (!file.delete() && file.exists()) deleted = false
            }
            val saved = saveIndex(emptyMap(), directory)
            updateEntries(emptyMap())
            saved && deleted
        }
    }

    internal suspend fun releaseRetired(activeId: String?): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock { releaseRetiredLocked(activeId) }
    }

    private fun releaseRetiredLocked(activeId: String?): Boolean {
        var success = true
        val iterator = retired.iterator()
        while (iterator.hasNext()) {
            val (file, id) = iterator.next()
            if (id == activeId) continue
            if (!file.exists() || file.delete()) iterator.remove() else success = false
        }
        return success
    }

    private fun removeLocked(ids: List<String>) {
        if (ids.isEmpty()) return
        ids.forEach { fileFor(it).delete() }
        publish(_entries.value - ids.toSet())
    }

    /** On a drive "<id>.enc": the player reads such a file through the downloads' decryption. */
    private fun fileFor(trackId: String, target: ReservePlace = place): File =
        audioFile(trackId, _entries.value[trackId]?.fileRevision ?: 0L, target)

    private fun entryFile(entry: ReserveEntry, target: ReservePlace): File =
        audioFile(entry.id, entry.fileRevision, target)

    private fun audioFile(id: String, revision: Long, target: ReservePlace): File {
        val base = if (revision == 0L) id else "$id.$revision"
        return File(target.dir, "$base." + if (target.key != null) CardStorage.EXTENSION else "audio")
    }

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
        val owner = ownerTag()
        // Previous builds kept a single account's reserve and cleared it on logout.
        val present = saved.filter { it.owner == null || it.owner == owner }.map {
            if (it.owner == null) it.copy(owner = owner) else it
        }.filter {
            val file = entryFile(it, target)
            it.sizeBytes > 0L && file.isFile && file.length() == it.sizeBytes
        }.associateBy { it.id }
        if (owner != null && saved.any { it.owner == null }) saveIndex(present, target.dir)
        val referenced = present.values.mapTo(HashSet()) { entryFile(it, target).name }
        // Temp files of a download that did not finish (.part / .tmp), and files the index lost track of
        target.dir.listFiles()?.filter {
            it != targetIndex && it.name !in referenced && it !in retired
        }?.forEach { it.delete() }
        synchronized(stateLock) {
            _entries.value = present
            _usedBytes.value = present.values.sumOf { it.sizeBytes }
        }
    }

    /** Destination is unreferenced until the index swap. Cross-volume copies never overwrite live files. */
    private fun moveNewFile(src: File, dst: File, size: Long): Boolean {
        if (!src.renameTo(dst)) {
            if (freeBytes() in 1L until size) return false
            src.copyTo(dst, overwrite = false)
        }
        return dst.isFile && dst.length() == size
    }

    private fun updateEntries(new: Map<String, ReserveEntry>) {
        synchronized(stateLock) {
            _entries.value = new
            _usedBytes.value = new.values.sumOf { it.sizeBytes }
        }
    }

    private fun publish(new: Map<String, ReserveEntry>) {
        saveIndex(new)
        updateEntries(new)
    }

    private fun saveIndex(new: Map<String, ReserveEntry>, dir: File = this.dir): Boolean {
        val indexFile = File(dir, "index.json")
        val temp = File(dir, "index.tmp")
        return try {
            dir.mkdirs()
            temp.writeText(json.encodeToString<List<ReserveEntry>>(new.values.toList()))
            // Same-directory POSIX rename on Android. A provider unable to replace atomically
            // must keep the previous index intact rather than delete and retry.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Files.move(temp.toPath(), indexFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                true
            } else {
                temp.renameTo(indexFile)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not save the index", e)
            false
        } finally {
            temp.delete()
        }
    }

    private companion object {
        const val TAG = "RoadReserve"
        const val BUFFER_BYTES = 32 * 1024
        const val SPACE_CHECK_BYTES = 1024L * 1024L
        const val WRITE_BUFFER_BYTES = 64 * 1024
        const val YIELD_POLL_MS = 500L
    }
}
