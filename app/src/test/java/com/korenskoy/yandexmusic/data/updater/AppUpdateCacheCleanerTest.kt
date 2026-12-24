package com.korenskoy.yandexmusic.data.updater

import android.app.Application
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AppUpdateCacheCleanerTest {

    @Test
    fun clearsCacheDirsOnlyWhenVersionCodeChangesAndPreservesFilesDir() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("test_update_cache", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        val root = File(context.filesDir, "cache_cleaner_test_${System.nanoTime()}").apply { mkdirs() }
        try {
            val cacheDir = File(root, "cache").apply { mkdirs() }
            val codeCacheDir = File(root, "code_cache").apply { mkdirs() }
            val extCacheDir = File(root, "ext_cache").apply { mkdirs() }
            val filesDir = File(root, "files").apply { mkdirs() }

            val httpCache = File(cacheDir, "http_cache/item.bin").apply { parentFile?.mkdirs(); writeText("cached") }
            val coversCache = File(cacheDir, "covers/cover.jpg").apply { parentFile?.mkdirs(); writeText("img") }
            val updatesCache = File(cacheDir, "updates/YandexMusicLite.apk").apply { parentFile?.mkdirs(); writeText("apk") }
            val reserveCache = File(cacheDir, "road_reserve/123.flac").apply { parentFile?.mkdirs(); writeText("flac") }
            val reserveIndex = File(cacheDir, "road_reserve/index.json").apply { writeText("index") }
            val lyricsCache = File(cacheDir, "lyrics/42.lrc").apply { parentFile?.mkdirs(); writeText("lrc") }
            val codeCacheFile = File(codeCacheDir, "shader.bin").apply { writeText("code") }
            val extCacheFile = File(extCacheDir, "temp.dat").apply { writeText("ext") }

            val downloadedTrack = File(filesDir, "tracks/123.flac").apply { parentFile?.mkdirs(); writeText("keep_me") }
            val playbackState = File(filesDir, "playback_state.json").apply { writeText("{}") }

            val dirs = listOf(cacheDir, codeCacheDir, extCacheDir)
            val syncDelete: (List<File>) -> Unit = { files -> files.forEach { it.deleteRecursively() } }

            // First run on new version (70) clears caches
            assertTrue(AppUpdateCacheCleaner.clearCacheDirsIfUpdated(prefs, dirs, 70, syncDelete))
            assertTrue(cacheDir.exists())
            assertTrue(codeCacheDir.exists())
            assertTrue(extCacheDir.exists())
            assertFalse(httpCache.exists())
            assertFalse(coversCache.exists())
            assertFalse(updatesCache.exists())
            assertTrue("A cold offline launch after an update still needs the road reserve", reserveCache.exists())
            assertEquals("index", reserveIndex.readText())
            assertFalse(lyricsCache.exists())
            assertFalse(codeCacheFile.exists())
            assertFalse(extCacheFile.exists())

            // User downloads and state remain intact
            assertTrue(downloadedTrack.exists())
            assertTrue(playbackState.exists())

            // Repeated launch on same version (70) keeps newly written cache
            val freshCover = File(cacheDir, "covers/new.jpg").apply { parentFile?.mkdirs(); writeText("fresh") }
            assertFalse(AppUpdateCacheCleaner.clearCacheDirsIfUpdated(prefs, dirs, 70, syncDelete))
            assertTrue(freshCover.exists())

            // Upgrade to version 71 clears cache again
            assertTrue(AppUpdateCacheCleaner.clearCacheDirsIfUpdated(prefs, dirs, 71, syncDelete))
            assertFalse(freshCover.exists())
            assertEquals("flac", reserveCache.readText())
            assertEquals("index", reserveIndex.readText())
            assertTrue(downloadedTrack.exists())
            assertTrue(playbackState.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
