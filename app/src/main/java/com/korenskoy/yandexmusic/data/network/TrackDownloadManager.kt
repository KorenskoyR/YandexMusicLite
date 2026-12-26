package com.korenskoy.yandexmusic.data.network

import java.io.IOException
import android.net.Uri
import android.os.StatFs
import android.util.Log
import com.korenskoy.yandexmusic.data.download.UsbStorage
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.reserve.RoadReserve
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Mutex
import com.korenskoy.yandexmusic.data.download.CardStorage
import android.content.Context
import com.korenskoy.yandexmusic.data.reserve.AudioHeaderValidator
import com.korenskoy.yandexmusic.di.StreamClient
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import javax.inject.Inject
import javax.inject.Singleton

data class DownloadProgressInfo(
    val current: Int,
    val total: Int,
    val currentTrackTitle: String = "",
    val currentArtistName: String = "",
    val percent: Float = if (total > 0) current.toFloat() / total else 0f
)

@Singleton
class TrackDownloadManager(
    private val context: Context,
    private val okHttpClient: OkHttpClient,
    /** Null in tests that do not need the card. */
    private val card: CardStorage? = null,
    /** Null in tests that do not need a flash drive. */
    private val usb: UsbStorage? = null,
    private val lazyInit: Boolean = false
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        @StreamClient okHttpClient: OkHttpClient,
        card: CardStorage,
        usb: UsbStorage
    ) : this(context, okHttpClient, card, usb, lazyInit = true)

    /** Where a downloaded track lives. */
    enum class Place { INTERNAL, CARD, USB }

    private val tracksDir = File(context.filesDir, "tracks")
    private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val statsLock = Any()

    private fun ensureTracksDir(): File = tracksDir.apply { if (!exists()) mkdirs() }

    /** The card's folder while a card is in; its files are encrypted ("<id>.enc"). */
    private fun cardDir(): File? = card?.cardTracksDir()

    private fun internalFile(trackId: String) = File(tracksDir, "$trackId.mp3")
    private fun cardFile(dir: File, trackId: String) = File(dir, "$trackId.${CardStorage.EXTENSION}")

    /** True when new downloads go to the card: chosen in the settings, and the card is in and usable. */
    private fun downloadsToCard(): Boolean = usb?.wanted?.value != true && card?.wanted?.value == true && card.cardUsable

    /** True when new downloads go to the flash drive: chosen, the drive is in, and the key is there. */
    private fun downloadsToUsb(): Boolean = usb?.wanted?.value == true && card?.key() != null && usb.present

    /** Tracks on the flash drive by id, as last listed ("<id>.enc"). */
    @Volatile
    private var usbFiles: Map<String, UsbStorage.Entry> = emptyMap()

    private fun usbName(trackId: String) = "$trackId.${CardStorage.EXTENSION}"

    private val _downloadedTrackIds = MutableStateFlow<Set<String>>(emptySet())
    val downloadedTrackIds = _downloadedTrackIds.asStateFlow()

    private val _cacheSizeBytes = MutableStateFlow<Long>(0L)
    val cacheSizeBytes = _cacheSizeBytes.asStateFlow()

    private val _downloadProgress = MutableStateFlow<DownloadProgressInfo?>(null)
    val downloadProgress = _downloadProgress.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError = _lastError.asStateFlow()

    fun reportError(message: String?) {
        _lastError.value = message
    }

    // Before init: declared after it, this empty value would overwrite what init reads from the disk
    @Volatile
    private var savedQualities: Map<String, TrackPreloadManager.StreamQuality> = emptyMap()

    @Volatile
    private var fileSizesById: Map<String, Long> = emptyMap()

    private val initialScan: Job? = if (lazyInit) {
        initScope.launch { initializeStorage() }
    } else {
        initializeStorage()
        null
    }

    internal suspend fun awaitInitialScan() {
        initialScan?.join()
    }

    private fun initializeStorage() {
        // Remove leftover temp files from a download the previous process did not finish.
        ensureTracksDir().listFiles()?.filter { it.extension == "tmp" }?.forEach { it.delete() }
        cardDir()?.listFiles()?.filter { it.extension == "tmp" }?.forEach { it.delete() }
        updateCacheStats()
    }

    fun isExternalDestination(): Boolean = downloadsToUsb() || downloadsToCard()

    /** Free bytes in the app's internal track directory, or null when StatFs cannot measure. */
    @Suppress("UsableSpace")
    fun internalFreeBytes(): Long? {
        val target = ensureTracksDir()
        val stat = runCatching { StatFs(target.path).availableBytes }.getOrDefault(0L)
        return maxOf(stat, target.usableSpace).takeIf { it > 0L }
    }

    /** Available bytes on the currently active download destination (USB, SD card, or internal storage). */
    fun targetFreeBytes(): Long? = when {
        downloadsToUsb() -> usb?.freeBytes()?.takeIf { it > 0L }
        downloadsToCard() -> card?.freeBytes()?.takeIf { it > 0L }
        else -> internalFreeBytes()
    }

    /** Re-reads both places, for instance after the card was put in or taken out. */
    fun refresh() = updateCacheStats()

    private fun updateCacheStats() = synchronized(statsLock) {
        val internal = tracksDir.listFiles()?.toList().orEmpty()
        val onCard = cardDir()?.listFiles()?.toList().orEmpty()
        val all = internal + onCard
        val files = internal.filter { it.extension == "mp3" && it.length() > 0 } +
            onCard.filter { it.extension == CardStorage.EXTENSION && it.length() > 0 }
        val usbEntries = usb?.files().orEmpty()
            .filter { (name, entry) -> name.endsWith(".${CardStorage.EXTENSION}") && entry.size > 0 }
            .mapKeys { (name, _) -> name.removeSuffix(".${CardStorage.EXTENSION}") }
        usbFiles = usbEntries
        savedQualities = all.filter { it.extension == "quality" }.mapNotNull { file ->
            runCatching {
                val (codec, kbps) = file.readText().split(':')
                file.nameWithoutExtension to TrackPreloadManager.StreamQuality(codec, kbps.trim().toInt())
            }.getOrNull()
        }.toMap()
        val sizes = HashMap<String, Long>(files.size + usbEntries.size)
        for ((id, entry) in usbEntries) sizes[id] = entry.size
        for (f in files) sizes[f.nameWithoutExtension] = f.length()
        fileSizesById = sizes
        _downloadedTrackIds.value = files.map { it.nameWithoutExtension }.toSet() + usbEntries.keys
        _cacheSizeBytes.value = files.sumOf { it.length() } + usbEntries.values.sumOf { it.size }
    }

    fun setDownloadProgress(progress: DownloadProgressInfo?) {
        _downloadProgress.value = progress
    }

    /** The internal file, or the encrypted one on the card while the card is in. */
    fun getLocalTrackFile(trackId: String): File? {
        val file = internalFile(trackId)
        if (file.exists() && file.length() > 0) return file
        val onCard = cardDir()?.let { cardFile(it, trackId) } ?: return null
        return if (onCard.exists() && onCard.length() > 0) onCard else null
    }

    /** How much the files of [trackIds] take on the device, served from the in-memory size index (no disk stat). */
    fun sizeOf(trackIds: Collection<String>): Long = trackIds.distinct().sumOf { fileSizesById[it] ?: 0L }

    fun isTrackDownloaded(trackId: String): Boolean {
        return getLocalTrackFile(trackId) != null || trackId in usbFiles
    }

    /**
     * What the player opens for a downloaded track: the file, or the document on the flash drive while the
     * drive is in. Disk and system access: call off the main thread.
     */
    fun localTrackUri(trackId: String): String? {
        getLocalTrackFile(trackId)?.let { return Uri.fromFile(it).toString() }
        val onUsb = usbFiles[trackId]?.takeIf { usb?.present == true }
        if (onUsb != null) return onUsb.uri.toString()
        // Listed as downloaded, but not there: the card or the drive went without the system saying so.
        // The list is read again, so the track counts as not downloaded and plays from the network.
        if (trackId in _downloadedTrackIds.value) updateCacheStats()
        return null
    }

    /** Main-thread friendly check against the in-memory index (no disk access). */
    fun isKnownDownloaded(trackId: String): Boolean = trackId in _downloadedTrackIds.value

    /** Codec and bitrate a downloaded file was saved in; null for files from before 1.6 (the best MP3 then). */
    fun downloadedQuality(trackId: String): TrackPreloadManager.StreamQuality? = savedQualities[trackId]

    /**
     * Saves the track for offline listening. With [replace] an existing copy is swapped for the new one
     * only once the new file is complete (a better quality), so the track stays playable meanwhile.
     * The file keeps the `.mp3` name whatever the codec: the player detects the format from its content.
     */
    suspend fun downloadTrack(
        trackId: String,
        url: String,
        quality: TrackPreloadManager.StreamQuality? = null,
        replace: Boolean = false,
        stillRequested: () -> Boolean = { true },
        onTemporaryFailure: () -> Unit = {}
    ): Boolean {
        // One download per track: several jobs may want it at once (all liked, the like just given, a playlist,
        // the quality upgrade), and they would write the same temporary file together. The others wait and
        // find the finished file.
        // The locks stay in the map: dropping one while a job is about to take it would let two in again
        return trackLocks.getOrPut(trackId) { Mutex() }.withLock {
            stillRequested() && downloadNow(trackId, url, quality, replace, stillRequested, onTemporaryFailure)
        }
    }

    private val trackLocks = ConcurrentHashMap<String, Mutex>()

    /** A reserve writer should give a permanent download or removal of this id priority. */
    fun isDownloading(trackId: String): Boolean = trackLocks[trackId]?.isLocked == true

    /** A selected removable destination remains selected even while the drive is disconnected. */
    private fun externalStorageSelected(): Boolean = card?.wanted?.value == true || usb?.wanted?.value == true

    /**
     * Copying is deliberately limited to internal storage. External destinations still go through their
     * normal protected writer. Never move or unlink the reserve file: the player may be reading it.
     */
    internal suspend fun copyFromReserve(
        track: TrackDetailsDto,
        quality: TrackPreloadManager.StreamQuality,
        reserve: RoadReserve,
        stillRequested: () -> Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        val id = track.idString
        if (id.isBlank() || !id.all { it in '0'..'9' }) return@withContext false
        if (track.isLocal || track.isRadio || track.available == false) return@withContext false
        if (externalStorageSelected()) return@withContext false
        awaitInitialScan()
        reserve.awaitInitialScan()
        trackLocks.getOrPut(id) { Mutex() }.withLock {
            if (isTrackDownloaded(id)) {
                if (!isKnownDownloaded(id)) updateCacheStats()
                return@withLock true
            }
            val generation = reserve.generation
            val entry = reserve.entries.value[id] ?: return@withLock false
            val source = reserve.fileOf(id) ?: return@withLock false
            if (reserve.onDrive || entry.track.realId != track.realId || entry.track.durationMs != track.durationMs) return@withLock false
            if (entry.sizeBytes < AudioHeaderValidator.MIN_REAL_AUDIO_BYTES || source.length() != entry.sizeBytes) return@withLock false
            if (!entry.codec.equals(quality.codec, ignoreCase = true) || entry.bitrateKbps != quality.bitrateKbps) return@withLock false
            if (!stillRequested()) return@withLock false

            val file = internalFile(id)
            val temp = File(ensureTracksDir(), "$id.reserve.tmp")
            try {
                val ctx = currentCoroutineContext()
                source.inputStream().use { input ->
                    FileOutputStream(temp).use { output ->
                        copyAndValidate(ctx, input, output, id, entry.sizeBytes, entry.codec)
                        output.fd.sync()
                    }
                }
                ctx.ensureActive()
                if (generation != reserve.generation || reserve.entries.value[id] !== entry || source != reserve.fileOf(id)) return@withLock false
                if (externalStorageSelected() || !stillRequested()) return@withLock false
                if (file.exists() || !temp.renameTo(file)) return@withLock false
                try {
                    File(tracksDir, "$id.quality").writeText("${entry.codec}:${entry.bitrateKbps}")
                } finally {
                    updateCacheStats()
                }
                _lastError.value = null
                true
            } catch (_: IOException) {
                // A drive change, damaged entry or failed write falls back to the ordinary download path.
                false
            } finally {
                temp.delete()
            }
        }
    }

    private suspend fun downloadNow(
        trackId: String,
        url: String,
        quality: TrackPreloadManager.StreamQuality?,
        replace: Boolean,
        stillRequested: () -> Boolean,
        onTemporaryFailure: () -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        if (!replace && isTrackDownloaded(trackId)) return@withContext true
        ensureTracksDir()

        val toUsb = downloadsToUsb()
        val toCard = !toUsb && downloadsToCard()
        val key = if (toCard || toUsb) card?.key() else null
        val dir = if (toCard && key != null) cardDir() ?: tracksDir else tracksDir
        val encrypted = dir != tracksDir || (toUsb && key != null)
        val file = if (dir != tracksDir) cardFile(dir, trackId) else internalFile(trackId)
        val tempFile = File(dir, "$trackId.tmp")

        fun failed(error: Exception, temporary: Boolean): Boolean {
            tempFile.delete()
            if (!stillRequested()) return false
            if (temporary) onTemporaryFailure()
            Log.w("TrackDownloadManager", "Download failed: ${error.javaClass.simpleName}")
            _lastError.value = error.message
            return false
        }

        val encrawKey = if (url.contains("#encraw_key=")) {
            url.substringAfter("#encraw_key=").takeIf { it.isNotBlank() }
        } else null
        val cleanUrl = if (encrawKey != null) url.substringBefore("#encraw_key=") else url

        try {
            if (!stillRequested()) return@withContext false
            val request = Request.Builder().url(cleanUrl).build()
            val ctx = currentCoroutineContext()
            val call = okHttpClient.newCall(request)
            val cancelHandle = ctx[Job]?.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }
            if (toUsb && key != null) {
                val written = try {
                    call.execute().use { response ->
                        if (retryableDownloadStatus(response.code)) onTemporaryFailure()
                        if (!response.isSuccessful) return@use false
                        val body = response.body
                        val expectedLength = body.contentLength()
                        val rawStream = body.byteStream()
                        val inputStream = if (encrawKey != null) EncrawDecryptor.wrapInputStream(rawStream, encrawKey) else rawStream
                        if (!stillRequested()) return@use false
                        usb?.put(usbName(trackId), stillRequested = stillRequested) { out ->
                            inputStream.use { input ->
                                BufferedOutputStream(
                                    CardStorage.encrypting(key, BufferedOutputStream(out, WRITE_BUFFER_BYTES)),
                                    WRITE_BUFFER_BYTES
                                ).use { target ->
                                    copyAndValidate(ctx, input, target, trackId, expectedLength, quality?.codec)
                                    target.flush()
                                }
                            }
                        } == true
                    }
                } finally {
                    cancelHandle?.dispose()
                }
                if (!written || !stillRequested()) return@withContext false
                val qualityFile = File(tracksDir, "$trackId.quality")
                if (quality != null) qualityFile.writeText("${quality.codec}:${quality.bitrateKbps}") else qualityFile.delete()
                internalFile(trackId).delete()
                cardDir()?.let { cardFile(it, trackId).delete(); File(it, "$trackId.quality").delete() }
                _lastError.value = null
                updateCacheStats()
                return@withContext true
            }

            val isSuccess = try {
                call.execute().use { response ->
                    if (retryableDownloadStatus(response.code)) onTemporaryFailure()
                    if (!response.isSuccessful) return@use false
                    val body = response.body
                    val expectedLength = body.contentLength()
                    val rawStream = body.byteStream()
                    val inputStream = if (encrawKey != null) EncrawDecryptor.wrapInputStream(rawStream, encrawKey) else rawStream
                    inputStream.use { input ->
                        val bufferedFile = BufferedOutputStream(FileOutputStream(tempFile), WRITE_BUFFER_BYTES)
                        // On the card the file is written encrypted; the stream itself is untouched
                        val target = if (encrypted && key != null) {
                            BufferedOutputStream(CardStorage.encrypting(key, bufferedFile), WRITE_BUFFER_BYTES)
                        } else {
                            bufferedFile
                        }
                        target.use { out ->
                            copyAndValidate(ctx, input, out, trackId, expectedLength, quality?.codec)
                            out.flush()
                        }
                    }
                    true
                }
            } finally {
                cancelHandle?.dispose()
            }

            ctx.ensureActive()
            if (!isSuccess || !stillRequested()) {
                tempFile.delete()
                return@withContext false
            }

            // Prefer atomic rename-over-target so an existing copy survives if rename fails.
            replaceAtomically(tempFile, file)
            val qualityFile = File(dir, "$trackId.quality")
            if (quality != null) qualityFile.writeText("${quality.codec}:${quality.bitrateKbps}") else qualityFile.delete()
            // A replaced copy in the other place goes, so a track is never kept twice
            removeOtherCopy(trackId, keep = file)
            usbFiles[trackId]?.let { usb?.delete(it.uri) }
            _lastError.value = null
            updateCacheStats()
            return@withContext true
        } catch (e: CancellationException) {
            tempFile.delete()
            throw e
        } catch (e: java.net.SocketException) {
            failed(e, temporary = true)
        } catch (e: java.net.UnknownHostException) {
            failed(e, temporary = true)
        } catch (e: java.io.InterruptedIOException) {
            failed(e, temporary = true)
        } catch (e: java.io.EOFException) {
            failed(e, temporary = true)
        } catch (e: Exception) {
            failed(e, temporary = false)
        }
    }

    suspend fun removeTrack(trackId: String, current: () -> Boolean = { true }) = withContext(Dispatchers.IO) {
        trackLocks.getOrPut(trackId) { Mutex() }.withLock {
            if (!current()) return@withLock
            var removed = usbFiles[trackId]?.let { usb?.delete(it.uri) } == true
            for (dir in listOfNotNull(tracksDir, cardDir())) {
                File(dir, "$trackId.quality").delete()
                for (file in listOf(internalFile(trackId).takeIf { dir == tracksDir }, cardFile(dir, trackId).takeIf { dir != tracksDir })) {
                    if (file != null && file.exists()) removed = file.delete() || removed
                }
            }
            if (removed) updateCacheStats()
        }
    }

    suspend fun clearMusicCache() = withContext(Dispatchers.IO) {
        tracksDir.listFiles()?.forEach { it.delete() }
        cardDir()?.listFiles()?.forEach { it.delete() }
        usbFiles.values.forEach { usb?.delete(it.uri) }
        updateCacheStats()
    }

    private fun removeOtherCopy(trackId: String, keep: File) {
        val other = if (keep.extension == CardStorage.EXTENSION) internalFile(trackId) else cardDir()?.let { cardFile(it, trackId) }
        if (other != null && other.exists()) {
            other.delete()
            File(other.parentFile, "$trackId.quality").takeIf { it.parentFile != keep.parentFile }?.delete()
        }
    }

    /**
     * Moves every downloaded track to [target]: the internal storage (plain), the card or the flash drive
     * (encrypted). One track at a time, each complete in its new place before the old copy goes, so stopping
     * half-way loses nothing. [onProgress] gets (moved, total). Returns false when it could not finish.
     */
    suspend fun moveAll(target: Place, onProgress: (Int, Int) -> Unit): Boolean = withContext(Dispatchers.IO) {
        ensureTracksDir()
        val cardRef = card
        val usbRef = usb
        val key = cardRef?.key()
        if (target != Place.INTERNAL && key == null) return@withContext false
        val cardTracks = cardDir()
        if (target == Place.CARD && cardTracks == null) return@withContext false
        if (target == Place.USB && usbRef?.present != true) return@withContext false
        updateCacheStats()
        val sources = collectMoveSources(target, cardTracks)
        var moved = 0
        onProgress(0, sources.size)
        for ((id, from) in sources) {
            val ok = trackLocks.getOrPut(id) { Mutex() }.withLock {
                moveSingleTrack(id, from, target, key, cardRef, cardTracks, usbRef)
            }
            if (!ok) {
                updateCacheStats()
                return@withContext false
            }
            moved++
            onProgress(moved, sources.size)
            if (moved % 10 == 0) updateCacheStats()
        }
        updateCacheStats()
        true
    }

    private fun collectMoveSources(target: Place, cardTracks: File?): List<Pair<String, Place>> = buildList {
        if (target != Place.INTERNAL) {
            tracksDir.listFiles { f -> f.extension == "mp3" && f.length() > 0 }.orEmpty()
                .forEach { add(it.nameWithoutExtension to Place.INTERNAL) }
        }
        if (target != Place.CARD && cardTracks != null) {
            cardTracks.listFiles { f -> f.extension == CardStorage.EXTENSION && f.length() > 0 }.orEmpty()
                .forEach { add(it.nameWithoutExtension to Place.CARD) }
        }
        if (target != Place.USB && usb?.present == true) {
            usbFiles.keys.forEach { add(it to Place.USB) }
        }
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun moveSingleTrack(
        id: String,
        from: Place,
        target: Place,
        key: ByteArray?,
        cardRef: CardStorage?,
        cardTracks: File?,
        usbRef: UsbStorage?
    ): Boolean {
        val tempDir = if (target == Place.CARD) cardTracks ?: return false else tracksDir
        val temp = File(tempDir, "$id.tmp")
        val usbEntry = if (from == Place.USB) usbFiles[id] else null
        if (from == Place.USB && usbEntry == null) return true
        return try {
            val input = openPlainForMove(id, from, key, cardRef, cardTracks, usbEntry) ?: return false
            if (!writeTempForMove(input, temp, target, key)) return false
            if (!commitMovedFile(id, target, temp, cardTracks, usbRef)) return false
            moveQualitySidecar(id, from, target, cardTracks)
            when (from) {
                Place.INTERNAL -> internalFile(id).delete()
                Place.CARD -> cardTracks?.let { cardFile(it, id).delete() }
                Place.USB -> usbEntry?.let { usbRef?.delete(it.uri) }
            }
            true
        } catch (e: CancellationException) {
            temp.delete()
            throw e
        } catch (e: Exception) {
            Log.w("TrackDownloadManager", "Move of $id failed", e)
            temp.delete()
            false
        }
    }

    private fun writeTempForMove(input: InputStream, temp: File, target: Place, key: ByteArray?): Boolean {
        val encKey = if (target == Place.INTERNAL) null else key ?: return false
        input.use { stream -> copyToTempFile(stream, temp, encKey) }
        return true
    }

    private fun copyToTempFile(stream: InputStream, temp: File, encKey: ByteArray?) {
        FileOutputStream(temp).use { fos ->
            if (encKey == null) {
                stream.copyTo(fos)
            } else {
                CardStorage.encrypting(encKey, fos).use { stream.copyTo(it) }
            }
        }
    }

    private fun openPlainForMove(
        id: String,
        from: Place,
        key: ByteArray?,
        cardRef: CardStorage?,
        cardTracks: File?,
        usbEntry: UsbStorage.Entry?
    ): InputStream? = when (from) {
        Place.INTERNAL -> internalFile(id).takeIf { it.isFile }?.inputStream()
        Place.CARD -> if (key != null && cardTracks != null) CardStorage.decryptingStream(key, cardFile(cardTracks, id)) else null
        Place.USB -> if (key != null && cardRef != null && usbEntry != null) {
            CardStorage.decryptingStream(key, cardRef.openSeekable(usbEntry.uri))
        } else null
    }

    private fun commitMovedFile(
        id: String,
        target: Place,
        temp: File,
        cardTracks: File?,
        usbRef: UsbStorage?
    ): Boolean = when (target) {
        Place.INTERNAL -> {
            replaceAtomically(temp, internalFile(id))
            true
        }
        Place.CARD -> {
            val dir = cardTracks ?: return false
            replaceAtomically(temp, cardFile(dir, id))
            true
        }
        Place.USB -> {
            val written = usbRef?.put(usbName(id)) { out -> temp.inputStream().use { it.copyTo(out) } } == true
            temp.delete()
            written
        }
    }

    private fun moveQualitySidecar(id: String, from: Place, target: Place, cardTracks: File?) {
        val qualityDir = if (target == Place.CARD) cardTracks ?: return else tracksDir
        val oldQualityDir = if (from == Place.CARD) cardTracks ?: return else tracksDir
        if (qualityDir == oldQualityDir) return
        val quality = File(oldQualityDir, "$id.quality")
        if (quality.exists()) quality.copyTo(File(qualityDir, "$id.quality"), overwrite = true).also { quality.delete() }
    }

    private fun replaceAtomically(temp: File, dest: File) {
        val renamed = temp.renameTo(dest) || (dest.delete() && temp.renameTo(dest))
        if (!renamed) {
            temp.copyTo(dest, overwrite = true)
            temp.delete()
        }
    }

    /** The two-place move of before: to the card or back to the internal storage. */
    /**
     * Moves the encrypted copies (and their quality notes) from one drive's folder to another's: the key is the
     * same, so the files go as they are. False when something could not be moved (the drive was taken out).
     */
    suspend fun moveCardFiles(from: File, to: File, onProgress: (Int, Int) -> Unit): Boolean = withContext(Dispatchers.IO) {
        val files = from.listFiles { f -> f.extension == CardStorage.EXTENSION || f.extension == "quality" }.orEmpty()
        var allMoved = true
        onProgress(0, files.size)
        files.forEachIndexed { index, file ->
            val dest = File(to, file.name)
            try {
                file.copyTo(dest, overwrite = true)
                file.delete()
            } catch (e: IOException) {
                Log.w("TrackDownloadManager", "Move of ${file.name} between drives failed", e)
                allMoved = false
            }
            onProgress(index + 1, files.size)
        }
        refresh()
        allMoved
    }

    suspend fun moveAll(toCard: Boolean, onProgress: (Int, Int) -> Unit): Boolean =
        moveAll(if (toCard) Place.CARD else Place.INTERNAL, onProgress)

    private fun copyAndValidate(
        ctx: CoroutineContext,
        input: InputStream,
        out: OutputStream,
        trackId: String,
        expectedLength: Long,
        codecHint: String?
    ): Long {
        val buf = ByteArray(READ_BUFFER_BYTES)
        val headerBuf = ByteArray(16)
        var headerSize = 0
        var bytesCopied = 0L
        while (true) {
            ctx.ensureActive()
            val read = input.read(buf)
            if (read < 0) break
            if (headerSize < headerBuf.size) {
                val take = minOf(read, headerBuf.size - headerSize)
                System.arraycopy(buf, 0, headerBuf, headerSize, take)
                headerSize += take
            }
            out.write(buf, 0, read)
            bytesCopied += read
        }
        val rejectionReason = when {
            expectedLength > 0L && bytesCopied != expectedLength ->
                "Truncated download for $trackId: expected $expectedLength, got $bytesCopied"
            bytesCopied == 0L || AudioHeaderValidator.looksLikeErrorPayload(headerBuf, headerSize) ->
                "Rejected error/empty payload for $trackId ($bytesCopied B)"
            bytesCopied >= AudioHeaderValidator.MIN_REAL_AUDIO_BYTES &&
                !AudioHeaderValidator.isValidAudio(headerBuf, headerSize, codecHint) ->
                "Rejected invalid audio header for $trackId ($codecHint)"
            else -> null
        }
        if (rejectionReason != null) throw IOException(rejectionReason)
        return bytesCopied
    }

    private companion object {
        const val READ_BUFFER_BYTES = 32 * 1024
        const val WRITE_BUFFER_BYTES = 64 * 1024
    }
}

internal fun retryableDownloadStatus(code: Int): Boolean = code == 408 || code == 429 || code in 500..599
