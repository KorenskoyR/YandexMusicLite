package com.korenskoy.yandexmusic.data.podcast

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import java.io.EOFException
import java.io.IOException
import kotlin.math.min

/** Only this foreground RSS dialog uses this transport. It never uses the account's media session. */
@OptIn(UnstableApi::class)
internal fun publicPodcastSource(audioUrl: String): MediaSource =
    ProgressiveMediaSource.Factory { PublicPodcastSource(PublicPodcastNetwork.client) }
        .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(1))
        .createMediaSource(MediaItem.fromUri(audioUrl))

@OptIn(UnstableApi::class)
internal class PublicPodcastSource(private val calls: Call.Factory) : BaseDataSource(true) {
    private var response: Response? = null
    private var bytesLeft: Long = C.LENGTH_UNSET.toLong()
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val position = dataSpec.position
        val requested = dataSpec.length
        val builder = Request.Builder().url(PublicPodcastUrls.checked(dataSpec.uri.toString()))
            .header("Accept-Encoding", "identity")
        val end = if (requested > 0L && position <= Long.MAX_VALUE - requested) (position + requested - 1).toString() else ""
        if (position != 0L || requested > 0L) builder.header("Range", "bytes=$position-$end")
        val incoming = calls.newCall(builder.build()).execute()
        try {
            val mime = incoming.header("Content-Type").orEmpty()
            if (mime.startsWith("text/", true) || mime.startsWith("image/", true)) throw IOException("Expected podcast audio")
            bytesLeft = when {
                incoming.code == 206 -> {
                    val range = CONTENT_RANGE.matchEntire(incoming.header("Content-Range").orEmpty())
                        ?: throw IOException("Invalid podcast byte range")
                    val first = range.groupValues[1].toLongOrNull()
                    val last = range.groupValues[2].toLongOrNull()
                    val total = range.groupValues[3].toLongOrNull()
                    if (first != position || last == null || last < position || last == Long.MAX_VALUE ||
                        total != null && last >= total || end.isNotEmpty() && last > end.toLong()) throw IOException("Invalid podcast byte range")
                    last - position + 1
                }
                incoming.code == 200 && position == 0L -> incoming.body.contentLength()
                else -> throw IOException("Unable to open podcast stream: HTTP " + incoming.code)
            }
            if (requested > 0L) bytesLeft = if (bytesLeft < 0L) requested else min(bytesLeft, requested)
            response = incoming
            opened = true
            transferStarted(dataSpec)
            return bytesLeft
        } catch (e: IOException) {
            incoming.close()
            throw e
        }
    }

    override fun getUri(): Uri? = response?.request?.url?.toString()?.let(Uri::parse)

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesLeft == 0L) return C.RESULT_END_OF_INPUT
        val allowed = if (bytesLeft < 0L) length else min(length.toLong(), bytesLeft).toInt()
        val n = checkNotNull(response).body.source().read(buffer, offset, allowed)
        if (n < 0 && bytesLeft > 0L) throw EOFException("Incomplete podcast stream")
        if (n > 0) {
            if (bytesLeft > 0L) bytesLeft -= n
            bytesTransferred(n)
        }
        return n
    }

    override fun close() {
        try {
            response?.close()
        } finally {
            response = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }

    private companion object { val CONTENT_RANGE = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE) }
}
