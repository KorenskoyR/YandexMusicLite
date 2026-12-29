package com.korenskoy.yandexmusic.data.player

import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.StreamQuality
import com.korenskoy.yandexmusic.data.reserve.AudioHeaderValidator
import com.korenskoy.yandexmusic.data.reserve.ProtectedCacheWindow
import com.korenskoy.yandexmusic.data.reserve.RoadReserve
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Progressive Read-Through tee DataSource wrapped around [LinkRenewal] + [EncrawDataSourceFactory].
 * Receives already-decrypted plaintext audio bytes (including FLAC from `encraw`), offloads disk writes
 * via a bounded non-blocking [CacheWriteBuffer] so ExoPlayer's read() never stalls on slow flash storage (#10),
 * and atomically commits to [RoadReserve] only after a complete body and a valid audio header.
 */
@UnstableApi
class ReadThroughCacheDataSourceFactory(
    private val upstreamFactory: DataSource.Factory,
    private val reserve: RoadReserve,
    private val downloadManager: TrackDownloadManager,
    private val preloadManager: TrackPreloadManager,
    private val protectedWindow: ProtectedCacheWindow
) : DataSource.Factory {

    private val commitScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, throwable ->
            Log.e("ReadThroughCache", "Uncaught read-through cache error", throwable)
        }
    )

    private class CaptureSession(
        val trackId: String,
        val partFile: File,
        val writer: CacheWriteBuffer,
        val quality: StreamQuality,
        val generation: Long,
        val owner: String?,
        val continuation: CacheContinuation?,
        val ioFailed: AtomicBoolean = AtomicBoolean(false),
        @Volatile var writerJob: Job? = null,
        var responseTail: ResponseTail? = null
    )

    // Distinct token per interruption, even when a single file has multiple retries.
    private class PausedCapture(val capture: CaptureSession)

    override fun createDataSource(): DataSource = TeeDataSource(upstreamFactory.createDataSource())

    private inner class TeeDataSource(
        private val upstream: DataSource
    ) : DataSource {
        @Volatile private var session: CaptureSession? = null
        private var mp3Response: StreamResponseHeaders? = null
        private var catalogueDurationUs: Long? = null
        private val interrupted = AtomicReference<PausedCapture?>()
        private var expiry: Job? = null
        private var tail: ByteArray? = null
        private var tailOffset = 0
        private var tailEnd = 0
        private var expectedLength: Long = C.LENGTH_UNSET.toLong()
        private var bytesWritten: Long = 0L
        private val headerBuf = ByteArray(16)
        private var headerSize = 0
        private var eofReached = false
        private var network: Long? = null
        private var activeNs = 0L
        private var networkBytes = 0L
        private var firstMs: Long? = null
        private var openedNs = 0L
        private var bitrate = 0
        private var trace: TransferProbe? = null

        private fun flushSample() {
            val route = network ?: return
            if (networkBytes < 16 * 1024) return
            preloadManager.delivery.sample(route, networkBytes, activeNs, bitrate, firstMs)
            networkBytes = 0
            activeNs = 0
            firstMs = null
        }

        override fun addTransferListener(transferListener: TransferListener) {
            upstream.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            tail = null
            tailOffset = 0
            tailEnd = 0
            val id = dataSpec.key.orEmpty()
            val measure = dataSpec.uri.scheme in listOf("https", "http") && id.isNotBlank() &&
                !id.startsWith("radio_") && !id.startsWith("local_") &&
                dataSpec.uri.path?.endsWith(".m3u8", ignoreCase = true) != true
            network = if (measure) preloadManager.delivery.route.network else null
            networkBytes = 0
            firstMs = null
            activeNs = 0
            val start = System.nanoTime()
            val generation = reserve.generation
            val owner = reserve.ownerTag()
            trace = TransferProbe.start(id, if (measure) "play" else "local", dataSpec.position, dataSpec.length)
            val resultLength = try {
                upstream.open(dataSpec)
            } catch (e: IOException) {
                trace?.event("open_failed")
                throw e
            }
            openedNs = System.nanoTime() - start
            val quality = if (measure) {
                preloadManager.qualityForResponse(dataSpec.uri.toString(), upstream.uri?.toString(), id)
            } else null
            trace?.opened(resultLength, quality)
            catalogueDurationUs = if (quality?.codec == "mp3" && resultLength == C.LENGTH_UNSET.toLong()) {
                protectedWindow.trackMeta(id)?.durationMs?.takeIf { it in 1..Long.MAX_VALUE / 1000 }?.times(1000)
            } else null
            bitrate = quality?.bitrateKbps ?: 0
            if (!resumeCapture(dataSpec, resultLength, quality)) {
                maybeStartCapture(dataSpec, resultLength, generation, owner, quality)
            }
            mp3Response = if (session != null && quality?.codec == "mp3" && dataSpec.uri.fragment.isNullOrEmpty()) {
                (upstream.responseHeaders as? StreamResponseHeaders)?.takeIf {
                    it.status in listOf(200, 206) && it["Content-Encoding"].orEmpty().all { value ->
                        value.equals("identity", ignoreCase = true)
                    }
                }
            } else null
            return resultLength
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val cached = tail
            if (cached != null && tailOffset < tailEnd) return copyTail(cached, buffer, offset, length)
            val remaining = expectedLength - bytesWritten
            // MP4 extractors may close immediately after the final sample, before trailing boxes.
            // Use one normal upstream read. Never drain a socket on close or issue another request.
            val capturingTail = session != null && remaining > length && remaining <= MAX_TAIL_BYTES
            if (capturingTail && headerSize >= 8 && AudioHeaderValidator.isMp4(headerBuf)) {
                val block = cached ?: ByteArray(remaining.toInt())
                val count = readAndCapture(block, 0, remaining.toInt())
                if (count <= 0) return count
                tail = block
                tailOffset = 0
                tailEnd = count
                return copyTail(block, buffer, offset, length)
            }
            return readAndCapture(buffer, offset, length)
        }

        private fun copyTail(block: ByteArray, buffer: ByteArray, offset: Int, length: Int): Int {
            val count = minOf(length, tailEnd - tailOffset)
            block.copyInto(buffer, offset, tailOffset, tailOffset + count)
            tailOffset += count
            return count
        }

        private fun readAndCapture(buffer: ByteArray, offset: Int, length: Int): Int {
            val start = if (network != null) System.nanoTime() else 0L
            val read = try {
                upstream.read(buffer, offset, length)
            } catch (e: IOException) {
                onInterruptedRead()
                throw e
            }
            if (read == C.RESULT_END_OF_INPUT) {
                if (bytesWritten < expectedLength) onInterruptedRead()
                eofReached = true
                return C.RESULT_END_OF_INPUT
            }
            if (read > 0) trace?.received(read)
            if (read > 0 && network != null) {
                val elapsed = System.nanoTime() - start
                if (openedNs >= 0) {
                    firstMs = (openedNs + elapsed) / 1_000_000L
                    openedNs = -1
                }
                activeNs += elapsed
                networkBytes += read
                if (networkBytes >= 192 * 1024 || activeNs >= 1_500_000_000L) flushSample()
            }
            if (read > 0 && session != null) recordChunk(buffer, offset, read)
            return read
        }

        @Synchronized
        private fun recordChunk(buffer: ByteArray, offset: Int, read: Int) {
            val active = session ?: return
            val nextSize = bytesWritten + read
            val oversized = nextSize > protectedWindow.limitBytes || (expectedLength > 0 && nextSize > expectedLength)
            if (active.generation != reserve.generation || oversized || active.ioFailed.get()) {
                abortCapture()
                return
            }
            if (headerSize < headerBuf.size) {
                val take = minOf(read, headerBuf.size - headerSize)
                System.arraycopy(buffer, offset, headerBuf, headerSize, take)
                headerSize += take
            }
            if (active.writer.offer(buffer, offset, read)) {
                bytesWritten += read
                startMp3Tail(active)
            } else {
                // Storage cannot keep up with playback bitrate: drop cache capture instead of stalling audio
                abortCapture()
            }
        }

        // The MP3 extractor can stop at its declared last sample long before close() or the first seek.
        // One reader keeps the same HTTP response. No link renewal, extra GET or audio-thread disk I/O.
        private fun startMp3Tail(active: CaptureSession) {
            val response = mp3Response ?: return
            if (!canFinish(active)) return
            val remaining = expectedLength - bytesWritten
            if (remaining !in 0L..ResponseTail.MAX_BYTES.toLong()) return
            trace?.event("tail_$remaining")
            mp3Response = null
            if (remaining == 0L) {
                finalizeCapture()
            } else if (bytesWritten >= ResponseTail.MAX_BYTES) {
                active.responseTail = response.startTail?.invoke(remaining.toInt(), commitScope) { bytes ->
                    completeMp3(active, bytes)
                }
            }
        }

        @Synchronized
        private fun completeMp3(active: CaptureSession, bytes: ByteArray) {
            if (session !== active) return
            val missing = expectedLength - bytesWritten
            if (missing !in 0L..bytes.size.toLong() || active.owner != reserve.ownerTag()) {
                abortCapture()
                return
            }
            // Some of these bytes may already have reached the extractor through recordChunk.
            if (missing != 0L) recordChunk(bytes, bytes.size - missing.toInt(), missing.toInt())
            finalizeCapture()
        }

        override fun getUri(): Uri? = upstream.uri

        override fun getResponseHeaders(): Map<String, List<String>> {
            val headers = upstream.responseHeaders
            val duration = catalogueDurationUs ?: return headers
            if (headers !is StreamResponseHeaders) return headers
            return StreamResponseHeaders(headers.status, headers, headers.startTail, duration)
        }

        override fun close() {
            trace?.event("close")
            val detached = retainEligibleTail()
            try {
                upstream.close()
            } catch (e: IOException) {
                abortCapture()
                takeInterrupted()?.let(::discard)
                throw e
            } finally {
                flushSample()
                network = null
                tail = null
                finalizeCapture(detached)
            }
        }

        @Synchronized
        private fun retainEligibleTail(): ResponseTail? {
            val active = session ?: return null
            val pending = active.responseTail ?: return null
            if (Thread.currentThread().isInterrupted || expectedLength > protectedWindow.limitBytes) return null
            if (!canFinish(active)) return null
            pending.retain()
            return pending
        }

        // Only this Media3 source can claim its own interrupted write. Never wait for a socket
        // or a disk flush on the loader thread. The original ordered writer spans both responses.
        @Synchronized
        private fun onInterruptedRead() {
            val active = session ?: return
            active.responseTail = null
            if (active.continuation == null || bytesWritten !in 1 until expectedLength || active.ioFailed.get()) {
                abortCapture()
                return
            }
            session = null
            val pending = PausedCapture(active)
            interrupted.set(pending)
            expiry = commitScope.launch {
                delay(RETRY_WINDOW_MS)
                if (interrupted.compareAndSet(pending, null)) discard(active)
            }
        }

        private fun takeInterrupted(): CaptureSession? {
            val pending = interrupted.getAndSet(null)
            expiry?.cancel()
            expiry = null
            return pending?.capture
        }

        private fun resumeCapture(spec: DataSpec, remaining: Long, quality: StreamQuality?): Boolean {
            val pending = takeInterrupted() ?: return false
            val sameTrack = spec.key == pending.trackId && pending.quality == quality &&
                pending.generation == reserve.generation && pending.owner == reserve.ownerTag()
            val contiguous = spec.length == C.LENGTH_UNSET.toLong() && spec.position == bytesWritten &&
                pending.continuation?.matches(
                    spec.uri.toString(), upstream.uri?.toString(), upstream.responseHeaders, spec.position, remaining
                ) == true
            val writable = !pending.ioFailed.get() && expectedLength <= protectedWindow.limitBytes
            val eligible = sameTrack && contiguous && writable
            if (!eligible || downloadManager.isKnownDownloaded(pending.trackId) || downloadManager.isDownloading(pending.trackId)) {
                discard(pending)
                return false
            }
            eofReached = false
            session = pending
            return true
        }

        private fun skip(reason: String) {
            trace?.event(reason)
        }

        private fun maybeStartCapture(
            dataSpec: DataSpec, openLength: Long, generation: Long, owner: String?, quality: StreamQuality?
        ) {
            eofReached = false
            bytesWritten = 0L
            headerSize = 0
            expectedLength = C.LENGTH_UNSET.toLong()

            val scheme = dataSpec.uri.scheme?.lowercase().orEmpty()
            if (scheme != "http" && scheme != "https") return
            if (dataSpec.position != 0L || dataSpec.length != C.LENGTH_UNSET.toLong()) return skip("range")
            val trackId = dataSpec.key?.takeIf { it.isNotBlank() } ?: return
            if (trackId.startsWith("radio_") || trackId.startsWith("local_")) return
            val path = dataSpec.uri.path?.lowercase().orEmpty()
            if (path.endsWith(".m3u8")) return
            val limitBytes = protectedWindow.limitBytes
            if (limitBytes <= 0L) return skip("disabled")
            if (downloadManager.isKnownDownloaded(trackId) || downloadManager.isDownloading(trackId)) return skip("download")

            val currentQ = quality ?: return skip("unknown_format")
            if (!preloadManager.allowsDownloadNow(currentQ)) return skip("excluded_format")
            val existingQ = reserve.qualityOf(trackId)
            val compatibleMatches = existingQ != null && preloadManager.allowsDownloadNow(existingQ) &&
                existingQ.original == currentQ.original &&
                RoadPlan.copyIsEnough(currentQ, existingQ) &&
                !(existingQ.isLossless && !currentQ.isLossless)
            if (compatibleMatches) return skip("existing")

            val headerLen = upstream.responseHeaders.entries
                .firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }
                ?.value?.firstOrNull()?.toLongOrNull() ?: C.LENGTH_UNSET.toLong()
            expectedLength = when {
                openLength > 0L -> openLength
                headerLen > 0L -> headerLen
                else -> C.LENGTH_UNSET.toLong()
            }
            if (expectedLength > limitBytes) return skip("oversize")
            // A server can return a partial response even for an unbounded request.
            val range = upstream.responseHeaders.entries.firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
            if (range != null) {
                val full = "bytes 0-${expectedLength - 1}/$expectedLength"
                if (expectedLength <= 0L || !range.value.singleOrNull()?.trim().equals(full, ignoreCase = true)) return
            }

            if (generation != reserve.generation || owner != reserve.ownerTag() || !reserve.tryAcquireWrite(trackId)) return skip("busy_or_stale")

            val safeQuality = currentQ.codec.replace(Regex("[^a-zA-Z0-9_-]"), "") + "_" + currentQ.bitrateKbps
            val part = File(reserve.tempDirPath(), "${trackId}_${safeQuality}.${System.nanoTime()}.part")
            val continuation = CacheContinuation.start(
                dataSpec.uri.toString(), upstream.uri?.toString(), upstream.responseHeaders, expectedLength
            )
            val log = trace
            log?.event("capture")
            val newSession = CaptureSession(trackId, part, CacheWriteBuffer(), currentQ, generation, owner, continuation)
            val length = expectedLength
            session = newSession
            newSession.writerJob = commitScope.launch {
                try {
                    var written = 0L
                    fun reserveSpace() {
                        val remaining = if (length > 0) (length - written).coerceAtLeast(0) else SPACE_CHECK_BYTES
                        if (!reserve.reserveTemporarySpace(trackId, remaining)) throw IOException("Low free space")
                    }
                    reserveSpace()
                    part.parentFile?.mkdirs()
                    BufferedOutputStream(FileOutputStream(part), WRITE_BUFFER_BYTES).use { out ->
                        for (chunk in newSession.writer.chunks) {
                            out.write(chunk)
                            log?.wrote(chunk.size)
                            val before = written
                            written += chunk.size
                            if (written / SPACE_CHECK_BYTES != before / SPACE_CHECK_BYTES) reserveSpace()
                        }
                        out.flush()
                    }
                } catch (e: CancellationException) {
                    newSession.ioFailed.set(true)
                    throw e
                } catch (e: IOException) {
                    newSession.ioFailed.set(true)
                    log?.event("storage_failed")
                    Log.w("ReadThroughCache", "Async cache write failed for $trackId", e)
                } catch (e: SecurityException) {
                    newSession.ioFailed.set(true)
                    Log.w("ReadThroughCache", "Async cache write denied for $trackId", e)
                }
            }
        }

        @Synchronized
        private fun abortCapture() {
            val active = session ?: return
            session = null
            trace?.event("aborted")
            discard(active)
        }

        private fun discard(active: CaptureSession) {
            active.ioFailed.set(true)
            active.writer.abort()
            commitScope.launch {
                active.writerJob?.cancel()
                active.writerJob?.join()
                active.partFile.delete()
                reserve.releaseWrite(active.trackId)
            }
        }

        @Synchronized
        private fun finalizeCapture(detached: ResponseTail? = null) {
            val active = session ?: return
            session = null

            val log = trace
            val trackId = active.trackId
            val part = active.partFile
            val job = active.writerJob
            val quality = active.quality
            val eof = eofReached
            val captured = bytesWritten
            val expected = expectedLength
            val headerBytes = headerBuf.copyOf()
            val headerLen = headerSize
            val track = protectedWindow.trackMeta(trackId) ?: TrackDetailsDto(id = JsonPrimitive(trackId))
            val limitBytes = protectedWindow.limitBytes
            val hard = protectedWindow.hardKeepIds + trackId
            val soft = protectedWindow.softKeepIds

            commitScope.launch {
                try {
                    val totalWritten = captured + appendRemainder(active, detached, expected - captured)
                    if (!active.writer.finish()) active.ioFailed.set(true)
                    job?.join()
                    // MP4 can finish on the last sample without a subsequent read returning EOF.
                    val wholeBody = if (expected > 0L) totalWritten == expected else eof
                    val complete = wholeBody &&
                        !active.ioFailed.get() &&
                        totalWritten >= AudioHeaderValidator.MIN_REAL_AUDIO_BYTES &&
                        part.length() == totalWritten &&
                        AudioHeaderValidator.isValidAudio(headerBytes, headerLen, quality.codec)

                    log?.event(when {
                        active.ioFailed.get() -> "write_failed"
                        !wholeBody -> "incomplete_$totalWritten"
                        !complete -> "invalid"
                        limitBytes < totalWritten -> "limit"
                        else -> "whole"
                    })
                    if (!complete || limitBytes <= 0L || totalWritten > limitBytes) {
                        part.delete()
                        return@launch
                    }
                    if (!canFinish(active) || downloadManager.isKnownDownloaded(trackId)) {
                        part.delete()
                        return@launch
                    }
                    val saved = reserve.adopt(
                        track, part, quality, generation = active.generation, owner = active.owner, limitBytes = limitBytes,
                        hard = hard, soft = soft,
                        putLimits = {
                            Triple(protectedWindow.limitBytes, protectedWindow.hardKeepIds + trackId, protectedWindow.softKeepIds)
                        }
                    )
                    log?.event(if (saved) "saved" else "rejected")
                } catch (e: CancellationException) {
                    part.delete()
                    throw e
                } catch (e: IOException) {
                    Log.w("ReadThroughCache", "Failed committing read-through track $trackId", e)
                    part.delete()
                } catch (e: SecurityException) {
                    Log.w("ReadThroughCache", "Failed committing read-through track $trackId", e)
                    part.delete()
                } catch (e: IllegalStateException) {
                    Log.w("ReadThroughCache", "Failed committing read-through track $trackId", e)
                    part.delete()
                } finally {
                    reserve.releaseWrite(trackId)
                }
            }
        }
    }

    private fun canFinish(active: CaptureSession): Boolean =
        !active.ioFailed.get() && active.generation == reserve.generation && active.owner == reserve.ownerTag() &&
            preloadManager.allowsDownloadNow(active.quality)

    private suspend fun appendRemainder(active: CaptureSession, pending: ResponseTail?, missing: Long): Long {
        val bytes = pending?.remainder() ?: return 0L
        if (missing !in 1L..bytes.size.toLong() || !canFinish(active)) return 0L
        return if (active.writer.offer(bytes, bytes.size - missing.toInt(), missing.toInt())) missing else 0L
    }

    private companion object {
        const val RETRY_WINDOW_MS = 20_000L
        const val SPACE_CHECK_BYTES = 1024L * 1024L
        const val MAX_TAIL_BYTES = 32 * 1024L
        const val WRITE_BUFFER_BYTES = 64 * 1024
    }
}
