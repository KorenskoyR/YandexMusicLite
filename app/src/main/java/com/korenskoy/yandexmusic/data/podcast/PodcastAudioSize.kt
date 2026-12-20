package com.korenskoy.yandexmusic.data.podcast

import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

internal fun podcastLength(bytes: Long?): Long? = bytes?.takeIf { it in 1..1_099_511_627_776L }

/** Invoked only from the user's download confirmation when the size is otherwise unknown. */
internal object PodcastAudioSize {
    private val byteRange = Regex("""bytes 0-0/(\d{1,13})""", RegexOption.IGNORE_CASE)

    fun lookup(url: String, factory: Call.Factory = PodcastNetwork.client): Long? {
        val link = PodcastNetwork.checked(url)
        val base = Request.Builder().url(link).tag(PodcastNetwork.AudioRequest::class.java, PodcastNetwork.AudioRequest).header("Accept-Encoding", "identity")
        val head = execute(factory, base.head().build())
        head?.use { reply ->
            if (reply.code == 200 && isAudio(reply)) {
                podcastLength(reply.header("Content-Length")?.toLongOrNull())?.let { return it }
            }
            if (reply.code !in listOf(200, 204, 405, 501)) return null
        } ?: return null
        // Do not read the body (including when the host ignores Range and sends a full response).
        return execute(factory, base.get().header("Range", "bytes=0-0").build())?.use { reply ->
            if (reply.code != 206 || !isAudio(reply)) return@use null
            val length = reply.header("Content-Length")
            if (length != null && length.toLongOrNull() != 1L) return@use null
            podcastLength(byteRange.matchEntire(reply.header("Content-Range").orEmpty())?.groupValues?.get(1)?.toLongOrNull())
        }
    }

    private fun isAudio(response: Response): Boolean {
        val format = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
        val encoding = response.header("Content-Encoding")
        return (encoding == null || encoding.equals("identity", true)) &&
            (format.isNullOrEmpty() || format.startsWith("audio/") || format == "application/octet-stream")
    }

    private fun execute(factory: Call.Factory, request: Request): Response? = try {
        factory.newCall(request).apply { timeout().timeout(4, TimeUnit.SECONDS) }.execute()
    } catch (_: IOException) {
        null
    }
}
