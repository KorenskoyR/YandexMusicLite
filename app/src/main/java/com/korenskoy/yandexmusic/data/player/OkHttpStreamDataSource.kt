package com.korenskoy.yandexmusic.data.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.HttpUtil
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException

/**
 * Lightweight Media3 [HttpDataSource] backed by OkHttp [Call.Factory] (`@StreamClient`) without requiring an
 * external `media3-datasource-okhttp` artifact. Preserves [HttpDataSource.InvalidResponseCodeException] and
 * [HttpDataSource.HttpDataSourceException] contracts for [LinkRenewal] and [PlaybackQueue].
 */
@UnstableApi
class OkHttpStreamDataSource(
    private val callFactory: Call.Factory,
    private val userAgent: String? = null
) : BaseDataSource(/* isNetwork = */ true), HttpDataSource {

    class Factory(
        private val callFactory: Call.Factory,
        private val userAgent: String? = null
    ) : HttpDataSource.Factory {
        private val defaultRequestProperties = HttpDataSource.RequestProperties()

        override fun createDataSource(): HttpDataSource =
            OkHttpStreamDataSource(callFactory, userAgent).also { ds ->
                defaultRequestProperties.snapshot.forEach { (k, v) -> ds.setRequestProperty(k, v) }
            }

        override fun setDefaultRequestProperties(defaultRequestProperties: MutableMap<String, String>): HttpDataSource.Factory {
            this.defaultRequestProperties.clearAndSet(defaultRequestProperties)
            return this
        }
    }

    private val requestProperties = HttpDataSource.RequestProperties()
    private var dataSpec: DataSpec? = null
    private var response: Response? = null
    private var responseStream: InputStream? = null
    private var tail: ResponseTail? = null
    private var call: Call? = null
    private var opened = false
    private var fullyRead = false
    private var bytesToRead = 0L
    private var responseContentLength = -1L
    private var bytesRead = 0L

    override fun setRequestProperty(name: String, value: String) {
        requestProperties.set(name, value)
    }

    override fun clearRequestProperty(name: String) {
        requestProperties.remove(name)
    }

    override fun clearAllRequestProperties() {
        requestProperties.clear()
    }

    override fun getResponseCode(): Int = response?.code ?: -1

    override fun getResponseHeaders(): Map<String, List<String>> =
        response?.let { StreamResponseHeaders(it.code, it.headers.toMultimap(), ::startTail) }.orEmpty()

    private var tailScope: kotlinx.coroutines.CoroutineScope? = null

    private fun startTail(size: Int, scope: kotlinx.coroutines.CoroutineScope, complete: (ByteArray) -> Unit): ResponseTail? {
        val body = responseStream ?: return null
        if (tail != null || !opened || size !in 1..ResponseTail.MAX_BYTES) return null
        if (responseContentLength != bytesToRead || bytesToRead - bytesRead != size.toLong()) return null
        tailScope = scope
        return ResponseTail(body, size).also { tail = it; it.start(scope, complete) }
    }

    override fun getUri(): Uri? = response?.request?.url?.toString()?.let(Uri::parse) ?: dataSpec?.uri

    override fun open(dataSpec: DataSpec): Long {
        this.dataSpec = dataSpec
        bytesRead = 0L
        bytesToRead = 0L
        fullyRead = false
        transferInitializing(dataSpec)

        val request = buildRequest(dataSpec)
        val newCall = callFactory.newCall(request)
        call = newCall

        val resp = try {
            newCall.execute()
        } catch (e: IOException) {
            throw HttpDataSource.HttpDataSourceException.createForIOException(
                e,
                dataSpec,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN
            )
        }
        response = resp
        val body = resp.body
        val code = resp.code

        if (!resp.isSuccessful) {
            val errorBody = runCatching {
                val src = body.source()
                src.request(MAX_ERROR_BODY_BYTES)
                val avail = minOf(src.buffer.size, MAX_ERROR_BODY_BYTES)
                src.buffer.clone().readByteArray(avail)
            }.getOrElse { ByteArray(0) }
            val headers = resp.headers.toMultimap()
            closeQuietly()
            val cause = if (code == 416) {
                androidx.media3.datasource.DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            } else null
            throw HttpDataSource.InvalidResponseCodeException(
                code,
                resp.message,
                cause,
                headers,
                dataSpec,
                errorBody
            )
        }

        val contentLength = if (dataSpec.position > 0L && code == 200) {
            closeQuietly()
            throw HttpDataSource.HttpDataSourceException(
                "Server ignored Range request",
                dataSpec,
                PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN
            )
        } else {
            val len = body.contentLength()
            when {
                dataSpec.length != C.LENGTH_UNSET.toLong() && len >= 0L -> minOf(dataSpec.length, len)
                dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
                else -> len
            }
        }
        responseContentLength = body.contentLength()
        bytesToRead = contentLength
        if (bytesToRead == 0L && responseContentLength == 0L) fullyRead = true
        responseStream = body.byteStream()
        opened = true
        transferStarted(dataSpec)
        return bytesToRead
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val toRead = if (bytesToRead != C.LENGTH_UNSET.toLong()) {
            val remaining = bytesToRead - bytesRead
            if (remaining <= 0L) return C.RESULT_END_OF_INPUT
            minOf(length.toLong(), remaining).toInt()
        } else {
            length
        }
        val read = try {
            tail?.read(buffer, offset, toRead) ?: responseStream?.read(buffer, offset, toRead) ?: C.RESULT_END_OF_INPUT
        } catch (e: InterruptedIOException) {
            throw HttpDataSource.HttpDataSourceException.createForIOException(
                e,
                requireNotNull(dataSpec),
                HttpDataSource.HttpDataSourceException.TYPE_READ
            )
        } catch (e: IOException) {
            throw HttpDataSource.HttpDataSourceException.createForIOException(
                e,
                requireNotNull(dataSpec),
                HttpDataSource.HttpDataSourceException.TYPE_READ
            )
        }
        if (read == -1) {
            if (bytesToRead != C.LENGTH_UNSET.toLong() && bytesRead < bytesToRead) {
                throw HttpDataSource.HttpDataSourceException.createForIOException(
                    EOFException("Unexpected EOF after $bytesRead of $bytesToRead bytes"),
                    requireNotNull(dataSpec),
                    HttpDataSource.HttpDataSourceException.TYPE_READ
                )
            }
            fullyRead = true
            return C.RESULT_END_OF_INPUT
        }
        bytesRead += read
        val reachedExpected = bytesToRead != C.LENGTH_UNSET.toLong() && bytesRead >= bytesToRead
        val reachedBody = responseContentLength >= 0L && bytesRead >= responseContentLength
        if (reachedExpected && reachedBody) {
            fullyRead = true
        }
        bytesTransferred(read)
        return read
    }

    override fun close() {
        dataSpec = null
        closeQuietly()
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    private fun buildRequest(dataSpec: DataSpec): Request {
        val builder = Request.Builder().url(dataSpec.uri.toString())
        val headers = HashMap<String, String>()
        headers.putAll(requestProperties.snapshot)
        headers.putAll(dataSpec.httpRequestHeaders)
        for ((k, v) in headers) {
            builder.header(k, v)
        }
        if (userAgent != null && !headers.keys.any { it.equals("User-Agent", ignoreCase = true) }) {
            builder.header("User-Agent", userAgent)
        }
        HttpUtil.buildRangeRequestHeader(dataSpec.position, dataSpec.length)?.let { rangeHeader ->
            builder.header("Range", rangeHeader)
        }
        if (!dataSpec.isFlagSet(DataSpec.FLAG_ALLOW_GZIP)) {
            builder.header("Accept-Encoding", "identity")
        }
        val method = dataSpec.httpMethodString
        val httpBody = dataSpec.httpBody
        val requestBody = when {
            httpBody != null -> httpBody.toRequestBody(headers["Content-Type"]?.toMediaTypeOrNull())
            dataSpec.httpMethod == DataSpec.HTTP_METHOD_POST -> ByteArray(0).toRequestBody(null)
            else -> null
        }
        builder.method(method, requestBody)
        return builder.build()
    }

    private fun closeQuietly() {
        val activeCall = call
        call = null
        val retained = tailScope?.let { tail?.retainUntilDeadline(it) { activeCall?.cancel() } } == true
        tailScope = null
        if (!fullyRead && !retained) {
            runCatching { activeCall?.cancel() }
        }
        val body = responseStream
        val reply = response
        val cleanup = {
            runCatching { body?.close() }
            runCatching { reply?.close() }
            Unit
        }
        if (tail?.deferClose(cleanup) != true) cleanup()
        tail = null
        responseStream = null
        response = null
        fullyRead = false
    }

    private companion object {
        const val MAX_ERROR_BODY_BYTES = 16L * 1024L
    }
}
