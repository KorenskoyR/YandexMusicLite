package com.korenskoy.yandexmusic.presentation.update

import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.drop
import com.korenskoy.yandexmusic.data.updater.UpdateCheckWorker
import com.korenskoy.yandexmusic.data.updater.UpdateSchedule
import com.korenskoy.yandexmusic.data.updater.InstallGate
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import androidx.core.content.edit
import com.korenskoy.yandexmusic.data.player.PlaybackController
import com.korenskoy.yandexmusic.data.updater.InstallState
import com.korenskoy.yandexmusic.data.updater.SessionInstaller
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import com.korenskoy.yandexmusic.R
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.korenskoy.yandexmusic.data.updater.ApkInstallPreCheck
import com.korenskoy.yandexmusic.data.updater.GitHubUpdateManager
import com.korenskoy.yandexmusic.data.updater.UpdateCheckResult
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** In-app updates from GitHub releases: check, download (with the SHA-256 check) and install. */
@HiltViewModel
class UpdateViewModel @Inject constructor(
    private val updateManager: GitHubUpdateManager,
    private val settingsRepository: SettingsRepository,
    @param:ApplicationContext private val context: Context,
    private val installer: SessionInstaller,
    private val playbackController: PlaybackController,
    private val networkMonitor: com.korenskoy.yandexmusic.data.network.NetworkMonitor
) : ViewModel() {

    /** What Android's installer said about the update being installed; null while nothing is installed. */
    val installState: StateFlow<InstallState?> = installer.state

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** An earlier try at installing this very version did not finish: the file is offered at once. */
    fun failedBefore(versionName: String): Boolean = prefs.getString(FAILED_VERSION, null) == versionName

    private var watchdog: Job? = null

    private val _checkResult = MutableStateFlow<UpdateCheckResult?>(null)
    val checkResult: StateFlow<UpdateCheckResult?> = _checkResult.asStateFlow()

    private val _downloadProgress = MutableStateFlow(-1f)
    /** -1 idle, 0..1 downloading, 2 downloaded and ready to install. */
    val downloadProgress: StateFlow<Float> = _downloadProgress.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    private val _isSignatureMismatch = MutableStateFlow(false)
    val isSignatureMismatch: StateFlow<Boolean> = _isSignatureMismatch.asStateFlow()

    private val _hasInstallPermission = MutableStateFlow(updateManager.canRequestPackageInstalls())
    val hasInstallPermission: StateFlow<Boolean> = _hasInstallPermission.asStateFlow()

    private val _permissionSettingsFailed = MutableStateFlow(false)
    val permissionSettingsFailed: StateFlow<Boolean> = _permissionSettingsFailed.asStateFlow()

    private var downloadedApkFile: File? = null
    private var pendingExpectedSha256: String? = null
    private var checkJob: Job? = null
    private var installJob: Job? = null
    private var handoffJob: Job? = null
    private val manual = ManualApkHandoff(updateManager, installer)
    internal val manualPending = manual.pending
    private val _checkedApk = MutableStateFlow<ApkInstallPreCheck.Compatible?>(null)
    internal val checkedApk = _checkedApk.asStateFlow()
    private var resumed = false
    private var awaitingPermission = false
    private val hasUpdateInFlight: Boolean
        get() = _downloadProgress.value in 0f..2f || installer.busy || manualPending.value
    private val restoring = viewModelScope.launch(Dispatchers.IO) {
        if (!installer.busy) {
            installer.abandonLeftovers()
            restorePendingPermissionApkOrClean()
        }
    }

    init {
        // Silent check on launch, after a delay for network readiness
        viewModelScope.launch {
            delay(5000L)
            if (settingsRepository.autoCheckUpdates.first() && UpdateSchedule.dueNow(context)) {
                checkForUpdates(silent = true)
            }
        }
        // Surface updates discovered by UpdateCheckWorker while the app is open.
        updateManager.foundUpdate
            .filterNotNull()
            .onEach { available -> handleBackgroundUpdate(available) }
            .launchIn(viewModelScope)
        // A check that failed (no network at that second: in a car it comes later) is made again once the network is
        // back; collectLatest cancels the settle wait when connectivity drops again.
        viewModelScope.launch {
            networkMonitor.isConnectedFlow
                .drop(1)
                .distinctUntilChanged()
                .collectLatest { connected ->
                    if (connected && settingsRepository.autoCheckUpdates.first() && UpdateSchedule.lastFailed(context)) {
                        delay(NETWORK_SETTLE_MS)
                        checkForUpdates(silent = true)
                    }
                }
        }
        settingsRepository.autoCheckUpdates
            .distinctUntilChanged()
            .onEach { enabled ->
                if (enabled) UpdateCheckWorker.plan(context) else UpdateCheckWorker.cancel(context)
            }
            .launchIn(viewModelScope)
        // A refused install is remembered too: next time the file is offered at once
        installer.state.onEach { state ->
            val version = (_checkResult.value as? UpdateCheckResult.UpdateAvailable)?.versionName
            when (state) {
                is InstallState.Confirming -> startWatchdog(CONFIRMING_TIMEOUT_MS)
                is InstallState.Failed -> {
                    watchdog?.cancel()
                    if (version != null) prefs.edit { putString(FAILED_VERSION, version) }
                }
                is InstallState.NoAnswer, null -> watchdog?.cancel()
                is InstallState.Started -> startWatchdog(CONFIRM_GRACE_MS + NO_ANSWER_MS)
            }
        }.launchIn(viewModelScope)
    }

    private suspend fun handleBackgroundUpdate(available: UpdateCheckResult.UpdateAvailable) {
        restoring.join()
        if (hasUpdateInFlight) return
        val skipped = settingsRepository.skippedUpdateVersion.first()
        if (hasUpdateInFlight) return
        updateManager.consumeFoundUpdate()
        if (skipped != available.versionName) {
            _checkResult.value = available
            _statusMessage.value = null
        }
    }

    private suspend fun restorePendingPermissionApkOrClean() {
        val pendingPerm = prefs.getBoolean(KEY_AWAITING_PERMISSION, false)
        val pendingVersion = prefs.getString(KEY_PENDING_VERSION, null)
        val apk = File(File(context.cacheDir, "updates"), GitHubUpdateManager.APK_NAME)
        val hasPendingApk = pendingPerm && !pendingVersion.isNullOrBlank()
        if (hasPendingApk && apk.isFile && apk.length() > 0L) {
            val pendingSha = prefs.getString(KEY_PENDING_SHA256, null)
            val pendingUrl = prefs.getString(KEY_PENDING_URL, "").orEmpty()
            updateManager.cleanupUpdateFiles(preserveApk = true)
            withContext(Dispatchers.Main.immediate) {
                downloadedApkFile = apk
                pendingExpectedSha256 = pendingSha
                awaitingPermission = true
                _downloadProgress.value = 2f
                if ((_checkResult.value as? UpdateCheckResult.UpdateAvailable)?.versionName != pendingVersion) {
                    _checkResult.value = UpdateCheckResult.UpdateAvailable(
                        versionName = pendingVersion,
                        title = "Yandex Music Lite v$pendingVersion",
                        changelog = context.getString(R.string.update_notes_default),
                        apkDownloadUrl = pendingUrl,
                        apkSizeBytes = apk.length(),
                        apkSha256 = pendingSha
                    )
                }
                if (resumed) resumeAfterPermission()
            }
            return
        }
        clearAwaitingPermission()
        updateManager.cleanupUpdateFiles()
    }

    /** Called when the user taps the background update notification: bypasses the 6h schedule. */
    fun openFromNotification() {
        if (hasUpdateInFlight) return
        val pending = updateManager.consumeFoundUpdate()
        if (pending != null) {
            _checkResult.value = pending
            _statusMessage.value = null
            return
        }
        checkForUpdates(silent = false)
    }

    fun checkForUpdates(silent: Boolean = false) {
        if (hasUpdateInFlight || (silent && checkJob?.isActive == true)) return
        checkJob?.cancel()
        checkJob = viewModelScope.launch {
            restoring.join()
            if (hasUpdateInFlight) return@launch
            if (!UpdatePolicy.allowAutoCheck(settingsRepository.autoCheckUpdates.first(), silent)) return@launch
            if (!silent) {
                _statusMessage.value = context.getString(R.string.update_status_checking)
            }
            val result = updateManager.checkForUpdates()
            UpdateSchedule.remember(context, ok = result !is UpdateCheckResult.Error)
            val skipped = settingsRepository.skippedUpdateVersion.first()
            if (hasUpdateInFlight) return@launch
            val available = result as? UpdateCheckResult.UpdateAvailable
            val status = UpdatePolicy.statusAfterCheck(
                available = available?.versionName,
                upToDate = result is UpdateCheckResult.UpToDate,
                error = (result as? UpdateCheckResult.Error)?.message,
                skipped = skipped,
                silent = silent
            )
            // The launch check keeps quiet about a skipped version; Settings say it is there
            if (status !is UpdatePolicy.Status.Skipped && (!silent || available != null)) _checkResult.value = result
            when (status) {
                UpdatePolicy.Status.Keep -> Unit
                UpdatePolicy.Status.Clear -> _statusMessage.value = null
                UpdatePolicy.Status.Latest -> _statusMessage.value = context.getString(R.string.update_status_latest)
                is UpdatePolicy.Status.Skipped -> _statusMessage.value = context.getString(R.string.update_status_skipped, status.version)
                is UpdatePolicy.Status.Failed -> _statusMessage.value =
                    // "Нет связи" already says it could not check
                    status.reason.takeIf { it == context.getString(R.string.update_err_network) }
                        ?: context.getString(R.string.update_status_check_failed, status.reason)
            }
        }
    }

    private var downloadJob: Job? = null

    fun startDownload(apkUrl: String) {
        if (hasUpdateInFlight || downloadJob?.isActive == true) return
        checkJob?.cancel()
        downloadJob = viewModelScope.launch {
            restoring.join()
            if (hasUpdateInFlight) return@launch
            val release = _checkResult.value as? UpdateCheckResult.UpdateAvailable ?: return@launch
            if (release.apkDownloadUrl != apkUrl) return@launch
            _downloadProgress.value = 0f
            _checkedApk.value = null
            _statusMessage.value = null
            _isSignatureMismatch.value = false
            val expectedSha256 = release.apkSha256
            val result = updateManager.downloadApk(apkUrl, expectedSha256) { progress ->
                _downloadProgress.value = progress
            }
            result.onSuccess { file ->
                downloadedApkFile = file
                pendingExpectedSha256 = expectedSha256
                _downloadProgress.value = 2f
                installDownloaded()
            }.onFailure { err ->
                _downloadProgress.value = -1f
                _statusMessage.value = context.getString(R.string.update_status_download_failed, err.localizedMessage.orEmpty())
            }
        }
    }

    fun installDownloaded(forceSystemInstall: Boolean = false) {
        val file = downloadedApkFile ?: return
        // One update, one install: a second press or event while one is under way starts nothing
        if (installer.busy || manualPending.value || installJob?.isActive == true) return
        val expectedSha256 = pendingExpectedSha256
        _checkedApk.value = null

        installJob = viewModelScope.launch {
            // A broken, foreign or older package is never installed; forceSystemInstall only lets the
            // system installer handle a signing-key change (it will ask the user to reinstall).
            val preCheck = withContext(Dispatchers.IO) {
                updateManager.checkApkCompatibility(file, expectedSha256)
            }
            if (preCheck is ApkInstallPreCheck.CorruptedApk) {
                _statusMessage.value = context.getString(R.string.update_status_package_failed, preCheck.reason)
                return@launch
            }
            if (preCheck is ApkInstallPreCheck.SignatureMismatch && (!forceSystemInstall || !_isSignatureMismatch.value)) {
                _isSignatureMismatch.value = true
                _statusMessage.value = context.getString(R.string.update_status_reinstall)
                return@launch
            }
            if (preCheck is ApkInstallPreCheck.SignatureMismatch) {
                updateManager.installApk(file).onFailure { err -> _statusMessage.value = err.localizedMessage }
                return@launch
            }
            if (preCheck !is ApkInstallPreCheck.Compatible) return@launch
            _isSignatureMismatch.value = false
            if (!updateManager.canRequestPackageInstalls()) {
                openInstallPermissionSettings()
                if (!_permissionSettingsFailed.value) {
                    _statusMessage.value = context.getString(R.string.update_err_allow_install)
                }
                return@launch
            }
            // Nothing playing holds the app while Android replaces it (a head unit's media source may restart it)
            playbackController.pause()
            playbackController.persistNow()
            _statusMessage.value = null
            installer.install(file).onFailure {
                // A unit that refuses sessions: the system installer the old way.
                updateManager.installApk(file).onFailure { err -> _statusMessage.value = err.localizedMessage }
            }
            _checkedApk.value = preCheck
        }
    }

    internal fun openApk(launchChooser: (Intent) -> Unit) {
        val checked = checkedApk.value ?: return
        if (!resumed || awaitingPermission) return
        if (manualPending.value || installJob?.isActive == true) return
        handoffJob = viewModelScope.launch {
            _statusMessage.value = null
            val error = manual.open(checked, launchChooser)
            if (error == R.string.update_manual_permission) _hasInstallPermission.value = updateManager.canRequestPackageInstalls()
            if (error == R.string.update_manual_changed) {
                _checkedApk.value = null
                if (!installer.busy) {
                    downloadedApkFile = null
                    pendingExpectedSha256 = null
                    _downloadProgress.value = -1f
                }
            }
            if (error != null) _statusMessage.value = context.getString(error)
        }
    }

    internal fun onChooserReturned() = manual.returned()

    internal fun onAppPaused() {
        resumed = false
        // Do not open a chooser behind an incoming confirmation or after leaving our window.
        handoffJob?.cancel()
    }

    /**
     * The app is back on the screen after the system's "install?" window: if it was confirmed, the install runs now,
     * and [NO_ANSWER_MS] later without an answer it has hung (the app is replaced on success, so no answer means
     * it did not finish).
     */
    fun onAppResumed() {
        resumed = true
        _hasInstallPermission.value = updateManager.canRequestPackageInstalls()
        if (_hasInstallPermission.value) _permissionSettingsFailed.value = false
        installer.flushPendingConfirmation()
        if (installer.state.value == InstallState.Confirming) startWatchdog(NO_ANSWER_MS)
        // Open for long (a head unit's app runs for days): looked for again, quietly, every few hours
        if (!hasUpdateInFlight && UpdateSchedule.dueNow(context)) {
            viewModelScope.launch {
                if (settingsRepository.autoCheckUpdates.first()) checkForUpdates(silent = true)
            }
        }
        resumeAfterPermission()
    }

    private fun resumeAfterPermission() {
        // Only our permission request can authorize an automatic continuation. A chooser result never does.
        if (InstallGate.installOnReturn(awaitingPermission, _downloadProgress.value >= 2f, _hasInstallPermission.value, installer.busy || manualPending.value)) {
            clearAwaitingPermission()
            installDownloaded()
        }
    }

    private fun startWatchdog(timeoutMs: Long = NO_ANSWER_MS) {
        watchdog?.cancel()
        val attempt = installer.attempt()
        val version = (_checkResult.value as? UpdateCheckResult.UpdateAvailable)?.versionName
        watchdog = viewModelScope.launch {
            delay(timeoutMs)
            while (installer.attempt() == attempt && installer.busy) {
                if (!manualPending.value) installer.noAnswer()
                if (installer.attempt() == attempt) delay(NO_ANSWER_MS)
            }
            if (installer.state.value == InstallState.NoAnswer && version != null) prefs.edit { putString(FAILED_VERSION, version) }
        }
    }

    /** «Ещё раз» after a failed install. */
    fun retryInstall() {
        if (installer.busy || manualPending.value || installJob?.isActive == true) return
        watchdog?.cancel()
        installer.reset()
        installDownloaded()
    }

    /** «Сохранить файл»: into «Загрузки» (Android 10+), else the share window (a file manager, «Сохранить»). */
    fun saveDownloadedApk() {
        val file = downloadedApkFile ?: return
        val version = (_checkResult.value as? UpdateCheckResult.UpdateAvailable)?.versionName ?: return
        viewModelScope.launch {
            val saved = installer.saveToDownloads(file, version)
            if (saved != null) {
                _statusMessage.value = context.getString(R.string.update_saved, SessionInstaller.fileNameFor(version))
            } else {
                updateManager.shareOrSaveApk(file)
            }
        }
    }

    fun shareOrSaveDownloadedApk() {
        downloadedApkFile?.let { updateManager.shareOrSaveApk(it) }
    }

    val canRequestPackageInstalls: Boolean
        get() = updateManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings() {
        if (manualPending.value) return
        if (installer.busy) {
            // Permission may have been revoked during confirmation. Returning must not restart that session.
            if (!updateManager.openInstallPermissionSettings()) _statusMessage.value = context.getString(R.string.update_err_settings_unavailable)
            return
        }
        awaitingPermission = true
        val available = _checkResult.value as? UpdateCheckResult.UpdateAvailable
        prefs.edit {
            putBoolean(KEY_AWAITING_PERMISSION, true)
            if (available != null) {
                putString(KEY_PENDING_VERSION, available.versionName)
                putString(KEY_PENDING_SHA256, available.apkSha256)
                putString(KEY_PENDING_URL, available.apkDownloadUrl)
            }
        }
        val opened = updateManager.openInstallPermissionSettings()
        if (!opened) {
            clearAwaitingPermission()
            _permissionSettingsFailed.value = true
            _statusMessage.value = context.getString(R.string.update_err_settings_unavailable)
        } else {
            _permissionSettingsFailed.value = false
        }
    }

    private fun clearAwaitingPermission() {
        awaitingPermission = false
        prefs.edit {
            remove(KEY_AWAITING_PERMISSION)
            remove(KEY_PENDING_VERSION)
            remove(KEY_PENDING_SHA256)
            remove(KEY_PENDING_URL)
        }
    }

    fun copyDownloadLink() {
        val update = _checkResult.value as? UpdateCheckResult.UpdateAvailable ?: return
        val link = update.apkDownloadUrl.ifBlank { "https://github.com/KorenskoyR/YandexMusicLite/releases/latest" }
        runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("Update URL", link))
            _statusMessage.value = context.getString(R.string.update_link_copied)
        }
    }

    /** "Пропустить эту версию": no more offers of it at launch; a newer version is offered again. */
    fun skip() {
        val version = (_checkResult.value as? UpdateCheckResult.UpdateAvailable)?.versionName ?: return
        viewModelScope.launch { settingsRepository.setSkippedUpdateVersion(version) }
        dismiss()
        _statusMessage.value = context.getString(R.string.update_status_skipped, version)
    }

    fun dismiss() {
        // Closing the window stops a download in flight: it used to run on to the end unseen
        clearAwaitingPermission()
        if (!installer.busy) watchdog?.cancel()
        checkJob?.cancel()
        handoffJob?.cancel()
        installJob?.cancel()
        installJob = null
        installer.dismissOffer()
        _checkedApk.value = null
        downloadedApkFile = null
        pendingExpectedSha256 = null
        downloadJob?.cancel()
        downloadJob = null
        _checkResult.value = null
        _downloadProgress.value = -1f
        _statusMessage.value = null
        _isSignatureMismatch.value = false
    }

    private companion object {
        const val PREFS = "update_install"
        const val KEY_AWAITING_PERMISSION = "awaiting_permission"
        const val KEY_PENDING_VERSION = "pending_version"
        const val KEY_PENDING_SHA256 = "pending_sha256"
        const val KEY_PENDING_URL = "pending_url"

        /** The network that came back is given this long before the check goes out. */
        private const val NETWORK_SETTLE_MS = 10_000L
        const val FAILED_VERSION = "failed_version"

        /** Without a confirmation window within this, the installer is working on its own. */
        const val CONFIRM_GRACE_MS = 5_000L

        /** An install that has not finished this long after it was confirmed has hung. */
        const val NO_ANSWER_MS = 120_000L

        /** Upper bound while the confirmation dialog is open before releasing the busy session. */
        const val CONFIRMING_TIMEOUT_MS = 5 * 60_000L
    }
}
