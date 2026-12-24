package com.korenskoy.yandexmusic.data.updater

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import com.korenskoy.yandexmusic.BuildConfig
import java.io.File

/**
 * Clears transient cache directories once whenever the installed app [BuildConfig.VERSION_CODE] changes.
 * User downloads and state in `filesDir`, `databases`, `shared_prefs`, and `datastore` are never touched.
 */
object AppUpdateCacheCleaner {
    private const val TAG = "AppUpdateCacheCleaner"
    internal const val PREFS_NAME = "app_update_cache"
    internal const val KEY_VERSION_CODE = "last_cache_version_code"
    internal const val OBSOLETE_PREFIX = ".obsolete_"
    private const val ROAD_RESERVE_DIR = "road_reserve"

    fun clearCacheIfUpdated(
        context: Context,
        currentVersionCode: Int = BuildConfig.VERSION_CODE
    ): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val dirs = listOfNotNull(
            context.cacheDir,
            context.codeCacheDir,
            runCatching { context.externalCacheDir }.getOrNull()
        ).distinctBy { it.absolutePath }
        return clearCacheDirsIfUpdated(prefs, dirs, currentVersionCode)
    }

    internal fun clearCacheDirsIfUpdated(
        prefs: SharedPreferences,
        cacheDirs: List<File>,
        currentVersionCode: Int,
        deleteAsync: (List<File>) -> Unit = ::deleteInBackground
    ): Boolean {
        val previousVersion = prefs.getInt(KEY_VERSION_CODE, -1)
        if (previousVersion == currentVersionCode) {
            val leftovers = cacheDirs
                .filter { it.exists() && it.isDirectory }
                .flatMap { dir -> dir.listFiles { f -> f.name.startsWith(OBSOLETE_PREFIX) }.orEmpty().toList() }
            if (leftovers.isNotEmpty()) deleteAsync(leftovers)
            return false
        }

        val toDelete = mutableListOf<File>()
        var removedEntries = 0
        val stamp = System.nanoTime()
        for (dir in cacheDirs) {
            if (!dir.exists() || !dir.isDirectory) continue
            dir.listFiles().orEmpty().forEachIndexed { idx, child ->
                // RoadReserve validates its own index and trims obsolete audio. Deleting it here
                // leaves the first offline trip after every upgrade with nothing to play.
                if (child.name == ROAD_RESERVE_DIR && child.isDirectory) return@forEachIndexed
                if (child.name.startsWith(OBSOLETE_PREFIX)) {
                    toDelete += child
                    return@forEachIndexed
                }
                // O(1) rename removes stale entries from live paths immediately; recursive deletion runs off-thread.
                val renamed = File(dir, "$OBSOLETE_PREFIX${stamp}_$idx")
                if (runCatching { child.renameTo(renamed) }.getOrDefault(false)) {
                    toDelete += renamed
                    removedEntries++
                } else if (runCatching { child.deleteRecursively() }.getOrDefault(false)) {
                    removedEntries++
                }
            }
        }
        prefs.edit { putInt(KEY_VERSION_CODE, currentVersionCode) }
        if (toDelete.isNotEmpty()) deleteAsync(toDelete)
        runCatching {
            Log.i(TAG, "Cleared app cache on version change $previousVersion -> $currentVersionCode (entries=$removedEntries)")
        }
        return true
    }

    private val deleteLock = Any()

    private fun deleteInBackground(files: List<File>) {
        Thread({
            synchronized(deleteLock) {
                for (file in files) runCatching { file.deleteRecursively() }
            }
        }, "cache-cleaner").apply { isDaemon = true }.start()
    }
}
