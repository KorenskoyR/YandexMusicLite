package com.korenskoy.yandexmusic.data.download

import android.content.Context
import android.util.Log
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.data.repository.LibraryRepository
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.repository.AccountSession
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/** Normalize metadata only when the library changes, not for each song in a long download. */
internal class OfflineArtworkCatalog(liked: List<TrackDetailsDto>, collections: List<OfflineCollection>) {
    val retained = mutableSetOf<String>()
    val saved = mutableMapOf<String, OfflineCover>()
    private val byTrack = mutableMapOf<String, MutableSet<OfflineCover>>()

    init {
        val known = mutableMapOf<String, OfflineCover?>()
        fun add(source: String?, id: String, kept: Boolean) {
            if (source.isNullOrBlank()) return
            val cover = known.getOrPut(source) { OfflineCover.from(source) } ?: return
            retained.add(cover.key)
            if (kept) saved[cover.key] = cover
            byTrack.getOrPut(id) { mutableSetOf() }.add(cover)
        }
        fun track(track: TrackDetailsDto, kept: Boolean) {
            if (track.isLocal || track.isRadio) return
            add(track.coverUri ?: track.albums.firstNotNullOfOrNull { it.coverUri }, track.idString, kept)
        }
        liked.forEach { track(it, false) }
        for (collection in collections) {
            for (item in collection.tracks) {
                add(collection.coverUri, item.idString, true)
                track(item, true)
            }
        }
    }

    fun available(downloaded: Set<String>) = buildMap {
        for (id in downloaded) byTrack[id]?.forEach { put(it.key, it) }
    }
}

/** A disconnected USB drive prevents network repair but must never strip a saved album of its art. */
internal class OfflineArtworkIndex(catalog: OfflineArtworkCatalog, downloaded: Set<String>) {
    constructor(liked: List<TrackDetailsDto>, collections: List<OfflineCollection>, downloaded: Set<String>) :
        this(OfflineArtworkCatalog(liked, collections), downloaded)

    val retained: Set<String> = catalog.retained
    val wanted = catalog.available(downloaded)
    val importable = catalog.saved + wanted
}

/** Reconciles catalogue metadata on IO. Never starts an audio job, opens a SAF document or waits for a network request. */
@Singleton
internal class OfflineArtwork @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val auth: AuthRepository,
    private val cache: PlaylistCacheManager,
    private val library: LibraryRepository,
    private val collections: OfflineCollections,
    private val downloads: TrackDownloadManager
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val changes = Mutex()
    private var observed = auth.allAccounts.value.map { it.uid }.toSet()
    private val tried = mutableSetOf<String>()
    private var lastOwner: String? = null
    private var lastCatalog: CatalogSnapshot? = null

    private class CatalogSnapshot(
        val owner: String,
        val folder: String,
        val liked: List<TrackDetailsDto>,
        val groups: List<OfflineCollection>,
        val catalog: OfflineArtworkCatalog
    )

    fun start() {
        OfflineArtworkMode.bind { auth.activeAccount.value?.takeIf { it.hasRealUid }?.uid }
        scope.launch {
            safely {
                downloads.awaitInitialScan()
                collections.ensureLoaded()
                changes.withLock { migrate() }
            }
            val metadata = combine(auth.activeAccount, collections.all, library.likedTracks) { _, _, _ -> Unit }
            combine(metadata, downloads.downloadedTrackIds, auth.allAccounts, OfflineArtworkMode.restricted) { _, _, _, _ -> Unit }
                .conflate().collect {
                    delay(450L) // Batch fast completion events, including songs already in the reserve.
                    safely { changes.withLock { refresh() } }
                }
        }
    }

    private suspend fun safely(block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The account or disk may be temporarily inaccessible. Keep the last working covers.
            Log.w("OfflineArtwork", "Offline artwork update deferred")
        }
    }

    private suspend fun index(account: UserAccount): OfflineArtworkIndex? {
        val folder = account.folderName
        // Previous releases address these lists by folder. Never assign ambiguous metadata to either profile.
        if (auth.allAccounts.value.count { it.folderName == folder } != 1) return null
        val current = library.likedTracks.value
        val groups = collections.artworkCollections(folder)
        val snapshot = lastCatalog?.takeIf { it.owner == account.uid && it.folder == folder }
        if (snapshot != null && snapshot.liked === current && snapshot.groups === groups) {
            return OfflineArtworkIndex(snapshot.catalog, downloads.downloadedTrackIds.value)
        }
        val liked = cache.loadLikedTracks(folder)
        if (cache.retainedLikes(folder).size != liked.size) return null
        val catalog = OfflineArtworkCatalog(liked, groups)
        if (auth.activeAccount.value?.uid == account.uid) {
            lastCatalog = CatalogSnapshot(account.uid, folder, current, groups, catalog)
        }
        return OfflineArtworkIndex(catalog, downloads.downloadedTrackIds.value)
    }

    private suspend fun migrate() {
        OfflineCoverStore.importStaged(context) { old ->
            for (account in auth.allAccounts.value.filter { it.hasRealUid }) {
                val data = index(account) ?: continue
                val files = OfflineCoverStore(context, OfflineArtworkMode.profile(account.uid))
                copyAvailable(old, files, data, { auth.allAccounts.value.any { it.uid == account.uid } })
            }
        }
    }

    private suspend fun refresh() {
        val accounts = auth.allAccounts.value.map { it.uid }.toSet()
        for (gone in observed - accounts) {
            OfflineCoverStore(context, OfflineArtworkMode.profile(gone)).clear()
        }
        observed = accounts
        val active = auth.activeAccount.value?.takeIf { it.hasRealUid }
        if (active == null) {
            lastCatalog = null
            return
        }
        val owner = OfflineArtworkMode.profile(active.uid)
        if (owner != lastOwner) {
            tried.clear()
            lastOwner = owner
        }
        val session = AccountSession.local(auth)
        val data = index(active) ?: return
        if (!session.current() || session.uid != active.uid) return
        val files = OfflineCoverStore(context, owner)
        files.retain(data.retained)
        tried.retainAll(data.importable.keys)
        if (data.importable.isEmpty()) return
        SingletonImageLoader.get(context).diskCache?.let { disk ->
            copyAvailable(disk, files, data, session::current, tried)
        }
        if (OfflineArtworkMode.localOnly || !session.current() || !active.hasVerifiedActivePlus()) return
        if (data.wanted.values.any { !files.present(it) }) {
            OfflineCoverWorker.schedule(context, owner)
        }
    }

    private fun copyAvailable(
        disk: DiskCache,
        files: OfflineCoverStore,
        data: OfflineArtworkIndex,
        current: () -> Boolean,
        attempted: MutableSet<String>? = null
    ) {
        var changed = false
        for (cover in data.importable.values) {
            if (!current()) break
            if (attempted?.add(cover.key) == false || files.present(cover)) continue
            if (files.copyFrom(disk, cover, current)) changed = true
        }
        if (changed) OfflineArtworkMode.changed()
    }

    /** Re-check profile and ownership at commit. A late HTTP reply must not resurrect a removed cover. */
    suspend fun repair(owner: String, load: suspend (OfflineCover) -> ByteArray?): Boolean {
        val session = AccountSession.capture(auth) ?: return true
        val account = auth.activeAccount.value ?: return true
        if (!account.hasRealUid || OfflineArtworkMode.profile(account.uid) != owner) return true
        fun valid() = session.current() && session.uid == account.uid && !OfflineArtworkMode.localOnly &&
            auth.activeAccount.value?.hasVerifiedActivePlus() == true
        if (!valid()) return true
        downloads.awaitInitialScan()
        collections.ensureLoaded()
        val files = OfflineCoverStore(context, owner)
        val groups = collections.all.value
        val liked = library.likedTracks.value
        val downloaded = downloads.downloadedTrackIds.value
        fun unchanged() = groups === collections.all.value && liked === library.likedTracks.value &&
            downloaded === downloads.downloadedTrackIds.value
        val pending = changes.withLock { index(account) } ?: return true
        var complete = true
        var saved = false
        try {
            for (cover in pending.wanted.values) {
                if (!valid()) break
                if (!unchanged()) return false
                if (files.present(cover)) continue
                val bytes = load(cover)
                if (bytes == null) {
                    complete = false
                    continue
                }
                if (files.save(cover, bytes) { valid() && unchanged() }) saved = true
            }
        } finally {
            if (saved) OfflineArtworkMode.changed()
        }
        return complete
    }
}
