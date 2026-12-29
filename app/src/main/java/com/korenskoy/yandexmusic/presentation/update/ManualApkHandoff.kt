package com.korenskoy.yandexmusic.presentation.update

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.annotation.StringRes
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.updater.ApkInstallPreCheck
import com.korenskoy.yandexmusic.data.updater.GitHubUpdateManager
import com.korenskoy.yandexmusic.data.updater.SessionInstaller
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** One user request, from rechecking the file until Android returns the chooser result. */
internal class ManualApkHandoff(
    private val manager: GitHubUpdateManager,
    private val installer: SessionInstaller
) {
    private val _pending = MutableStateFlow(installer.manualOpen)
    val pending = _pending.asStateFlow()
    private var launched = installer.manualOpen

    /** A null return means no error to display. The chooser never grants write or persistable access. */
    @StringRes
    suspend fun open(checked: ApkInstallPreCheck.Compatible, launch: (Intent) -> Unit): Int? {
        if (!_pending.compareAndSet(false, true)) return null
        var reserved = false
        val attempt = installer.attempt()
        try {
            if (!manager.canRequestPackageInstalls()) return R.string.update_manual_permission
            val current = withContext(Dispatchers.IO) {
                manager.checkApkCompatibility(checked.file, checked.publishedSha256)
            }
            if (current != checked) return R.string.update_manual_changed
            // Check the handler before withdrawing a stalled confirmation. Never displace a newer result.
            val chooser = manager.installChooser(checked) ?: return R.string.update_manual_missing
            if (!manager.canRequestPackageInstalls()) return R.string.update_manual_permission
            reserved = installer.reserveManualInstall(attempt)
            if (!reserved) return if (installer.attempt() == attempt) R.string.update_manual_active else null
            if (!manager.canRequestPackageInstalls()) return R.string.update_manual_permission
            try {
                launch(chooser)
            } catch (_: IllegalStateException) {
                // ActivityResultRegistry may have detached during a configuration change.
                return R.string.update_manual_missing
            }
            launched = true
            return null
        } catch (_: ActivityNotFoundException) {
            return R.string.update_manual_missing
        } catch (_: SecurityException) {
            return R.string.update_manual_permission
        } catch (_: IllegalArgumentException) {
            return R.string.update_manual_missing
        } finally {
            if (!launched) {
                if (reserved) installer.manualInstallReturned()
                _pending.value = false
            }
        }
    }

    /** Ordinary resume and permission callbacks do not complete a chooser request. */
    fun returned() {
        if (!launched) return
        installer.manualInstallReturned()
        launched = false
        _pending.value = false
    }
}
