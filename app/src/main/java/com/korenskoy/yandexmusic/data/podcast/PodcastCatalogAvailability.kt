package com.korenskoy.yandexmusic.data.podcast

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** Evidence of a bounded audio-prefix request, not a promise that the entire episode will play. */
data class PodcastCatalogProof(
    val episode: PodcastEpisode, val artworkUrl: String?, val networkHandle: Long, val checkedAtMs: Long,
) {
    fun isFresh(currentNetwork: Long?, nowMs: Long): Boolean =
        networkHandle == currentNetwork && nowMs - checkedAtMs in 0 until PROOF_AGE_MS
}

internal const val PROOF_AGE_MS = 120_000L
internal const val CATALOG_PAGE_SIZE = 4
internal data class PodcastConnection(val handle: Long?, val validated: Boolean = false)

/** A finite result from a supported API query, revealed/screened a page at a time. */
internal class PodcastCatalogQueue(shows: List<PodcastDirectoryShow>) {
    private val distinct = shows.distinctBy {
        if (RadioTOfficial.existingFeed(it.feedUrl)) RadioTOfficial.RSS
        else podcastIdentity(it.feedUrl) ?: it.feedUrl
    }
    private var offset = 0
    val hasMore: Boolean get() = offset < distinct.size
    fun takePage(): List<PodcastDirectoryShow> =
        distinct.drop(offset).take(CATALOG_PAGE_SIZE).also { offset += it.size }
}

/** Checks only a public discovery show on this device's current default network. */
internal class PodcastCatalogAvailability(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private data class Key(val network: PodcastConnection, val feedUrl: String)
    private data class Cached(val proof: PodcastCatalogProof?, val checkedAt: Long)
    private val memory = LinkedHashMap<Key, Cached>(128, 0.75f, true)

    fun currentConnection(): PodcastConnection {
        val manager = connectivity ?: return PodcastConnection(null)
        val network = manager.activeNetwork ?: return PodcastConnection(null)
        return PodcastConnection(network.networkHandle,
            manager.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
    }

    fun currentNetwork(): Long? = currentConnection().handle

    fun networks() = callbackFlow<PodcastConnection> {
        val manager = connectivity
        trySend(currentConnection())
        if (manager == null) {
            close()
            return@callbackFlow
        }
        val listener = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { trySend(currentConnection()) }
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                trySend(PodcastConnection(network.networkHandle,
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)))
            }
            override fun onLost(network: Network) {
                val current = currentConnection()
                trySend(if (current.handle == network.networkHandle) PodcastConnection(null) else current)
            }
        }
        try {
            manager.registerDefaultNetworkCallback(listener)
        } catch (_: RuntimeException) {
            close()
            return@callbackFlow
        }
        awaitClose { runCatching { manager.unregisterNetworkCallback(listener) } }
    }.distinctUntilChanged()

    suspend fun check(show: PodcastDirectoryShow, network: PodcastConnection): PodcastCatalogProof? {
        val handle = network.handle ?: return null
        if (currentConnection() != network) return null
        val key = Key(network, show.feedUrl)
        memory[key]?.takeIf {
            SystemClock.elapsedRealtime() - it.checkedAt in 0 until if (it.proof != null) PROOF_AGE_MS else 20_000L
        }?.let { return it.proof }
        val found = withTimeoutOrNull(7_000) {
            try {
                val feed = PodcastRepository.catalogProbeFeed(show.feedUrl)
                val episode = feed.episodes.firstOrNull(PodcastEpisode::isPodcastAudio) ?: return@withTimeoutOrNull null
                if (!PodcastNetwork.confirmCatalogAudio(episode.audioUrl)) return@withTimeoutOrNull null
                PodcastCatalogProof(episode, episode.artworkUrl ?: feed.artworkUrl, handle, SystemClock.elapsedRealtime())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IOException) { null }
        }
        if (currentConnection() != network) return null
        memory[key] = Cached(found, SystemClock.elapsedRealtime())
        if (memory.size > 96) memory.remove(memory.keys.first())
        return found
    }
}

internal object PodcastAudioPrefix {
    const val LIMIT = 64
    private val range = Regex("""bytes 0-(\d+)/(?:\d+|\*)""", RegexOption.IGNORE_CASE)
    fun acceptsHeaders(status: Int, contentRange: String?, contentType: String?): Boolean {
        val mime = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        if (!(mime.startsWith("audio/") || mime == "application/octet-stream")) return false
        val covered = range.matchEntire(contentRange.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
        return status == 200 || status == 206 && covered != null && covered in 0 until LIMIT
    }

    fun looksLikeAudio(data: ByteArray, length: Int): Boolean {
        fun ascii(start: Int, s: String) = start + s.length <= length &&
            s.indices.all { data[start + it].toInt() and 255 == s[it].code }
        val frame = length >= 3 && (data[0].toInt() and 255) == 255 &&
            (data[1].toInt() and 224) == 224 && (data[2].toInt() and 255) != 255
        val oggAudio = ascii(0, "OggS") && (4 until length).any { ascii(it, "OpusHead") || ascii(it, "vorbis") }
        val mp4Audio = ascii(4, "ftyp") && (ascii(8, "M4A ") || ascii(8, "M4B "))
        return ascii(0, "ID3") || frame || ascii(0, "fLaC") || oggAudio ||
            (ascii(0, "RIFF") && ascii(8, "WAVE")) || mp4Audio
    }
}
