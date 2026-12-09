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
    private var call: Call? = null
    private var opened = false
    private var bytesToRead = 0L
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

    override fun getResponseHeaders(): Map<String, List<String>> = response?.headers?.toMultimap().orEmpty()

    override fun getUri(): Uri? = response?.request?.url?.toString()?.let(Uri::parse) ?: dataSpec?.uri

    override fun open(dataSpec: DataSpec): Long {
        this.dataSpec = dataSpec
        bytesRead = 0L
        bytesToRead = 0L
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
            val errorBody = runCatching { body.bytes() }.getOrElse { ByteArray(0) }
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
            if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else len
        }
        bytesToRead = contentLength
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
            responseStream?.read(buffer, offset, toRead) ?: C.RESULT_END_OF_INPUT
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
        if (read == -1) return C.RESULT_END_OF_INPUT
        bytesRead += read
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
        runCatching { call?.cancel() }
        call = null
        runCatching { responseStream?.close() }
        responseStream = null
        runCatching { response?.close() }
        response = null
    }
}
