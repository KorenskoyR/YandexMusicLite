package com.korenskoy.yandexmusic.data.account

import com.korenskoy.yandexmusic.data.crash.CrashLog
import com.korenskoy.yandexmusic.data.local.LocalArtProvider
import com.korenskoy.yandexmusic.data.download.AutoDownloadBaseline
import com.korenskoy.yandexmusic.data.download.OfflineCollections
import com.korenskoy.yandexmusic.data.download.OfflineDownloads
import com.korenskoy.yandexmusic.data.download.OfflineSync
import com.korenskoy.yandexmusic.data.network.NetworkMonitor
import com.korenskoy.yandexmusic.data.network.TimeSync
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.data.player.AppEqualizer
import com.korenskoy.yandexmusic.data.player.LinkState
import com.korenskoy.yandexmusic.data.player.PlaybackController
import com.korenskoy.yandexmusic.data.repository.LibraryRepository
import com.korenskoy.yandexmusic.data.repository.LikedAlbumsRepository
import com.korenskoy.yandexmusic.data.repository.LikedArtistsRepository
import com.korenskoy.yandexmusic.data.repository.RadioRepository
import com.korenskoy.yandexmusic.data.repository.SearchHistoryRepository
import com.korenskoy.yandexmusic.data.repository.UserPlaylistsRepository
import com.korenskoy.yandexmusic.data.wave.WaveHistoryStore
import com.korenskoy.yandexmusic.data.wave.WaveTuningStore
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import android.content.Context
import android.os.SystemClock
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.download.DownloadScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** Outcome of the latest Yandex Plus verification attempt (used by [NoPlusScreen]). */
enum class PlusCheckOutcome {
    ConfirmedActive,
    ConfirmedMissing,
    NetworkOrServerError
}

/**
 * The signed-in session: syncing the user's data, and switching or leaving accounts. Everything that
 * is per user (likes, playlists, wave queue, history, caches) is reset here, in one place, so the
 * screens only ask for an action.
 */
@Singleton
class AccountSessionManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val api: YandexMusicApi,
    private val authRepository: AuthRepository,
    private val settingsRepository: SettingsRepository,
    private val playbackController: PlaybackController,
    private val libraryRepository: LibraryRepository,
    private val playlistsRepository: UserPlaylistsRepository,
    private val albumsRepository: LikedAlbumsRepository,
    private val artistsRepository: LikedArtistsRepository,
    private val appEqualizer: AppEqualizer,
    private val radioRepository: RadioRepository,
    private val waveTuningStore: WaveTuningStore,
    private val networkMonitor: NetworkMonitor,
    private val cacheManager: PlaylistCacheManager,
    private val downloadScheduler: DownloadScheduler,
    private val offline: OfflineDownloads,
    private val offlineCollections: OfflineCollections,
    private val offlineSync: OfflineSync,
    private val autoDownloadBaseline: AutoDownloadBaseline,
    private val searchHistoryRepository: SearchHistoryRepository,
    private val waveHistoryStore: WaveHistoryStore,
    private val httpClient: dagger.Lazy<okhttp3.OkHttpClient>
) {
    /** Syncs outlive any screen. */
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e ->
            Log.e(TAG, "Session job failed", e)
            CrashLog.recordNonFatal("AccountSession", e)
        }
    )

    private val _plusCheckInProgress = MutableStateFlow(false)
    val plusCheckInProgress: StateFlow<Boolean> = _plusCheckInProgress.asStateFlow()

    private val _startupPlusChecked = MutableStateFlow(false)
    val startupPlusChecked: StateFlow<Boolean> = _startupPlusChecked.asStateFlow()

    private val _lastPlusOutcome = MutableStateFlow<PlusCheckOutcome?>(null)
    val lastPlusOutcome: StateFlow<PlusCheckOutcome?> = _lastPlusOutcome.asStateFlow()

    private val profileMutex = Mutex()
    private val statusMutex = Mutex()
    private var statusJob: Deferred<Unit>? = null

    init {
        // Re-verify subscription immediately when internet connectivity is restored (#23).
        networkMonitor.isConnectedFlow
            .filter { it }
            .onEach {
                val active = authRepository.getActiveAccount()
                if (active != null && (!_startupPlusChecked.value || !active.hasVerifiedActivePlus())) {
                    scope.launch { refreshAccountStatus() }
                }
            }
            .launchIn(scope)

        // Preemptively refresh subscription in background (every 15m) even when UI is hidden under a navigator (#23).
        scope.launch {
            while (true) {
                delay(BACKGROUND_PLUS_CHECK_MS)
                ensurePlusVerifiedPeriodic()
            }
        }
        playbackController.isPlaying
            .filter { it }
            .onEach { ensurePlusVerifiedPeriodic() }
            .launchIn(scope)
    }

    /** Runs [action] in the session scope: an account change is never cut short by a closing screen. */
    fun launch(action: suspend AccountSessionManager.() -> Unit) {
        scope.launch { action() }
    }

    /** Cached library and playlists, shown before any network. */
    suspend fun loadCached() {
        offlineCollections.ensureLoaded()
        libraryRepository.loadCached()
        playlistsRepository.loadCached()
        albumsRepository.loadCached()
        artistsRepository.loadCached()
        downloadScheduler.resume()
    }

    /** Likes, charts, playlists and the My Wave queue. Concurrent calls join the requests already running. */
    fun syncAll() {
        scope.launch { refreshAccountStatus() }
        scope.launch { libraryRepository.refreshCharts() }
        syncLibraryNow()
        playbackController.primeWave()
    }

    private var libraryJob: Job? = null
    private var librarySyncedAt: Long? = null
    private var artistsSyncedAt: Long? = null

    /**
     * Likes, playlists (own and saved) and albums from the server, all at once; kept playlists follow.
     * A sync already running is joined, never doubled. Each list is light: likes and albums ask for ids
     * first and fetch more only when something changed, a playlist's tracks only for a new revision.
     */
    fun syncLibraryNow(): Job {
        libraryJob?.takeIf { it.isActive }?.let { return it }
        librarySyncedAt = clock()
        return scope.launch {
            coroutineScope {
                launch { syncLikes() }
                launch { albumsRepository.loadCached(); albumsRepository.refresh() }
                launch {
                    artistsRepository.loadCached()
                    val now = clock()
                    val shouldRefreshArtists = artistsRepository.artists.value.isEmpty() ||
                        LibrarySyncPolicy.due(artistsSyncedAt, now, ARTISTS_SYNC_INTERVAL_MS)
                    if (shouldRefreshArtists && artistsRepository.refresh()) {
                        artistsSyncedAt = clock()
                    }
                }
                launch {
                    playlistsRepository.loadCached()
                    // First what was added without a connection, so the refreshed list already has it
                    val waitingForList = playlistsRepository.playlists.value.isEmpty()
                    if (!waitingForList) playlistsRepository.flushPendingAdds()
                    if (playlistsRepository.refresh() && waitingForList) {
                        playlistsRepository.flushPendingAdds(afterRefresh = true)
                    }
                    // Kept playlists follow what changed on the server
                    offlineSync.refreshAll()
                }
            }
        }.also { libraryJob = it }
    }

    /**
     * The same as [syncLibraryNow] when the last sync is older than [maxAgeMs] — the app coming to the screen,
     * the library opened, the timer while the app is shown. Skipped without a sign-in or a network, and while
     * the music stream is struggling: the music comes first.
     */
    fun syncLibraryIfStale(maxAgeMs: Long) {
        if (authRepository.getToken().isNullOrEmpty()) return
        if (!LibrarySyncPolicy.due(librarySyncedAt, clock(), maxAgeMs)) return
        if (!networkMonitor.isCurrentlyConnected() || playbackController.linkState.value != LinkState.GOOD) return
        syncLibraryNow()
    }

    private val clock: () -> Long = SystemClock::elapsedRealtime

    /** Likes only; new likes are downloaded when auto-download is on. */
    suspend fun syncLikes() {
        val login = libraryRepository.session() ?: return
        libraryRepository.loadCached()
        if (!login.current()) return
        val changed = libraryRepository.syncLikes()
        if (!settingsRepository.autoDownloadLikedTracks.first() || !login.current()) return
        val liked = libraryRepository.likedTracks.value
        when {
            // On since before "only the new likes": what is liked now is the start, nothing is fetched now
            autoDownloadBaseline.get() == null -> if (liked.isNotEmpty()) autoDownloadBaseline.set(liked.map { it.idString })
            changed -> downloadScheduler.downloadNewLikes(login)
        }
    }

    /** Refreshes account subscription status (hasPlus) and profile info from the server (single-flight). */
    suspend fun refreshAccountStatus() {
        val active = authRepository.getActiveAccount() ?: return
        if (active.token.isBlank()) return
        val running = statusMutex.withLock {
            statusJob?.takeIf { it.isActive } ?: scope.async(Dispatchers.IO) {
                doRefreshAccountStatus(active.uid, active.token)
            }.also { statusJob = it }
        }
        try {
            running.await()
        } catch (e: CancellationException) {
            if (authRepository.getActiveAccount()?.uid != active.uid) return
            throw e
        }
    }

    /**
     * The head unit may report a hotspot before it has a route to Yandex. Join the regular
     * reconnect check and retry transient failures only. The caller bounds this wait.
     */
    internal suspend fun verifyForBackgroundStart() {
        val token = authRepository.getToken() ?: return
        for (retryDelay in BACKGROUND_RETRY_DELAYS_MS) {
            if (retryDelay > 0) delay(retryDelay)
            networkMonitor.isConnectedFlow.first { it }
            val active = authRepository.getActiveAccount() ?: return
            if (active.token != token || active.hasVerifiedActivePlus()) return
            refreshAccountStatus()
            if (lastPlusOutcome.value != PlusCheckOutcome.NetworkOrServerError) return
        }
    }

    private suspend fun cancelStatusRefresh() {
        statusMutex.withLock {
            statusJob?.cancel()
            statusJob = null
        }
    }

    private suspend fun doRefreshAccountStatus(requestUid: String, requestToken: String) {
        _plusCheckInProgress.value = true
        try {
            val status = api.getAccountStatus().result ?: run {
                _lastPlusOutcome.value = PlusCheckOutcome.NetworkOrServerError
                return
            }
            val nowMs = TimeSync.currentTimeMillis()
            if (UserAccount.isRealUid(requestUid) && UserAccount.isRealUid(status.uidString) &&
                status.uidString != requestUid
            ) {
                _lastPlusOutcome.value = PlusCheckOutcome.NetworkOrServerError
                return
            }
            val plusRes = status.resolvePlusStatus(nowMs)
            val updated = authRepository.updateAccountIfPresent(requestUid, requestToken) { current ->
                val resolvedUid = status.uidString.takeIf { !current.hasRealUid && UserAccount.isRealUid(it) } ?: current.uid
                current.copy(
                    uid = resolvedUid,
                    displayName = status.displayUserName.ifBlank { current.displayName },
                    login = status.account?.login?.ifBlank { current.login } ?: current.login,
                    avatarUrl = status.avatarUrl ?: current.avatarUrl,
                    activatedWithPlus = current.activated || (UserAccount.isRealUid(resolvedUid) &&
                        plusRes.known && plusRes.hasPlus && (plusRes.expiresAtMs?.let { it > nowMs } != false)),
                    hasPlus = if (plusRes.known) plusRes.hasPlus else current.hasPlus,
                    plusCheckedAt = if (plusRes.known) nowMs else current.plusCheckedAt,
                    plusExpiresAt = if (plusRes.known) plusRes.expiresAtMs else current.plusExpiresAt
                )
            } ?: return

            if (requestUid != updated.uid && UserAccount.isRealUid(updated.uid)) {
                migrateProvisionalProfile(requestUid, updated.uid)
            }
            val stillActive = authRepository.getActiveAccount()?.uid == updated.uid
            if (plusRes.known) {
                if (stillActive) _startupPlusChecked.value = true
                _lastPlusOutcome.value = if (updated.hasVerifiedActivePlus(nowMs)) {
                    PlusCheckOutcome.ConfirmedActive
                } else {
                    PlusCheckOutcome.ConfirmedMissing
                }
            } else {
                _lastPlusOutcome.value = PlusCheckOutcome.NetworkOrServerError
            }
            if (stillActive && plusRes.known && !updated.hasVerifiedActivePlus(nowMs)) {
                withContext(Dispatchers.Main.immediate) {
                    if (authRepository.getActiveAccount() == updated) playbackController.stopForMissingPlus()
                }
            }
            if (stillActive && updated.avatarUrl == null) fetchMissingAvatar(updated.uid, requestToken)
            Log.i(TAG, "Account status refreshed: hasPlus=${updated.hasPlus} (known=${plusRes.known}, expiresAt=${plusRes.expiresAtMs})")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _lastPlusOutcome.value = PlusCheckOutcome.NetworkOrServerError
            Log.d(TAG, "Account status refresh: ${e.message}")
        } finally {
            _plusCheckInProgress.value = false
        }
    }

    // Login info is optional. Its timeout must never delay a successful subscription check.
    private fun fetchMissingAvatar(uid: String, token: String) {
        scope.launch(Dispatchers.IO) {
            try {
                if (authRepository.getToken() != token) return@launch
                val info = api.getYandexLoginInfo()
                if (info.id != uid) return@launch
                val avatar = info.avatarUrl ?: return@launch
                authRepository.updateAccountIfPresent(uid, token) { it.copy(avatarUrl = it.avatarUrl ?: avatar) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(TAG, "Avatar unavailable: ${e.javaClass.simpleName}")
            }
        }
    }

    private suspend fun migrateProvisionalProfile(oldUid: String, newUid: String) {
        settingsRepository.migrateProfile(oldUid, newUid)
        appEqualizer.migrateProfile(oldUid, newUid)
        radioRepository.migrateProfile(oldUid, newUid)
        waveTuningStore.migrateIfNeeded(oldUid, newUid)
        waveHistoryStore.migrateIfNeeded(oldUid, newUid)
    }

    /** Verifies Plus on startup / foreground; runs without throttling until confirmed in this process session. */
    fun refreshPlusIfStale() {
        val active = authRepository.getActiveAccount() ?: return
        val needsStartupCheck = !_startupPlusChecked.value
        val stale24h = active.isPlusGraceExpired()
        if (!needsStartupCheck && !stale24h) return
        scope.launch { refreshAccountStatus() }
    }

    /** Periodic subscription re-check while the app runs continuously in background/foreground on a head unit (#23). */
    fun ensurePlusVerifiedPeriodic() {
        val active = authRepository.getActiveAccount() ?: return
        if (!networkMonitor.isCurrentlyConnected()) return
        if (!_startupPlusChecked.value || active.needsPreemptivePlusRefresh() || !active.hasVerifiedActivePlus()) {
            scope.launch { refreshAccountStatus() }
        }
    }

    /** Fills in the name and avatar of an account saved before they were known. */
    suspend fun refreshProfileIfIncomplete() = withContext(Dispatchers.IO) {
        refreshAccountStatus()
    }

    /** Unified sign-in / add-account flow: isolates the new session and evicts HTTP cache before syncing. */
    suspend fun onSignedInWithToken(token: String): Unit = profileMutex.withLock {
        if (token.isBlank()) return
        cancelStatusRefresh()
        withContext(Dispatchers.Main.immediate) { playbackController.stopAndClear() }
        downloadScheduler.pause(authRepository.getActiveAccount())
        offline.clearProgress()
        authRepository.saveToken(token)
        val folder = authRepository.getActiveAccount()?.folderName ?: "default"
        withContext(Dispatchers.Main.immediate) { playbackController.resetForAccount(folder) }
        resetUserData(clearBaselineFile = false)
        offlineCollections.reload()
        loadCached()
        syncAll()
    }

    suspend fun switchAccount(uid: String) = profileMutex.withLock { switchLocked(uid) }

    private suspend fun switchLocked(uid: String) {
        cancelStatusRefresh()
        playbackController.stopAndClear()
        downloadScheduler.pause(authRepository.getActiveAccount())
        offline.clearProgress()
        if (!authRepository.switchAccount(uid)) {
            downloadScheduler.resume()
            return
        }
        // Wave queue, listening history, likes and playlists are per user
        playbackController.resetForAccount(authRepository.getActiveAccount()?.folderName ?: "default")
        resetUserData(clearBaselineFile = false)
        offlineCollections.reload()
        loadCached()
        syncAll()
    }

    /** Signs out of the active account (its cache and profile settings go too) and moves to the next saved one, if any. */
    suspend fun logoutCurrent() = profileMutex.withLock { logoutLocked() }

    private suspend fun logoutLocked() {
        cancelStatusRefresh()
        val current = authRepository.getActiveAccount()
        current?.let { downloadScheduler.discard(it) }
        offline.clearProgress()
        libraryRepository.resetForAccountChange()
        playbackController.resetForAccount(null)
        withContext(Dispatchers.IO) { cacheManager.clearUserCache(current?.folderName ?: "default") }
        current?.let { acc ->
            clearProfileData(acc.uid, acc.folderName)
            authRepository.removeAccount(acc.uid)
        }

        val next = authRepository.getActiveAccount()
        if (next != null) switchLocked(next.uid) else resetUserData(clearBaselineFile = false)
    }

    suspend fun logoutAll() = profileMutex.withLock {
        cancelStatusRefresh()
        val all = authRepository.getAllAccounts()
        all.forEach { downloadScheduler.discard(it) }
        offline.clearProgress()
        libraryRepository.resetForAccountChange()
        playbackController.resetForAccount(null)
        withContext(Dispatchers.IO) { cacheManager.clearAllUserCaches() }
        all.forEach { clearProfileData(it.uid, it.folderName) }
        authRepository.clearAllAccounts()
        resetUserData(clearBaselineFile = true)
    }

    suspend fun removeAccount(uid: String) = profileMutex.withLock {
        cancelStatusRefresh()
        val target = authRepository.getAllAccounts().firstOrNull { it.uid == uid }
        if (authRepository.getActiveAccount()?.uid == uid) {
            logoutLocked()
        } else {
            if (target != null) {
                downloadScheduler.discard(target)
                withContext(Dispatchers.IO) { cacheManager.clearUserCache(target.folderName) }
            }
            clearProfileData(uid, target?.folderName)
            authRepository.removeAccount(uid)
        }
    }

    private suspend fun clearProfileData(uid: String, folderName: String?) {
        settingsRepository.clearProfileSettings(uid)
        appEqualizer.clearProfile(uid)
        radioRepository.clearProfile(uid)
        waveTuningStore.clear(uid)
        waveHistoryStore.clear(uid)
        com.korenskoy.yandexmusic.data.history.ListeningStore.get(context).clear(uid, profileRemoved = true)
        if (!folderName.isNullOrBlank()) {
            if (folderName != uid) {
                waveTuningStore.clear(folderName)
                waveHistoryStore.clear(folderName)
            }
            searchHistoryRepository.clearProfile(folderName)
            autoDownloadBaseline.clearForFolder(folderName)
            offlineCollections.clearForFolder(folderName)
        }
    }

    /**
     * Drops the active user's cached lists and downloaded tracks (kept playlists included) no other saved
     * account has liked or kept, then reloads.
     */
    suspend fun clearMusicCache() {
        val login = libraryRepository.session() ?: return
        profileMutex.withLock {
            if (!login.current()) return
            val cleared = withContext(Dispatchers.IO) {
                val ids = try {
                    cacheManager.retainedLikes(login.folder) + libraryRepository.likedIds.value
                } catch (_: java.io.IOException) {
                    Log.w(TAG, "Cannot verify downloaded tracks")
                    return@withContext false
                }
                if (!cacheManager.clearUserCache(login.folder, preservePartHearts = true)) return@withContext false
                offline.clearMusic(login, ids)
                LocalArtProvider.clear(context)
                true
            }
            if (cleared && login.current()) reloadAfterCacheClear()
        }
    }

    private suspend fun reloadAfterCacheClear() {
        resetUserData(clearBaselineFile = true)
        playbackController.onDownloadsCleared()
        scope.launch { syncLikes() }
    }

    private suspend fun resetUserData(clearBaselineFile: Boolean) {
        cancelStatusRefresh()
        _startupPlusChecked.value = false
        _lastPlusOutcome.value = null
        // Evict OkHttp cache synchronously on IO before any sync starts for the new account.
        withContext(Dispatchers.IO) {
            runCatching { httpClient.get().cache?.evictAll() }.onFailure { Log.w(TAG, "Network cache not cleared", it) }
        }
        libraryRepository.resetForAccountChange()
        // Also closes an opened playlist: it is no longer in the list
        playlistsRepository.resetForAccountChange()
        albumsRepository.resetForAccountChange()
        artistsRepository.resetForAccountChange()
        if (clearBaselineFile) autoDownloadBaseline.clear() else autoDownloadBaseline.invalidateCache()
        // A sync of the account just left must not stand in for the new one's
        libraryJob?.cancel()
        libraryJob = null
        librarySyncedAt = null
        artistsSyncedAt = null
    }

    private companion object {
        const val TAG = "AccountSession"
        val BACKGROUND_RETRY_DELAYS_MS = longArrayOf(0L, 2_000L, 5_000L)
        const val BACKGROUND_PLUS_CHECK_MS = 15 * 60_000L
        const val ARTISTS_SYNC_INTERVAL_MS = 15 * 60_000L
    }
}

/** When the library is asked from the server again. Pure; unit-tested. */
object LibrarySyncPolicy {
    /** Again after the app comes back to the screen or the library opens, if older than this. */
    const val ON_SHOW_MS = 30_000L

    /** While the app is on the screen (a head unit never closes it): this often. */
    const val WHILE_SHOWN_MS = 3 * 60_000L

    fun due(lastSyncAt: Long?, now: Long, maxAgeMs: Long): Boolean = lastSyncAt == null || now - lastSyncAt >= maxAgeMs
}
