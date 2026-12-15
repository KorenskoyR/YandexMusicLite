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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Progressive Read-Through tee DataSource wrapped around [LinkRenewal] + [EncrawDataSourceFactory].
 * Receives already-decrypted plaintext audio bytes (including FLAC from `encraw`), offloads disk writes
 * via a bounded non-blocking [Channel] so ExoPlayer's read() never stalls on slow flash storage (#10),
 * and atomically commits to [RoadReserve] ONLY after EOF + `Content-Length` match + audio container header validation.
 */
@UnstableApi
class ReadThroughCacheDataSourceFactory(
    private val upstreamFactory: DataSource.Factory,
    private val reserve: RoadReserve,
    private val downloadManager: TrackDownloadManager,
    private val preloadManager: TrackPreloadManager,
    private val protectedWindow: ProtectedCacheWindow
) : DataSource.Factory {

    private val commitScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun createDataSource(): DataSource = TeeDataSource(upstreamFactory.createDataSource())

    private inner class TeeDataSource(
        private val upstream: DataSource
    ) : DataSource {
        private var capturingTrackId: String? = null
        private var partFile: File? = null
        private var writeChannel: Channel<ByteArray>? = null
        private var writerJob: Job? = null
        private var expectedLength: Long = C.LENGTH_UNSET.toLong()
        private var bytesWritten: Long = 0L
        private val headerBuf = ByteArray(16)
        private var headerSize = 0
        private var streamQuality: StreamQuality? = null
        private var eofReached = false
        @Volatile
        private var ioFailed = false

        override fun addTransferListener(transferListener: TransferListener) {
            upstream.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val resultLength = upstream.open(dataSpec)
            maybeStartCapture(dataSpec, resultLength)
            return resultLength
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val read = try {
                upstream.read(buffer, offset, length)
            } catch (e: IOException) {
                ioFailed = true
                abortCapture()
                throw e
            }
            if (read == C.RESULT_END_OF_INPUT) {
                eofReached = true
                return C.RESULT_END_OF_INPUT
            }
            val channel = writeChannel
            if (read > 0 && channel != null) {
                if (headerSize < headerBuf.size) {
                    val take = minOf(read, headerBuf.size - headerSize)
                    System.arraycopy(buffer, offset, headerBuf, headerSize, take)
                    headerSize += take
                }
                val chunk = buffer.copyOfRange(offset, offset + read)
                if (channel.trySend(chunk).isSuccess) {
                    bytesWritten += read
                } else {
                    // Storage cannot keep up with playback bitrate: drop cache capture instead of stalling audio
                    abortCapture()
                }
            }
            return read
        }

        override fun getUri(): Uri? = upstream.uri

        override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

        override fun close() {
            try {
                upstream.close()
            } finally {
                finalizeCapture()
            }
        }

        private fun maybeStartCapture(dataSpec: DataSpec, openLength: Long) {
            eofReached = false
            ioFailed = false
            bytesWritten = 0L
            headerSize = 0
            expectedLength = C.LENGTH_UNSET.toLong()

            val scheme = dataSpec.uri.scheme?.lowercase().orEmpty()
            if (scheme != "http" && scheme != "https") return
            if (dataSpec.position != 0L || dataSpec.length != C.LENGTH_UNSET.toLong()) return
            val trackId = dataSpec.key?.takeIf { it.isNotBlank() } ?: return
            if (trackId.startsWith("radio_") || trackId.startsWith("local_")) return
            val path = dataSpec.uri.path?.lowercase().orEmpty()
            if (path.endsWith(".m3u8")) return
            val limitBytes = protectedWindow.limitBytes
            if (limitBytes <= 0L) return
            if (downloadManager.isKnownDownloaded(trackId)) return

            val currentQ = preloadManager.qualityOf(trackId) ?: return
            val existingQ = reserve.qualityOf(trackId)
            val compatibleMatches = existingQ != null &&
                RoadPlan.copyIsEnough(currentQ, existingQ) &&
                !(existingQ.isLossless && !currentQ.isLossless)
            if (compatibleMatches) return

            val headerLen = upstream.responseHeaders.entries
                .firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }
                ?.value?.firstOrNull()?.toLongOrNull() ?: C.LENGTH_UNSET.toLong()
            expectedLength = when {
                openLength > 0L -> openLength
                headerLen > 0L -> headerLen
                else -> C.LENGTH_UNSET.toLong()
            }
            if (expectedLength > limitBytes) return

            if (!reserve.tryAcquireWrite(trackId)) return

            val dir = runCatching { reserve.tempDirFor() }.getOrNull()
            if (dir == null) {
                reserve.releaseWrite(trackId)
                return
            }
            val safeQuality = currentQ.codec.replace(Regex("[^a-zA-Z0-9_-]"), "") + "_" + currentQ.bitrateKbps
            val part = File(dir, "${trackId}_${safeQuality}.part")
            val fos = runCatching { BufferedOutputStream(FileOutputStream(part), 32 * 1024) }.getOrNull()
            if (fos == null) {
                part.delete()
                reserve.releaseWrite(trackId)
                return
            }

            val channel = Channel<ByteArray>(capacity = WRITE_QUEUE_CAPACITY)
            capturingTrackId = trackId
            partFile = part
            writeChannel = channel
            streamQuality = currentQ
            writerJob = commitScope.launch {
                try {
                    fos.use { out ->
                        for (chunk in channel) {
                            out.write(chunk)
                        }
                        out.flush()
                    }
                } catch (e: IOException) {
                    ioFailed = true
                    Log.w("ReadThroughCache", "Async cache write failed for $trackId", e)
                }
            }
        }

        private fun abortCapture() {
            val channel = writeChannel
            writeChannel = null
            channel?.close()
            val job = writerJob
            writerJob = null
            val part = partFile
            partFile = null
            val trackId = capturingTrackId
            capturingTrackId = null
            streamQuality = null
            commitScope.launch {
                job?.cancel()
                job?.join()
                part?.delete()
                if (trackId != null) reserve.releaseWrite(trackId)
            }
        }

        private fun finalizeCapture() {
            val trackId = capturingTrackId ?: return
            val part = partFile
            val channel = writeChannel
            val job = writerJob
            val quality = streamQuality
            capturingTrackId = null
            partFile = null
            writeChannel = null
            writerJob = null
            streamQuality = null

            channel?.close()

            val eof = eofReached
            val totalWritten = bytesWritten
            val expected = expectedLength
            val headerBytes = headerBuf.copyOf()
            val headerLen = headerSize
            val track = protectedWindow.trackMeta(trackId) ?: TrackDetailsDto(id = JsonPrimitive(trackId))
            val limitBytes = protectedWindow.limitBytes
            val hard = protectedWindow.hardKeepIds + trackId
            val soft = protectedWindow.softKeepIds

            commitScope.launch {
                try {
                    job?.join()
                    val complete = eof &&
                        !ioFailed &&
                        part != null &&
                        quality != null &&
                        totalWritten >= AudioHeaderValidator.MIN_REAL_AUDIO_BYTES &&
                        (expected <= 0L || totalWritten == expected) &&
                        AudioHeaderValidator.isValidAudio(headerBytes, headerLen, quality.codec)

                    if (!complete || limitBytes <= 0L || totalWritten > limitBytes) {
                        part?.delete()
                        return@launch
                    }
                    val fits = reserve.makeRoomWithWindow(
                        limitBytes = limitBytes,
                        incomingBytes = totalWritten,
                        hardKeep = hard,
                        softKeep = soft,
                        allowEvictSoft = true
                    )
                    if (!fits) {
                        part.delete()
                        return@launch
                    }
                    reserve.adopt(track, part, quality, encrypted = false)
                } catch (e: IOException) {
                    Log.w("ReadThroughCache", "Failed committing read-through track $trackId", e)
                    part?.delete()
                } catch (e: SecurityException) {
                    Log.w("ReadThroughCache", "Failed committing read-through track $trackId", e)
                    part?.delete()
                } finally {
                    reserve.releaseWrite(trackId)
                }
            }
        }
    }

    private companion object {
        const val WRITE_QUEUE_CAPACITY = 64
    }
}
