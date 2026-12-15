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
        currentVersionCode: Int
    ): Boolean {
        val previousVersion = prefs.getInt(KEY_VERSION_CODE, -1)
        if (previousVersion == currentVersionCode) return false

        var removedEntries = 0
        for (dir in cacheDirs) {
            if (!dir.exists() || !dir.isDirectory) continue
            val children = dir.listFiles().orEmpty()
            for (child in children) {
                if (runCatching { child.deleteRecursively() }.getOrDefault(false)) {
                    removedEntries++
                }
            }
        }
        prefs.edit { putInt(KEY_VERSION_CODE, currentVersionCode) }
        runCatching {
            Log.i(TAG, "Cleared app cache on version change $previousVersion -> $currentVersionCode (entries=$removedEntries)")
        }
        return true
    }
}
