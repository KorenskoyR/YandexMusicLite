package com.korenskoy.yandexmusic.data.download

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.repository.AccountSession
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * WorkManager owns the active queue. On a profile switch keep only the unfinished
 * intentions locally and issue NEW work when that profile returns. No credentials,
 * names or account ids in WorkManager. A process restart alone doesn't revoke work.
 */
internal class DownloadJobs(
    private val context: Context,
    private val auth: AuthRepository,
    private val persist: (SharedPreferences.Editor) -> Boolean = { it.commit() }
) {
    private val work get() = WorkManager.getInstance(context)
    private val prefs get() = context.getSharedPreferences("download_jobs", Context.MODE_PRIVATE)

    /** Clearing music invalidates an enqueue waiting on I/O even when the login itself did not change. */
    fun capture(): AccountSession? = synchronized(auth) {
        val account = auth.getActiveAccount() ?: return null
        val owner = scope(account.uid)
        val revision = revisions.getOrPut(owner) { Any() }
        AccountSession.capture(auth) { revisions[owner] === revision }
    }

    fun infos(task: String): Flow<List<WorkInfo>> = observe(task) { it }

    /** Reset completion history too: a previous failure in B is not a new event on switching A → B. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun <T> observe(task: String, transform: (Flow<List<WorkInfo>>) -> Flow<T>): Flow<T> =
        auth.activeAccount.map { it?.uid }.distinctUntilChanged().flatMapLatest { uid ->
            transform(if (uid == null) flowOf(emptyList()) else work.getWorkInfosForUniqueWorkFlow(name(uid, task)))
        }

    suspend fun running(login: AccountSession, task: String): Boolean = withContext(Dispatchers.IO) {
        if (!login.current()) return@withContext false
        val infos = work.getWorkInfosForUniqueWork(name(login.uid, task)).get()
        isActivelyRunningWork(infos.map { it.state })
    }

    suspend fun enqueue(login: AccountSession, task: String, policy: ExistingWorkPolicy) =
        withContext(Dispatchers.IO) {
            val owner = scope(login.uid)
            if (!UserAccount.isRealUid(login.uid)) return@withContext
            synchronized(lock) {
                if (!login.current() || prefs.contains(PAUSED + owner)) return@synchronized
                val ticket = ticket(owner) ?: return@synchronized
                schedule(owner, ticket, task, policy)
            }
        }

    private fun ticket(owner: String): String? {
        prefs.getString(owner, null)?.let { return it }
        val fresh = UUID.randomUUID().toString()
        if (persist(prefs.edit().putString(owner, fresh))) return fresh
        // A failed commit still changed the in-memory map. Never reuse that ticket.
        prefs.edit { remove(owner) }
        Log.w(TAG, "Cannot persist owner, download not scheduled")
        return null
    }

    private fun schedule(owner: String, ticket: String, task: String, policy: ExistingWorkPolicy) {
        val input = Data.Builder().putString(OWNER, owner).putString(TICKET, ticket)
        val collection = task.startsWith(COLLECTION)
        when {
            collection -> input.putString(CollectionDownloadWorker.KEY_COLLECTION, task.removePrefix(COLLECTION))
            task.startsWith(TRACK) -> input.putString(LikedTracksDownloadWorker.KEY_TRACK_ID, task.removePrefix(TRACK))
            task == UPGRADE -> input.putBoolean(LikedTracksDownloadWorker.KEY_UPGRADE, true)
            task == NEW -> input.putBoolean(LikedTracksDownloadWorker.KEY_NEW_LIKES, true)
            task != ALL -> return
        }
        val builder = if (collection) OneTimeWorkRequestBuilder<CollectionDownloadWorker>()
        else OneTimeWorkRequestBuilder<LikedTracksDownloadWorker>()
        if (task == ALL) builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        if (!collection) builder.addTag(LIKES_TAG + owner)
        val request = builder.setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(input.build()).addTag(owner).addTag(TASK_TAG + task).build()
        work.enqueueUniqueWork("$owner:$task", policy, request).result.get()
    }

    /** Old requests without both fields cannot be safely assigned after an upgrade. */
    fun claim(input: Data): AccountSession? {
        val owner = input.getString(OWNER) ?: return null
        val ticket = input.getString(TICKET) ?: return null
        val login = AccountSession.capture(auth) { prefs.getString(owner, null) == ticket } ?: return null
        return login.takeIf { scope(it.uid) == owner && it.current() }
    }

    /** Stop active jobs before changing the account that supplies the library and HTTP credentials. */
    suspend fun pause(account: UserAccount?) = withContext(Dispatchers.IO) {
        if (account == null) return@withContext
        val owner = scope(account.uid)
        synchronized(lock) {
            val tasks = work.getWorkInfosByTag(owner).get().filterNot { it.state.isFinished }
                .mapNotNull { info -> info.tags.firstOrNull { it.startsWith(TASK_TAG) }?.removePrefix(TASK_TAG) }
            val pending = prefs.getStringSet(PAUSED + owner, emptySet()).orEmpty() + tasks
            val editor = prefs.edit().remove(owner).putStringSet(PAUSED + owner, pending)
            revisions.remove(owner)
            if (!persist(editor)) Log.w(TAG, "Cannot persist paused queue, cancelling active jobs")
            work.cancelAllWorkByTag(owner).result.get()
            Unit
        }
    }

    suspend fun resume() = withContext(Dispatchers.IO) {
        val login = AccountSession.capture(auth) ?: return@withContext
        val owner = scope(login.uid)
        synchronized(lock) {
            if (!login.current()) return@synchronized
            val tasks = prefs.getStringSet(PAUSED + owner, null) ?: return@synchronized
            // A process killed between saving the pause and cancelling work can leave a stale job behind.
            if (tasks.isNotEmpty()) {
                val ticket = ticket(owner) ?: return@synchronized
                for (task in tasks) schedule(owner, ticket, task, ExistingWorkPolicy.REPLACE)
            }
            if (!persist(prefs.edit().remove(PAUSED + owner))) Log.w(TAG, "Cannot persist queue restoration")
        }
    }

    suspend fun discard(account: UserAccount) = discard(account.uid, null)

    suspend fun discard(login: AccountSession) = discard(login.uid, login)

    private suspend fun discard(uid: String, login: AccountSession?) = withContext(Dispatchers.IO) {
        val owner = scope(uid)
        synchronized(lock) {
            login?.checkCurrent()
            revisions.remove(owner)
            if (!persist(prefs.edit().remove(owner).remove(PAUSED + owner))) {
                Log.w(TAG, "Cannot persist revocation, cancelling active jobs")
            }
            work.cancelAllWorkByTag(owner).result.get()
            Unit
        }
    }

    fun cancelLikes() {
        val uid = auth.getActiveAccount()?.uid ?: return
        work.cancelAllWorkByTag(LIKES_TAG + scope(uid))
    }

    fun cancel(login: AccountSession, task: String) {
        if (login.current()) work.cancelUniqueWork(name(login.uid, task))
    }

    companion object {
        private const val TAG = "DownloadJobs"
        const val ALL = "download_liked_tracks"
        const val TRACK = "download_track_"
        const val UPGRADE = "upgrade_downloaded_quality"
        const val NEW = "download_new_likes"
        const val COLLECTION = "download_collection_"
        private const val OWNER = "download_owner"
        private const val TICKET = "download_ticket"
        private const val PAUSED = "paused:"
        private const val TASK_TAG = "task:"
        private const val LIKES_TAG = "likes:"
        private val lock = Any()
        private val revisions = ConcurrentHashMap<String, Any>()

        fun name(uid: String, task: String) = "${scope(uid)}:$task"

        private fun scope(uid: String) = MessageDigest.getInstance("SHA-256")
            .digest("downloads:$uid".toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
