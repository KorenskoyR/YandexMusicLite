package com.korenskoy.yandexmusic.data.podcast

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** App-private, disposable metadata only. Never cache media or headers here. */
internal class PodcastFeedCache(private val dir: File) {
    private val json = Json { ignoreUnknownKeys = true }
    private fun key(url: String): String = MessageDigest.getInstance("SHA-256")
        .digest(url.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
    suspend fun read(url: String): PodcastFeed? = withContext(Dispatchers.IO) {
        val aliases = if (RadioTOfficial.existingFeed(url)) listOf(RadioTOfficial.RSS, RadioTOfficial.FEEDBURNER_RSS, url).distinct()
            else listOf(url)
        // Older versions used a separate cache file per spelling. Keep the newest valid
        // snapshot, but preserve the exact subscription key used for progress and downloads.
        aliases.map { File(dir, key(it)) }.filter { it.isFile }.sortedByDescending { it.lastModified() }
            .firstNotNullOfOrNull { file ->
                try {
                    if (file.length() !in 1..FILE_LIMIT || System.currentTimeMillis() - file.lastModified() > AGE) null
                    else json.decodeFromString<PodcastFeed>(file.readText()).takeIf {
                        it.url in aliases && it.episodes.size in 1..300
                    }?.copy(url = url)?.audioEpisodesOnly()?.takeIf { it.episodes.isNotEmpty() }
                } catch (_: IOException) { null } catch (_: SerializationException) { null }
            }
    }

    suspend fun put(feed: PodcastFeed) = withContext(Dispatchers.IO) {
        val audioOnly = feed.audioEpisodesOnly()
        if (audioOnly.episodes.isEmpty()) return@withContext
        try {
            if (!dir.isDirectory && !dir.mkdirs()) return@withContext
            var saved = audioOnly
            var data = json.encodeToString(saved).toByteArray(Charsets.UTF_8)
            while (data.size > FILE_LIMIT && saved.episodes.size > 1) {
                saved = saved.copy(episodes = saved.episodes.take(saved.episodes.size / 2), hasMore = true)
                data = json.encodeToString(saved).toByteArray(Charsets.UTF_8)
            }
            if (data.size > FILE_LIMIT) return@withContext
            val dest = File(dir, key(if (RadioTOfficial.existingFeed(feed.url)) RadioTOfficial.RSS else feed.url))
            val tmp = File.createTempFile("feed-", ".tmp", dir)
            try {
                tmp.writeBytes(data)
                if (!tmp.renameTo(dest)) return@withContext
            } finally { tmp.delete() }
            dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") }
                ?.sortedByDescending { it.lastModified() }?.drop(20)?.forEach { it.delete() }
        } catch (_: IOException) { /* low space never prevents streaming */ }
    }
    private companion object {
        const val FILE_LIMIT = 256L * 1024
        const val AGE = 45L * 24 * 60 * 60 * 1000
    }
}
