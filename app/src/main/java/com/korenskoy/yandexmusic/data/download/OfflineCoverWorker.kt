package com.korenskoy.yandexmusic.data.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.korenskoy.yandexmusic.utils.CoverSize
import com.korenskoy.yandexmusic.utils.toCoverUrl
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** Only a profile digest goes into WorkManager. The worker obtains the current list again after a restart. */
internal class OfflineCoverWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun artwork(): OfflineArtwork
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val owner = inputData.getString(OWNER) ?: return@withContext Result.success()
        if (OfflineArtworkMode.localOnly) return@withContext Result.success()
        val completed = try {
            val deps = EntryPointAccessors.fromApplication(applicationContext, Dependencies::class.java)
            stableNetwork() && deps.artwork().repair(owner) { cover ->
                if (!stableNetwork() || isStopped) throw IOException("Unmetered network unavailable")
                fetch(cover)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (completed || runAttemptCount >= 2) Result.success() else Result.retry()
    }

    private fun stableNetwork(): Boolean {
        val network = applicationContext.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = network.getNetworkCapabilities(network.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private suspend fun fetch(cover: OfflineCover): ByteArray? {
        val url = cover.template.toCoverUrl(CoverSize.Large) ?: return null
        val call = OfflineArtworkMode.repairClient.newCall(Request.Builder().url(url).build())
        return suspendCancellableCoroutine { result ->
            result.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = result.resume(null)

                override fun onResponse(call: Call, response: Response) {
                    val bytes = try {
                        response.use {
                            if (!it.isSuccessful || it.body.contentLength() > OfflineCoverStore.MAX_INPUT) return@use null
                            val source = it.body.source()
                            if (source.request(OfflineCoverStore.MAX_INPUT + 1L)) null else source.readByteArray()
                        }
                    } catch (_: IOException) {
                        null
                    }
                    result.resume(bytes)
                }
            })
        }
    }

    companion object {
        private const val OWNER = "profile"
        fun schedule(context: Context, owner: String) {
            val request = OneTimeWorkRequestBuilder<OfflineCoverWorker>()
                .setInputData(workDataOf(OWNER to owner))
                .setInitialDelay(20L, TimeUnit.SECONDS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.UNMETERED)
                        .setRequiresStorageNotLow(true)
                        .build()
                )
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("offline-covers-$owner", ExistingWorkPolicy.KEEP, request)
        }
    }
}
