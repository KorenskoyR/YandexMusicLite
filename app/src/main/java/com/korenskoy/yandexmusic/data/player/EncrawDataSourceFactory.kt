package com.korenskoy.yandexmusic.data.player

import android.content.Context
import android.net.Uri
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.AesCipherDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import com.korenskoy.yandexmusic.data.network.EncrawDecryptor
import okhttp3.Call

/**
 * A Media3 DataSource.Factory that intercepts streams with `#encraw_key=<hexKey>` in their URI
 * and transparently decrypts the AES-CTR encrypted stream (used by Yandex Music FLAC encraw).
 * Clears `dataSpec.key` before delegating to [AesCipherDataSource] so Media3 uses Yandex's zero nonce IV
 * instead of deriving a non-zero FNV nonce from `customCacheKey`.
 */
@UnstableApi
class EncrawDataSourceFactory(
    private val upstreamFactory: DataSource.Factory
) : DataSource.Factory {

    constructor(context: Context) : this(
        DefaultDataSource.Factory(
            context,
            DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15_000)
                .setReadTimeoutMs(15_000)
        )
    )

    constructor(context: Context, streamCallFactory: Call.Factory) : this(
        DefaultDataSource.Factory(context, OkHttpStreamDataSource.Factory(streamCallFactory))
    )

    override fun createDataSource(): DataSource {
        return EncrawDataSource(upstreamFactory.createDataSource())
    }

    internal class EncrawDataSource(
        private val upstream: DataSource
    ) : DataSource {

        private var activeDataSource: DataSource = upstream

        override fun addTransferListener(transferListener: TransferListener) {
            upstream.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val uri = dataSpec.uri
            val fragment = uri.fragment
            if (fragment != null && fragment.startsWith("encraw_key=")) {
                val hexKey = fragment.substringAfter("encraw_key=")
                val keyBytes = try {
                    EncrawDecryptor.hexToBytes(hexKey)
                } catch (e: IllegalArgumentException) {
                    throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE)
                }
                val cleanUri = uri.buildUpon().fragment(null).build()
                // Clear dataSpec.key so AesFlushingCipher derives zero nonce (0L) matching Yandex AES-CTR zero IV.
                val cleanDataSpec = dataSpec.buildUpon().setUri(cleanUri).setKey(null).build()
                val cipherSource = AesCipherDataSource(keyBytes, upstream)
                activeDataSource = cipherSource
                return cipherSource.open(cleanDataSpec)
            }
            activeDataSource = upstream
            return upstream.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            return activeDataSource.read(buffer, offset, length)
        }

        override fun getUri(): Uri? = activeDataSource.uri

        override fun getResponseHeaders(): Map<String, List<String>> = activeDataSource.responseHeaders

        override fun close() {
            try {
                activeDataSource.close()
            } finally {
                activeDataSource = upstream
            }
        }
    }
}
