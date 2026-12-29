package com.korenskoy.yandexmusic.data.player

import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession.ControllerInfo
import com.korenskoy.yandexmusic.data.download.OfflineArtworkMode
import java.util.concurrent.ConcurrentHashMap

/** Search results, permissions and late replies belong to one browser, never to the session as a whole. */
@OptIn(UnstableApi::class)
internal class CarLibraryClients(private val tree: MediaLibraryTree) {
    private class Search(val query: String) {
        @Volatile var result: MediaLibraryTree.Search? = null
    }

    private val searches = ConcurrentHashMap<ControllerInfo, Search>()
    private val queues = ConcurrentHashMap<ControllerInfo, MediaLibraryTree.Search>()

    fun queue(browser: ControllerInfo): MediaLibraryTree.Search? = queues[browser]?.takeIf { it.current() }
    private val artwork = ConcurrentHashMap<ControllerInfo, CarArtworkLease>()

    fun disconnect(browser: ControllerInfo) {
        searches.remove(browser)
        queues.remove(browser)
        artwork.remove(browser)?.close()
    }

    fun close() {
        searches.clear()
        queues.clear()
        artwork.values.forEach { it.close() }
        artwork.clear()
    }

    /** Old clients send a flag mask in the connection hints. Media3 also supports a browsable-only flag. */
    fun root(session: MediaLibrarySession, browser: ControllerInfo, params: LibraryParams?): String {
        if (params?.isRecent == true) return CarCatalogue.RECENT
        if (params?.isOffline == true) return CarCatalogue.OFFLINE
        if (params?.isSuggested == true) return CarCatalogue.SUGGESTED
        val hints = Bundle(browser.connectionHints).apply { params?.extras?.let(::putAll) }
        val limit = MediaConstants.EXTRAS_KEY_ROOT_CHILDREN_LIMIT
        val onlyFolders = hints.getBoolean(MediaConstants.EXTRA_KEY_ROOT_CHILDREN_BROWSABLE_ONLY, false)
        val auto = isCar(session, browser)
        val constrained = hints.containsKey(limit) || onlyFolders || hints.containsKey(CarCatalogue.LEGACY_FLAGS)
        if (!auto && !constrained) return MediaLibraryTree.ROOT_ID
        // Every root item for a constrained browser is a folder. A limit of zero is not useful for navigation.
        return CarCatalogue.root(hints.getInt(limit, 4))
    }

    private fun isCar(session: MediaLibrarySession, browser: ControllerInfo) =
        session.isAutoCompanionController(browser) || session.isAutomotiveController(browser) ||
            browser.packageName == "com.google.android.projection.gearhead" || browser.packageName == "com.android.car.media"

    /** Grant an opaque prefix only to a trusted controller. Local artwork and file URIs never leave the app. */
    fun lease(session: MediaLibrarySession, browser: ControllerInfo): CarArtworkLease? {
        if (!browser.isTrusted || !isCar(session, browser)) return null
        val existing = artwork[browser]
        if (existing != null && existing.current()) return existing
        artwork.remove(browser)?.close()
        val lease = tree.artwork(browser.packageName) ?: return null
        artwork[browser] = lease
        return lease
    }

    fun cover(item: MediaItem, lease: CarArtworkLease?): MediaItem {
        val uri = item.mediaMetadata.artworkUri ?: return item
        val offline = OfflineArtworkMode.localOnly || item.mediaId.startsWith(MediaLibraryTree.DOWNLOADED_PREFIX)
        val exposed = when (uri.scheme) {
            "android.resource" -> return item
            "https" -> {
                val station = item.mediaMetadata.mediaType == MediaMetadata.MEDIA_TYPE_RADIO_STATION
                if (lease == null && CarArtworkRule.canExposeDirectly(uri.toString(), offline, station)) return item
                lease?.alias(uri.toString(), offline)
            }
            else -> null
        }
        return item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setArtworkUri(exposed).build()).build()
    }

    suspend fun search(browser: ControllerInfo, query: String): MediaLibraryTree.Search? {
        val request = Search(query)
        searches[browser] = request
        val result = tree.search(query)
        if (request !== searches[browser]) return null
        if (result == null || !result.current()) {
            searches.remove(browser, request)
            return null
        }
        request.result = result
        return result
    }

    fun found(browser: ControllerInfo, query: String? = null): MediaLibraryTree.Search? {
        val cached = searches[browser] ?: return null
        if (query != null && cached.query != query) return null
        val result = cached.result ?: return null
        if (result.current()) return result
        searches.remove(browser, cached)
        return null
    }

    suspend fun children(browser: ControllerInfo, parentId: String, page: Int, pageSize: Int, lease: CarArtworkLease?): List<MediaItem>? {
        val offset = CarCatalogue.offset(parentId) ?: return null
        val parent = if (offset > 0) parentId.substringAfter('/', "").substringAfter('/', "") else parentId
        val all = if (parent == CarCatalogue.QUEUE) {
            val current = tree.queue()?.takeIf { it.current() } ?: return null
            queues[browser] = current
            current.items
        } else tree.children(parent) ?: return null
        val max = MusicService.MAX_LIBRARY_PAGE_SIZE
        if (offset > 0 && offset >= all.size) return null
        val size = all.size - offset
        // Some legacy car browsers ask for Int.MAX_VALUE and never request page 2.
        if (page == 0 && pageSize > max && size > max) {
            val end = offset + max - 1
            return all.subList(offset, end).map { cover(it, lease) } + tree.more(parent, end)
        }
        val range = CarCatalogue.page(size, page, pageSize, max)
        return range.map { cover(all[offset + it], lease) }
    }
}
