package com.korenskoy.yandexmusic.data.podcast

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

/** Metadata is only an admission check; the public discovery probe also verifies server MIME and bytes. */
internal object PodcastAudioPolicy {
    private val audioExtensions = setOf("mp3", "m4a", "m4b", "aac", "flac", "opus", "ogg", "oga", "wav", "aif", "aiff")
    private val videoExtensions = setOf("mp4", "mov", "m4v", "avi", "webm", "mkv", "mpeg", "mpg")
    fun mime(raw: String?): String = raw.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)

    fun admits(url: String, raw: String?): Boolean {
        val endpoint = url.toHttpUrlOrNull()?.takeIf(PodcastNetwork::acceptable) ?: return false
        val kind = mime(raw)
        val extension = endpoint.encodedPath.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (kind.startsWith("audio/")) return extension !in videoExtensions ||
            extension == "mp4" && kind == "audio/mp4"
        return (kind.isEmpty() || kind == "application/octet-stream") && extension in audioExtensions
    }

    fun acceptsStreamType(raw: String?): Boolean {
        val kind = mime(raw)
        return kind.isEmpty() || kind.startsWith("audio/") || kind == "application/octet-stream"
    }

    /** Reject a textual document mislabeled as audio before giving its bytes to the player. */
    fun startsWithDocument(bytes: ByteArray): Boolean {
        val start = bytes.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\r', '\n', '\t')
        return start.startsWith("<") || start.startsWith("{") || start.startsWith("[")
    }
}

internal fun PodcastEpisode.isPodcastAudio(): Boolean = PodcastAudioPolicy.admits(audioUrl, mimeType)
internal fun PodcastFeed.audioEpisodesOnly(): PodcastFeed = copy(episodes = episodes.filter(PodcastEpisode::isPodcastAudio))
