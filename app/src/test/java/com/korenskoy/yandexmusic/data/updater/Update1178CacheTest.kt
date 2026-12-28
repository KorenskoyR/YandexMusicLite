package com.korenskoy.yandexmusic.data.updater

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.media.AudioManager
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A change of APK must affect only transient entries. All files and media controls here are shadows. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class Update1178CacheTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val versionKey = AppUpdateCacheCleaner.KEY_VERSION_CODE

    @Test
    fun replacementAndColdStartsKeepReservePlaybackStateDownloadsAndSystemVolume() {
        val prefs = preferences()
        prefs.edit().putInt(versionKey, 74).commit()
        val root = File(context.filesDir, "migration_${System.nanoTime()}").apply { mkdirs() }
        val audio = requireNotNull(context.getSystemService(AudioManager::class.java))
        val stream = AudioManager.STREAM_MUSIC
        val delete: (List<File>) -> Unit = { files -> files.forEach { it.deleteRecursively() } }
        try {
            val caches = listOf("cache", "code_cache", "external_cache").map { root.resolve(it).apply { mkdirs() } }
            val persistent = listOf(
                "cache/road_reserve/index.json", "cache/road_reserve/audio/track",
                "files/downloads/audio", "files/datastore/profiles.preferences_pb",
                "databases/library.db", "shared_prefs/player.xml"
            ).associate { relative ->
                root.resolve(relative).apply { parentFile!!.mkdirs(); writeText(relative) } to relative
            }
            val stale = caches.map { it.resolve("stale").apply { writeText("old") } }
            val muted = audio.isStreamMute(stream)
            val volume = audio.getStreamVolume(stream)
            assertTrue(AppUpdateCacheCleaner.clearCacheDirsIfUpdated(prefs, caches, 75, delete))
            stale.forEach { assertFalse(it.exists()) }
            assertEquals(75, prefs.getInt(versionKey, -1))
            val fresh = caches.map { it.resolve("fresh").apply { writeText("new") } }
            repeat(2) {
                assertFalse(AppUpdateCacheCleaner.clearCacheDirsIfUpdated(prefs, caches, 75, delete))
                persistent.forEach { (file, expected) -> assertEquals(expected, file.readText()) }
                fresh.forEach { assertEquals("new", it.readText()) }
                assertEquals(volume, audio.getStreamVolume(stream))
                assertEquals(muted, audio.isStreamMute(stream))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun versionIsDurableBeforeReturningToCodeThatWillRepopulateCaches() {
        // Simulate process death before an asynchronous preference write reaches disk.
        val disk = preferences()
        disk.edit().putInt(versionKey, 74).commit()
        val process = object : SharedPreferences by disk {
            override fun edit(): SharedPreferences.Editor {
                val delegate = disk.edit()
                return object : SharedPreferences.Editor by delegate {
                    override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
                        delegate.putInt(key, value)
                        return this
                    }

                    override fun apply() = Unit
                }
            }
        }
        val cache = File(context.cacheDir, "restart_${System.nanoTime()}").apply { mkdirs() }
        try {
            assertTrue(AppUpdateCacheCleaner.clearCacheDirsIfUpdated(process, listOf(cache), 75))
            val fresh = cache.resolve("new").apply { writeText("after-cleanup") }
            assertFalse(AppUpdateCacheCleaner.clearCacheDirsIfUpdated(disk, listOf(cache), 75))
            assertEquals("after-cleanup", fresh.readText())
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun malformedCleanupMetadataCannotPreventStartup() {
        val prefs = preferences()
        prefs.edit().putString(versionKey, "invalid").commit()
        val cache = File(context.cacheDir, "metadata_${System.nanoTime()}").apply { mkdirs() }
        try {
            val stale = cache.resolve("thumbnail").apply { writeText("previous") }
            assertTrue(AppUpdateCacheCleaner.clearCacheDirsIfUpdated(prefs, listOf(cache), 75) { entries ->
                entries.forEach { it.delete() }
            })
            assertFalse(stale.exists())
            assertFalse(AppUpdateCacheCleaner.clearCacheDirsIfUpdated(prefs, listOf(cache), 75))
        } finally {
            cache.deleteRecursively()
        }
    }

    private fun preferences(): SharedPreferences =
        context.getSharedPreferences("update_1178_${System.nanoTime()}", Context.MODE_PRIVATE)
}
