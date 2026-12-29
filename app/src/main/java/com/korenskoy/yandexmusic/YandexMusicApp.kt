package com.korenskoy.yandexmusic

import android.app.ActivityManager
import android.app.Application
import android.content.ComponentCallbacks2
import android.os.Build
import android.os.StrictMode
import com.korenskoy.yandexmusic.data.crash.CrashLog
import com.korenskoy.yandexmusic.data.download.OfflineArtwork
import com.korenskoy.yandexmusic.data.download.OfflineArtworkMode
import com.korenskoy.yandexmusic.data.download.OfflineCoverInterceptor
import com.korenskoy.yandexmusic.data.player.BluetoothAutoplay
import com.korenskoy.yandexmusic.data.updater.AppUpdateCacheCleaner
import coil3.request.allowHardware
import okio.Path.Companion.toOkioPath
import coil3.request.crossfade
import coil3.memory.MemoryCache
import coil3.disk.DiskCache
import coil3.SingletonImageLoader
import coil3.PlatformContext
import coil3.ImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import com.korenskoy.yandexmusic.data.security.AppIntegrity
import androidx.work.Configuration
import com.korenskoy.yandexmusic.widget.NowPlayingWidgetUpdater
import dagger.Lazy
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class YandexMusicApp : Application(), Configuration.Provider, SingletonImageLoader.Factory {

    /**
     * WorkManager starts on demand from this configuration (its start-up initializer is removed in the
     * manifest), so it is ready whenever it is first used — whatever order the process starts in.
     */
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().build()

    // Hilt injects in super.onCreate(), including in the sign-in process. Only the player
    // process may construct the controller, open the account stores or register listeners.
    private val webSignInProcess by lazy {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && Application.getProcessName() == "$packageName:web_sign_in"
    }

    @Inject
    lateinit var widgetUpdater: Lazy<NowPlayingWidgetUpdater>

    @Inject
    internal lateinit var offlineArtwork: Lazy<OfflineArtwork>

    @Inject
    lateinit var bluetoothAutoplay: Lazy<BluetoothAutoplay>

    @Inject
    lateinit var deviceWake: Lazy<com.korenskoy.yandexmusic.data.start.DeviceWake>

    /**
     * Covers: 12–16% of the app's memory for decoded images and 150 MB on disk, so covers seen once come
     * back without the network. The loader keeps its own HTTP client: the app's one adds the account token
     * to every request, and image hosts (radio logos come from third-party sites) must never get it.
     */
    override fun newImageLoader(context: PlatformContext): ImageLoader {
        val am = context.getSystemService(ACTIVITY_SERVICE) as? ActivityManager
        val lowMemoryBudget = am == null || am.isLowRamDevice || am.memoryClass <= 256
        return ImageLoader.Builder(context)
            .components {
                add(OfflineCoverInterceptor)
                add(OkHttpNetworkFetcherFactory(callFactory = OfflineArtworkMode::imageClient))
            }
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(context, if (lowMemoryBudget) 0.12 else 0.16)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("covers").toOkioPath())
                    .maxSizeBytes(150L * 1024 * 1024)
                    .build()
            }
            .crossfade(COVER_CROSSFADE_MS)
            // Plain bitmaps, never "hardware" ones: head units that draw their window without the GPU (Android 9
            // on Allwinner with a Mali-400) crash on a hardware bitmap ("Software rendering doesn't support
            // hardware bitmaps"). On Android 8+ the pixels sit in native memory either way.
            .allowHardware(false)
            .build()
    }

    override fun onCreate() {
        if (webSignInProcess) {
            super.onCreate()
            return
        }
        // Clear transient caches once after an app update before any disk cache or StrictMode is opened
        AppUpdateCacheCleaner.clearCacheIfUpdated(this)
        // Before anything else, so a crash during start-up is recorded too
        CrashLog.install(this)
        // The debug build tells of disk and network work on the main thread and of leaks in its log ("StrictMode"):
        // a run of the tests shows where the app could stutter or freeze (the 1.14.5 crash was such a call)
        if (BuildConfig.DEBUG) {
            StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().detectDiskReads().detectDiskWrites().detectNetwork().detectCustomSlowCalls().penaltyLog().build())
            StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder().detectLeakedClosableObjects().detectLeakedSqlLiteObjects().detectActivityLeaks().penaltyLog().build())
        }
        android.os.Trace.beginSection("YML.inject")
        try {
            super.onCreate()
        } finally {
            android.os.Trace.endSection()
        }
        AppIntegrity.probeBoot(this)
        android.os.Trace.beginSection("YML.services")
        try {
            offlineArtwork.get().start()
            widgetUpdater.get().start()
            bluetoothAutoplay.get().start()
            deviceWake.get().start()
        } finally {
            android.os.Trace.endSection()
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!webSignInProcess && ::widgetUpdater.isInitialized) {
            widgetUpdater.get().onConfigurationChanged(newConfig.uiMode)
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        ) {
            clearTransientImageCaches()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        clearTransientImageCaches()
    }

    private fun clearTransientImageCaches() {
        if (webSignInProcess) return
        runCatching { SingletonImageLoader.get(this).memoryCache?.clear() }
        runCatching { com.korenskoy.yandexmusic.widget.WidgetArtCache.clear() }
        runCatching { com.korenskoy.yandexmusic.widget.WidgetProgressStrips.clear() }
        runCatching { com.korenskoy.yandexmusic.presentation.hifi.clearArtworkTintCache() }
    }
}

/** Covers fade in over this long when they arrive (a cover from memory shows at once). */
private const val COVER_CROSSFADE_MS = 150
