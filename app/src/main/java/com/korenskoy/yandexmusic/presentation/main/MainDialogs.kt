package com.korenskoy.yandexmusic.presentation.main

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.runtime.remember
import com.korenskoy.yandexmusic.data.download.TrackOfflineState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.dto.UserPlaylistDto
import com.korenskoy.yandexmusic.data.updater.UpdateCheckResult
import com.korenskoy.yandexmusic.presentation.account.AccountManagementDialog
import com.korenskoy.yandexmusic.presentation.account.AccountViewModel
import com.korenskoy.yandexmusic.presentation.account.StartupAccountPickerDialog
import com.korenskoy.yandexmusic.presentation.catalog.CatalogViewModel
import com.korenskoy.yandexmusic.presentation.crash.CrashLogDialog
import com.korenskoy.yandexmusic.presentation.crash.CrashLogViewModel
import com.korenskoy.yandexmusic.presentation.main.components.TrackContextMenu
import com.korenskoy.yandexmusic.presentation.update.UpdateDialog
import com.korenskoy.yandexmusic.presentation.update.UpdateViewModel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive

/** What the track menu was opened for; [pickPlaylist] goes straight to the playlist picker. */
internal data class TrackMenuRequest(
    val track: TrackDetailsDto,
    val playlist: UserPlaylistDto?,
    val pickPlaylist: Boolean,
    val historyEvent: Long? = null
)

/** "⋮" on any track, or the player's "add to playlist". */
@Composable
internal fun TrackMenuHost(
    request: TrackMenuRequest,
    viewModel: MainViewModel,
    playlistsVm: PlaylistsViewModel,
    catalogVm: CatalogViewModel,
    likedTrackIds: Set<String>,
    onDismiss: () -> Unit,
    onLeavePlayer: () -> Unit,
    onShare: ((TrackDetailsDto) -> Unit)? = null
) {
    val playlists by playlistsVm.playlists.collectAsStateWithLifecycle()
    val track = request.track
    val offline by remember(track.idString) { viewModel.trackOffline(track.idString) }.collectAsStateWithLifecycle(TrackOfflineState.NONE)
    TrackContextMenu(
        track = track,
        inPlaylist = request.playlist,
        playlists = playlists,
        isLiked = track.likeKey in likedTrackIds,
        startWithPlaylists = request.pickPlaylist,
        onDismiss = onDismiss,
        onPlayNext = { viewModel.enqueueNext(track) },
        onToggleLike = { viewModel.toggleLike(track) },
        onAddTo = { playlistsVm.addTrack(it, track) },
        onCreatePlaylist = { playlistsVm.create(it, thenAdd = track) },
        onRemoveFromHistory = request.historyEvent?.let { { viewModel.removeListeningEvent(it) } },
        onRemoveFromPlaylist = { request.playlist?.let { playlistsVm.removeTrack(it, track.idString) } },
        onTrackWave = { viewModel.startTrackWave(track) },
        offline = offline.takeUnless { track.isRadio || track.isLocal },
        onDownload = { viewModel.downloadTrack(track) },
        onRemoveDownload = { viewModel.removeTrackFromDevice(track) },
        onShare = onShare?.let { share -> { share(track) } },
        onOpenArtist = track.artists.firstNotNullOfOrNull { artist -> artist.idString?.let { id -> id to artist.name.orEmpty() } }
            ?.let { (id, name) ->
                {
                    onLeavePlayer()
                    catalogVm.openArtist(id, name)
                }
            },
        onOpenAlbum = track.albums.firstOrNull()?.let { album ->
            val albumId = (album.id as? JsonPrimitive)?.content ?: return@let null
            {
                onLeavePlayer()
                catalogVm.openAlbum(albumId, album.title.orEmpty())
            }
        }
    )
}

/** The in-app update offer, while one is available. */
@Composable
internal fun UpdateHost(updateVm: UpdateViewModel) {
    val result by updateVm.checkResult.collectAsStateWithLifecycle()
    val progress by updateVm.downloadProgress.collectAsStateWithLifecycle()
    val status by updateVm.statusMessage.collectAsStateWithLifecycle()
    val mismatch by updateVm.isSignatureMismatch.collectAsStateWithLifecycle()
    val install by updateVm.installState.collectAsStateWithLifecycle()
    val hasInstallPermission by updateVm.hasInstallPermission.collectAsStateWithLifecycle()
    val permissionSettingsFailed by updateVm.permissionSettingsFailed.collectAsStateWithLifecycle()
    val checked by updateVm.checkedApk.collectAsStateWithLifecycle()
    val pending by updateVm.manualPending.collectAsStateWithLifecycle()
    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        updateVm.onChooserReturned()
    }
    // Back from the system's "install?" window: the clock for a hung install starts
    LifecycleResumeEffect(Unit) {
        updateVm.onAppResumed()
        onPauseOrDispose { updateVm.onAppPaused() }
    }
    val update = result as? UpdateCheckResult.UpdateAvailable ?: return
    UpdateDialog(
        updateInfo = update,
        downloadProgress = progress,
        statusMessage = status,
        hasInstallPermission = hasInstallPermission,
        isSignatureMismatch = mismatch,
        onRequestPermission = { updateVm.openInstallPermissionSettings() },
        onStartDownload = { updateVm.startDownload(update.apkDownloadUrl) },
        onInstall = { updateVm.installDownloaded(forceSystemInstall = mismatch) },
        onShareOrSave = { updateVm.shareOrSaveDownloadedApk() },
        onDismiss = { updateVm.dismiss() },
        onSkip = { updateVm.skip() },
        installState = install,
        failedBefore = updateVm.failedBefore(update.versionName),
        onRetry = { updateVm.retryInstall() },
        onSaveFile = { updateVm.saveDownloadedApk() },
        permissionSettingsFailed = permissionSettingsFailed,
        onCopyLink = { updateVm.copyDownloadLink() },
        checked = checked != null,
        manualPending = pending,
        onOpenApk = { updateVm.openApk { chooser.launch(it) } }
    )
}

/** Account management (from Settings) and the profile picker shown at start when there are several accounts. */
@Composable
internal fun AccountHost(
    accountVm: AccountViewModel,
    showManagement: Boolean,
    onCloseManagement: () -> Unit,
    startupPickerHandled: Boolean,
    onStartupPickerHandled: () -> Unit,
    onAddAccount: () -> Unit
) {
    val accounts by accountVm.allAccounts.collectAsStateWithLifecycle()
    val active by accountVm.activeAccount.collectAsStateWithLifecycle()
    val defaultUid by accountVm.defaultAccountUid.collectAsStateWithLifecycle()
    if (showManagement) {
        AccountManagementDialog(
            accounts = accounts,
            activeAccount = active,
            defaultAccountUid = defaultUid,
            onSetDefaultAccount = { accountVm.setDefaultAccount(it) },
            onSwitchAccount = { accountVm.switchAccount(it) },
            onRemoveAccount = { accountVm.removeAccount(it) },
            onAddNewAccount = onAddAccount,
            onLogoutCurrent = { accountVm.logoutCurrentAccount() },
            onLogoutAll = { accountVm.logoutAllAccounts() },
            onDismiss = onCloseManagement
        )
    }
    if (!startupPickerHandled && accounts.size > 1 && defaultUid == null) {
        StartupAccountPickerDialog(
            accounts = accounts,
            activeAccount = active,
            onSelectAccount = { uid, rememberAsDefault ->
                accountVm.switchAccount(uid)
                if (rememberAsDefault) accountVm.setDefaultAccount(uid)
                onStartupPickerHandled()
            },
            onAddNewAccount = {
                onStartupPickerHandled()
                onAddAccount()
            }
        )
    }
}

@Composable
internal fun CrashLogHost(crashVm: CrashLogViewModel, onDismiss: () -> Unit) {
    val reports by crashVm.reports.collectAsStateWithLifecycle()
    CrashLogDialog(reports = reports, onSend = { crashVm.send() }, onClear = { crashVm.clear() }, onDismiss = onDismiss)
}
