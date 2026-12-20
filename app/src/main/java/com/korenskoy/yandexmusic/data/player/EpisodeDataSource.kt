package com.korenskoy.yandexmusic.data.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import com.korenskoy.yandexmusic.data.podcast.EpisodeStream
import com.korenskoy.yandexmusic.data.podcast.PodcastNetwork

@OptIn(UnstableApi::class)
internal class EpisodeDataSource(
    calls: okhttp3.Call.Factory = PodcastNetwork.audioClient,
    recovery: okhttp3.Call.Factory = PodcastNetwork.audioRecovery,
    radioVpn: (() -> okhttp3.Call.Factory?)? = null,
    private val onLength: (Long) -> Unit = {}
) : BaseDataSource(true) {
    private val stream = EpisodeStream(calls, recovery, radioVpn = radioVpn)
    private var opened = false
    fun cancelTransfer() = stream.cancelPending()
    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val len = stream.open(dataSpec.uri.toString(), dataSpec.position, dataSpec.length)
        stream.totalLength?.takeIf { it > 0L }?.let(onLength)
        opened = true
        transferStarted(dataSpec)
        return len
    }
    override fun getUri(): Uri? = stream.effectiveUrl?.let(Uri::parse)
    override fun read(buffer: ByteArray, offset: Int, length: Int) =
        stream.read(buffer, offset, length).also { if (it > 0) bytesTransferred(it) }
    override fun close() {
        stream.close()
        if (opened) { opened = false; transferEnded() }
    }
}
