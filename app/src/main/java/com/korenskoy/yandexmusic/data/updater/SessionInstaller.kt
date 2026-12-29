package com.korenskoy.yandexmusic.data.updater

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.IntentCompat
import androidx.core.content.edit
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.player.AppPresence
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** What the system said about the update being installed. */
sealed interface InstallState {
    /** Handed to the system; the user may still be asked to confirm. */
    data object Started : InstallState

    /** The system asked the user to confirm (its own window is on the screen). */
    data object Confirming : InstallState

    /** Refused or failed, with the system's own words when it gave any. */
    data class Failed(val reason: String?) : InstallState

    /** Confirmed, but no answer came in time: the system's installer hangs (seen on a head unit). */
    data object NoAnswer : InstallState
}

/**
 * Installs the downloaded update through a session of Android's installer: the same system installer as opening the
 * file, but the app hears back — "confirm", "installed" (the app restarts) or "failed, because…". On a head unit that
 * hung on «Обновление…» for ten minutes the user now learns it did not work and gets the file to install by hand.
 */
@Singleton
class SessionInstaller @Inject constructor(@ApplicationContext private val context: Context) {

    private val _state = MutableStateFlow<InstallState?>(null)
    val state: StateFlow<InstallState?> = _state.asStateFlow()

    /** The one session of this update; -1 when none. */
    @Volatile
    private var activeSessionId = -1

    /** The sessions whose "install?" window was already opened: the system's answer repeated opens no second one. */
    private val confirmed = mutableSetOf<Int>()
    private val installMutex = Mutex()

    @Volatile
    private var pendingConfirmIntent: Intent? = null

    private var progressAtPrompt: Float? = null
    private var retiringId = -1
    private var dismissedId = -1
    @Volatile
    internal var manualOpen = false
        private set

    /** Hold the same gate while the system chooser owns the APK. */
    val busy: Boolean get() = InstallGate.busy(_state.value) || manualOpen

    internal data class Attempt(val sessionId: Int, val state: InstallState?)
    internal fun attempt() = Attempt(activeSessionId, _state.value)

    /**
     * Writes [apk] into a new session and commits it: one update, one session. While one is under way nothing new
     * is started (every return to the app used to start another, each with its own "install?" window, and several
     * installs of the same file at once hung the system's installer on «Обновление…»). Sessions left from earlier
     * tries are closed first. A failure here (some units refuse sessions) is returned.
     */
    suspend fun install(apk: File): Result<Unit> = withContext(Dispatchers.IO) {
        installMutex.withLock {
            if (busy) {
                Log.i(TAG, "An install is under way: no second session")
                return@withLock Result.success(Unit)
            }
            val installer = context.packageManager.packageInstaller
            abandonLeftovers()
            if (!sessionsCleared()) {
                _state.value = InstallState.Failed(context.getString(R.string.update_manual_active))
                return@withLock Result.success(Unit)
            }
            var sessionId = -1
            var submitted = false
            try {
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(context.packageName)
                    setSize(apk.length())
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) setInstallReason(android.content.pm.PackageManager.INSTALL_REASON_USER)
                }
                sessionId = installer.createSession(params)
                installer.openSession(sessionId).use { session ->
                    session.openWrite(APK_NAME, 0, apk.length()).use { out ->
                        apk.inputStream().use { it.copyTo(out) }
                        session.fsync(out)
                    }
                    coroutineContext.ensureActive()
                    val callback = Intent(context, UpdateInstallReceiver::class.java).setAction(ACTION_STATUS)
                        .putExtra(EXTRA_ATTEMPT_ID, sessionId)
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
                    val sender = PendingIntent.getBroadcast(context, sessionId, callback, flags).intentSender
                    activeSessionId = sessionId
                    pendingConfirmIntent = null
                    progressAtPrompt = null
                    dismissedId = -1
                    _state.value = InstallState.Started
                    context.getSharedPreferences(INSTALL_PREFS, Context.MODE_PRIVATE).edit(commit = true) {
                        putLong(KEY_OUR_INSTALL_AT_MS, System.currentTimeMillis())
                    }
                    coroutineContext.ensureActive()
                    session.commit(sender)
                    submitted = true
                }
                Result.success(Unit)
            } catch (e: CancellationException) {
                if (!submitted) failSession(installer, sessionId)
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                Log.w(TAG, "Install session failed", e)
                // An exception closing a submitted session is not permission to start a second installer.
                if (submitted) return@withLock Result.success(Unit)
                failSession(installer, sessionId)
                if (sessionId >= 0 && !sessionsCleared(sessionId)) {
                    _state.value = InstallState.Failed(context.getString(R.string.update_manual_active))
                    return@withLock Result.success(Unit)
                }
                Result.failure(e)
            }
        }
    }

    private fun failSession(installer: PackageInstaller, sessionId: Int) {
        finish(null)
        abandon(installer, sessionId)
    }

    private fun abandon(installer: PackageInstaller, sessionId: Int) {
        if (sessionId < 0) return
        try {
            installer.abandonSession(sessionId)
        } catch (e: SecurityException) {
            Log.w(TAG, "Could not abandon session $sessionId", e)
        }
    }

    private fun waitingForUser(info: PackageInstaller.SessionInfo): Boolean =
        !info.isActive && (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || info.isCommitted)

    /**
     * A recent Android can report inactive between closing the write handle and validating the commit.
     * With no callback, require a committed session and two consecutive stable idle samples. A session
     * disappearing during this check may just have completed: leave that result to the receiver.
     */
    private suspend fun waitingSettled(id: Int): Boolean = withContext(Dispatchers.IO) {
        val installer = context.packageManager.packageInstaller
        var lastIdleProgress: Float? = null
        repeat(RELEASE_POLLS) { poll ->
            val info = runCatching { installer.getSessionInfo(id) }
                .getOrElse { return@withContext false } ?: return@withContext poll == 0
            val idleProgress = info.progress.takeIf { waitingForUser(info) }
            if (idleProgress != null && idleProgress == lastIdleProgress) return@withContext true
            lastIdleProgress = idleProgress
            delay(RELEASE_POLL_MS)
        }
        false
    }

    /** Android 9 may leave isActive false after a confirmation even as internal progress advances. */
    private fun retireIdleSession(id: Int): Boolean = runCatching {
        val installer = context.packageManager.packageInstaller
        val info = installer.getSessionInfo(id) ?: return@runCatching true
        val moved = progressAtPrompt?.let { info.progress > it } ?: (_state.value == InstallState.Confirming)
        if (!waitingForUser(info) || moved) {
            Log.i(TAG, "Keeping session $id active=${info.isActive} progress=${info.progress} prompt=$progressAtPrompt")
            return@runCatching false
        }
        installer.abandonSession(id)
        true
    }.onFailure { Log.w(TAG, "Cannot verify or retire session $id", it) }.getOrDefault(false)

    /** Abandon may be asynchronous or ignored by Android once installation has actually begun. */
    private suspend fun sessionsCleared(previousId: Int = -1): Boolean = withContext(Dispatchers.IO) {
        val installer = context.packageManager.packageInstaller
        repeat(RELEASE_POLLS) {
            val cleared = runCatching {
                val sessions = installer.mySessions
                val previous = if (previousId < 0) null else installer.getSessionInfo(previousId)
                sessions.isEmpty() && previous == null
            }.getOrElse {
                Log.w(TAG, "Cannot verify installer session removal", it)
                return@withContext false
            }
            if (cleared) return@withContext true
            delay(RELEASE_POLL_MS)
        }
        false
    }

    /** Called on the main thread, like the status receiver. Never replace a different or advancing attempt. */
    internal suspend fun reserveManualInstall(expected: Attempt): Boolean = installMutex.withLock {
        if (manualOpen || attempt() != expected || pendingConfirmIntent != null) return@withLock false
        val id = expected.sessionId
        if (id >= 0) {
            if (expected.state == InstallState.Started && !waitingSettled(id)) return@withLock false
            if (attempt() != expected || !retireIdleSession(id)) return@withLock false
        }
        retiringId = id
        try {
            if (!sessionsCleared(id) || attempt() != expected) return@withLock false
            manualOpen = true
            finish(null)
            true
        } finally {
            retiringId = -1
        }
    }

    internal fun manualInstallReturned() {
        manualOpen = false
    }

    /** Closing our window must not cancel an active update or surface a late confirmation over another screen. */
    internal fun dismissOffer() {
        if (activeSessionId >= 0) {
            dismissedId = activeSessionId
            pendingConfirmIntent = null
        } else if (!manualOpen) {
            finish(null)
        }
    }

    /** Never treat a slow but progressing installation as a missing response. */
    fun noAnswer() {
        val id = activeSessionId
        if (id >= 0 && retiringId != id && retireIdleSession(id)) finish(InstallState.NoAnswer)
    }

    private fun finish(result: InstallState?) {
        activeSessionId = -1
        pendingConfirmIntent = null
        progressAtPrompt = null
        _state.value = result
    }

    fun reset() {
        val id = activeSessionId
        finish(null)
        if (id >= 0) abandon(context.packageManager.packageInstaller, id)
    }

    /** Opens a confirmation dialog that arrived while the app was in the background (avoids BAL denial on Android 10+). */
    fun flushPendingConfirmation() {
        if (AppPresence.visibleActivities <= 0) return
        val pending = pendingConfirmIntent ?: return
        pendingConfirmIntent = null
        if (activeSessionId >= 0 && _state.value == InstallState.Confirming) {
            launchConfirmation(pending)
        }
    }

    private fun launchConfirmation(confirm: Intent) {
        try {
            context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: android.content.ActivityNotFoundException) {
            Log.w(TAG, "No confirmation window", e)
            failConfirmation()
        } catch (e: SecurityException) {
            Log.w(TAG, "Confirmation window refused", e)
            failConfirmation()
        }
    }

    private fun failConfirmation() {
        val id = activeSessionId
        activeSessionId = -1
        pendingConfirmIntent = null
        _state.value = InstallState.Failed(null)
        if (id >= 0) abandon(context.packageManager.packageInstaller, id)
    }

    /** Sessions of this app left from earlier tries or runs: closed, so no old "install?" window comes back. */
    fun abandonLeftovers() {
        val installer = context.packageManager.packageInstaller
        runCatching { installer.mySessions }.getOrDefault(emptyList())
            .filter { it.sessionId != activeSessionId && !it.isActive }
            .filterNot { Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && it.isSealed && !it.isCommitted }
            .forEach { abandon(installer, it.sessionId) }
    }

    internal fun onStatus(intent: Intent) {
        // Some firmwares omit EXTRA_SESSION_ID. The explicit PendingIntent carries our own id as well.
        val senderId = intent.getIntExtra(EXTRA_ATTEMPT_ID, -1)
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1).takeIf { it >= 0 } ?: senderId
        val conflictingIds = senderId >= 0 && senderId != sessionId
        if (sessionId < 0 || conflictingIds || !InstallGate.isCurrent(sessionId, activeSessionId)) {
            Log.i(TAG, "Answer for session $sessionId, not the current $activeSessionId: ignored")
            return
        }
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                if (sessionId == retiringId || sessionId == dismissedId || !InstallGate.firstConfirmation(confirmed, sessionId)) return
                val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                if (confirm == null) {
                    failConfirmation()
                    return
                }
                progressAtPrompt = runCatching {
                    context.packageManager.packageInstaller.getSessionInfo(sessionId)?.progress
                }.getOrNull()
                _state.value = InstallState.Confirming
                if (AppPresence.visibleActivities == 0) {
                    pendingConfirmIntent = confirm
                } else {
                    launchConfirmation(confirm)
                }
            }
            // On success the app is replaced and restarts: this is rarely seen
            PackageInstaller.STATUS_SUCCESS -> finish(null)
            else -> {
                if (sessionId == retiringId && status == PackageInstaller.STATUS_FAILURE_ABORTED) return
                val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                Log.w(TAG, "Install failed: $status $message")
                finish(if (status == PackageInstaller.STATUS_FAILURE_ABORTED) null else InstallState.Failed(message))
            }
        }
    }

    /**
     * Keeps a copy of the update in «Загрузки» for installing by hand (a file manager). Android 10+ only: older
     * systems need a permission for it, there the share window is used instead.
     */
    suspend fun saveToDownloads(apk: File, versionName: String): Uri? = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return@withContext null
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileNameFor(versionName))
            put(MediaStore.Downloads.MIME_TYPE, APK_MIME)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return@withContext null
        try {
            resolver.openOutputStream(uri)?.use { out -> apk.inputStream().use { it.copyTo(out) } } ?: error("No stream for $uri")
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            uri
        } catch (e: IOException) {
            Log.w(TAG, "Could not save the update", e)
            runCatching { resolver.delete(uri, null, null) }
            null
        } catch (e: SecurityException) {
            Log.w(TAG, "No permission to save the update", e)
            runCatching { resolver.delete(uri, null, null) }
            null
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Could not open stream to save the update", e)
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    companion object {
        private const val TAG = "SessionInstaller"
        internal const val EXTRA_ATTEMPT_ID = "com.korenskoy.yandexmusic.UPDATE_ATTEMPT_ID"
        private const val RELEASE_POLLS = 20
        private const val RELEASE_POLL_MS = 50L
        private const val APK_NAME = "base.apk"
        private const val APK_MIME = "application/vnd.android.package-archive"
        const val ACTION_STATUS = "com.korenskoy.yandexmusic.UPDATE_INSTALL_STATUS"
        internal const val INSTALL_PREFS = "update_install"
        internal const val KEY_OUR_INSTALL_AT_MS = "our_install_at_ms"

        /** "YandexMusicLite-1.14.5.apk": what the user finds in «Загрузки». */
        fun fileNameFor(versionName: String): String = "YandexMusicLite-${versionName.removePrefix("v")}.apk"
    }
}

/** The installer's answers about our session. */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != SessionInstaller.ACTION_STATUS) return
        dagger.hilt.android.EntryPointAccessors.fromApplication(context.applicationContext, UpdateAccess::class.java).installer().onStatus(intent)
    }
}

/** The installer singleton for the receiver (created by the system, outside the graph). */
@dagger.hilt.EntryPoint
@dagger.hilt.InstallIn(dagger.hilt.components.SingletonComponent::class)
interface UpdateAccess {
    fun installer(): SessionInstaller
}
