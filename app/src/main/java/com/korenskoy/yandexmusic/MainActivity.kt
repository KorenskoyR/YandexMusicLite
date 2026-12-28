package com.korenskoy.yandexmusic

import android.app.SearchManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import com.korenskoy.yandexmusic.presentation.hifi.LocalFullscreenMode
import com.korenskoy.yandexmusic.presentation.hifi.applyWindowSystemBars
import com.korenskoy.yandexmusic.utils.LocalAppWindowSize
import com.korenskoy.yandexmusic.utils.LocalExtraSafeInsets
import com.korenskoy.yandexmusic.utils.LocalInterfaceScale
import com.korenskoy.yandexmusic.utils.clampExtraSafeInsetsPx
import com.korenskoy.yandexmusic.utils.extraSafeInsetsPadding
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.google.common.util.concurrent.ListenableFuture
import com.korenskoy.yandexmusic.data.download.DownloadStorage
import com.korenskoy.yandexmusic.data.player.AppPresence
import com.korenskoy.yandexmusic.data.player.MediaLibraryTree
import com.korenskoy.yandexmusic.data.player.MusicService
import com.korenskoy.yandexmusic.data.player.PlayRequests
import com.korenskoy.yandexmusic.data.player.VoiceListeningState
import com.korenskoy.yandexmusic.data.security.AppIntegrity
import com.korenskoy.yandexmusic.data.start.BackgroundStartMode
import com.korenskoy.yandexmusic.data.start.ContinueNotification
import com.korenskoy.yandexmusic.data.start.StartBackgroundCoordinator
import com.korenskoy.yandexmusic.domain.model.AppThemeMode
import com.korenskoy.yandexmusic.domain.model.ThemePolicy
import com.korenskoy.yandexmusic.domain.model.ThemeScheduleType
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import com.korenskoy.yandexmusic.presentation.account.AccountViewModel
import com.korenskoy.yandexmusic.presentation.account.NoPlusScreen
import com.korenskoy.yandexmusic.presentation.auth.AuthScreen
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.main.MainScreen
import com.korenskoy.yandexmusic.presentation.main.MainViewModel
import com.korenskoy.yandexmusic.presentation.main.components.TamperBannerOverlay
import com.korenskoy.yandexmusic.presentation.splash.SplashScreen
import com.korenskoy.yandexmusic.presentation.voice.VoiceInput
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import com.korenskoy.yandexmusic.utils.DisplayScale
import com.korenskoy.yandexmusic.utils.WindowScaleHistory
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import java.util.Calendar
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    // Binding a controller keeps MusicService alive while the UI is visible; media3 then promotes it
    // to a foreground service by itself once playback starts.
    private var controllerFuture: ListenableFuture<MediaController>? = null

    @Inject
    lateinit var libraryTree: MediaLibraryTree

    @Inject
    lateinit var settingsRepository: SettingsRepository

    @Inject
    lateinit var downloadStorage: DownloadStorage

    @Inject
    lateinit var startBackgroundCoordinator: StartBackgroundCoordinator

    @Inject
    lateinit var playRequests: PlayRequests

    /** Incremented on each "open the player" request (notification tap); MainScreen reacts to changes. */
    private var openPlayerSignal by mutableIntStateOf(0)

    /** The steering wheel's voice button asked to listen (YandexMusicLite.KorenskoyR.START_VOICE). */
    private var voiceSignal by mutableIntStateOf(0)

    /** A widget asked for «Моя волна» (each new value starts it once). */
    private var waveSignal by mutableIntStateOf(0)

    /** A widget asked for a page: its route, with a count so the same page asked again opens again. */
    private var tabSignal by mutableStateOf<Pair<Int, String>?>(null)

    /** Incremented when the user taps an update notification ([EXTRA_OPEN_UPDATE]). */
    private var openUpdateSignal by mutableIntStateOf(0)

    private fun takeWidgetAsks(intent: Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra(EXTRA_START_WAVE, false)) waveSignal++
        intent.getStringExtra(EXTRA_OPEN_TAB)?.let { tabSignal = ((tabSignal?.first ?: 0) + 1) to it }
    }

    /**
     * This opening of the app: new when the activity is created afresh (from the launcher, after Back, after the
     * system closed it, or when woken by [DeviceStartReceiver] with [EXTRA_AUTO_LAUNCH]), the same when it is
     * only recreated. «Музыка при запуске» plays once for each.
     */
    private var launch by mutableLongStateOf(0L)

    /** Recreated with a session on screen: the splash is skipped. */
    private var restored = false

    /** Last decorFitsSystemWindows state applied for pre-API-30 multi-window containers. */
    private var appliedLegacyMultiWindow: Boolean? = null

    /** Last multi-window state for which insets were requested on API 30+, avoiding redundant double passes. */
    private var lastInsetsState: Boolean? = null

    private var latestDarkTheme: Boolean = true
    private var latestFullscreenMode: Boolean = false
    private var appliedEdgeToEdgeDark: Boolean? = null
    private var appliedSystemUiKey: Triple<Boolean, Boolean, Boolean>? = null

    private var configTick by mutableIntStateOf(0)
    private var lastMetricsSignature: String = ""

    private fun refreshMetricsIfChanged() {
        val m = resources.displayMetrics
        val signature = "${m.widthPixels}x${m.heightPixels}@${m.densityDpi}/${m.xdpi.toInt()}x${m.ydpi.toInt()}"
        if (lastMetricsSignature != signature) {
            lastMetricsSignature = signature
            configTick++
        }
    }

    private fun applySystemUi(darkTheme: Boolean, fullscreen: Boolean, force: Boolean = false) {
        latestDarkTheme = darkTheme
        latestFullscreenMode = fullscreen
        val inMultiWindow = isInMultiWindowMode
        val key = Triple(darkTheme, fullscreen, inMultiWindow)
        if (appliedEdgeToEdgeDark != darkTheme && (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R || !inMultiWindow)) {
            appliedEdgeToEdgeDark = darkTheme
            enableEdgeToEdge(
                statusBarStyle = if (darkTheme) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.argb(0x28, 0, 0, 0)),
                navigationBarStyle = if (darkTheme) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.argb(0x28, 0, 0, 0))
            )
        }
        if (!force && appliedSystemUiKey == key) return
        appliedSystemUiKey = key
        applyWindowSystemBars(window, darkTheme, fullscreen, inMultiWindow)
        window.decorView.post {
            if (!isDestroyed && appliedSystemUiKey == Triple(latestDarkTheme, latestFullscreenMode, isInMultiWindowMode)) {
                applyWindowSystemBars(window, latestDarkTheme, latestFullscreenMode, isInMultiWindowMode)
            }
        }
    }

    private fun applyWindowInsetsMode(inMultiWindow: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            if (appliedLegacyMultiWindow != inMultiWindow) {
                appliedLegacyMultiWindow = inMultiWindow
                appliedSystemUiKey = null
                WindowCompat.setDecorFitsSystemWindows(window, inMultiWindow)
                if (!inMultiWindow) {
                    applySystemUi(latestDarkTheme, latestFullscreenMode, force = true)
                }
            }
            val decor = window.decorView
            ViewCompat.requestApplyInsets(decor)
            decor.post { ViewCompat.requestApplyInsets(decor) }
            return
        }
        if (lastInsetsState != inMultiWindow) {
            lastInsetsState = inMultiWindow
            appliedSystemUiKey = null
            ViewCompat.requestApplyInsets(window.decorView)
        }
    }

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        // Handle permission granted or denied if needed
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        refreshMetricsIfChanged()
        AppIntegrity.probeUi(applicationContext)

        val startMinimized = savedInstanceState == null && shouldStartMinimized(intent)
        if (!startMinimized && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        launch = savedInstanceState?.getLong(KEY_LAUNCH) ?: android.os.SystemClock.elapsedRealtimeNanos()
        restored = savedInstanceState != null
        prepareContinueNotification(intent, restored)
        if (intent?.getBooleanExtra(EXTRA_OPEN_PLAYER, false) == true && savedInstanceState == null) openPlayerSignal++
        if (intent?.getBooleanExtra(EXTRA_OPEN_UPDATE, false) == true && savedInstanceState == null) openUpdateSignal++
        if (savedInstanceState == null) intent?.let { playFromSearch(it) }
        if (savedInstanceState == null && intent?.action == ACTION_START_VOICE) voiceSignal++
        if (savedInstanceState == null) takeWidgetAsks(intent)

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        applyWindowInsetsMode(isInMultiWindowMode)
        setContent {
            // The size the app really draws in, measured here at its root: every page decides lying or standing,
            // and the scale what fits, by it — not by what the system says of the window, which can be stale
            androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
                val drawn = androidx.compose.ui.unit.IntSize(
                    if (constraints.hasBoundedWidth) constraints.maxWidth else 0,
                    if (constraints.hasBoundedHeight) constraints.maxHeight else 0
                )
                CompositionLocalProvider(com.korenskoy.yandexmusic.utils.LocalAppWindowSize provides drawn) { AppRoot() }
            }
        }
        if (startMinimized) intent?.let(::handleStartMinimized)
    }

    private fun prepareContinueNotification(request: Intent?, recreated: Boolean) {
        if (request?.hasExtra(ContinueNotification.EXTRA) != true) return
        // Never start the user's configured wave instead of the pending (or now stale) request.
        playRequests.claimLaunchStart(launch)
        if (recreated || shouldStartMinimized(request)) request.removeExtra(ContinueNotification.EXTRA)
    }

    private fun handleStartMinimized(requestIntent: Intent) {
        val mode = BackgroundStartMode.fromName(requestIntent.getStringExtra(MusicService.EXTRA_BG_MODE))
        val signal = requestIntent.getStringExtra(MusicService.EXTRA_BG_SIGNAL).orEmpty().ifBlank { "minimized" }
        requestIntent.removeExtra(EXTRA_START_MINIMIZED)
        requestIntent.removeExtra(MusicService.EXTRA_BG_MODE)
        requestIntent.removeExtra(MusicService.EXTRA_BG_SIGNAL)
        if (mode != null) playRequests.claimLaunchStart(launch)
        window.decorView.post {
            if (isFinishing || isDestroyed) return@post
            if (mode != null) {
                startBackgroundCoordinator.request(
                    context = applicationContext,
                    mode = mode,
                    signal = signal,
                    forceForeground = true,
                    allowActivityFallback = false
                )
            }
            moveTaskToBack(true)
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    @Composable
    private fun AppRoot() {
        // Scale the whole UI for screens whose reported density is wrong (dense car head units):
        // the app cannot change the system density, so it overrides its own instead.
        val uiScaleAuto by settingsRepository.uiScaleAuto.collectAsStateWithLifecycle(initialValue = SettingsRepository.DEFAULT_UI_SCALE_AUTO)
        val uiScaleManual by settingsRepository.uiScaleManual.collectAsStateWithLifecycle(initialValue = SettingsRepository.DEFAULT_UI_SCALE)
        val themeMode by settingsRepository.themeMode.collectAsStateWithLifecycle(initialValue = AppThemeMode.DARK)
        val scheduleType by settingsRepository.themeScheduleType.collectAsStateWithLifecycle(initialValue = ThemeScheduleType.CUSTOM)
        val lightMinutes by settingsRepository.themeLightMinutes.collectAsStateWithLifecycle(initialValue = ThemePolicy.DEFAULT_LIGHT_MINUTES)
        val darkMinutes by settingsRepository.themeDarkMinutes.collectAsStateWithLifecycle(initialValue = ThemePolicy.DEFAULT_DARK_MINUTES)
        val fullscreenMode by settingsRepository.fullscreenMode.collectAsStateWithLifecycle(initialValue = false)
        val safeInsets by settingsRepository.safeInsets.collectAsStateWithLifecycle(
            initialValue = com.korenskoy.yandexmusic.domain.repository.SafeInsets()
        )
        val tampered by AppIntegrity.tampered.collectAsStateWithLifecycle()

        var nowMinutes by remember { mutableIntStateOf(currentMinuteOfDay()) }
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
            nowMinutes = currentMinuteOfDay()
        }
        DisposableEffect(themeMode) {
            if (themeMode != AppThemeMode.SCHEDULE) {
                onDispose {}
            } else {
                nowMinutes = currentMinuteOfDay()
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_TIME_TICK)
                    addAction(Intent.ACTION_TIME_CHANGED)
                    addAction(Intent.ACTION_TIMEZONE_CHANGED)
                }
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        nowMinutes = currentMinuteOfDay()
                    }
                }
                ContextCompat.registerReceiver(this@MainActivity, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
                onDispose { runCatching { unregisterReceiver(receiver) } }
            }
        }

        val isLight = ThemePolicy.isLightTheme(
            mode = themeMode,
            scheduleType = scheduleType,
            lightMinutes = lightMinutes,
            darkMinutes = darkMinutes,
            nowMinutes = nowMinutes,
            systemDark = isSystemInDarkTheme()
        )
        val darkTheme = !isLight
        LaunchedEffect(darkTheme, fullscreenMode) {
            applySystemUi(darkTheme, fullscreenMode)
        }

        val resources = LocalResources.current
        val baseDensity = LocalDensity.current
        val rawDrawn = LocalAppWindowSize.current
        val extraSafeInsets = remember(rawDrawn, baseDensity.density, safeInsets) {
            val minUsable = (240f * baseDensity.density).toInt()
            clampExtraSafeInsetsPx(
                windowWidthPx = rawDrawn.width,
                windowHeightPx = rawDrawn.height,
                leftPx = (safeInsets.left * baseDensity.density).roundToInt(),
                topPx = (safeInsets.top * baseDensity.density).roundToInt(),
                rightPx = (safeInsets.right * baseDensity.density).roundToInt(),
                bottomPx = (safeInsets.bottom * baseDensity.density).roundToInt(),
                minUsablePx = minUsable
            )
        }
        val usableDrawn = remember(rawDrawn, extraSafeInsets) {
            if (rawDrawn.width <= 0 || rawDrawn.height <= 0 || extraSafeInsets.isZero) rawDrawn
            else IntSize(
                (rawDrawn.width - extraSafeInsets.left - extraSafeInsets.right).coerceAtLeast(1),
                (rawDrawn.height - extraSafeInsets.top - extraSafeInsets.bottom).coerceAtLeast(1)
            )
        }
        // The window, not the screen: half of it beside a navigator or a launcher's strip holds less. Resized
        // in place (the activity is not recreated for a new size), so read again on every change
        val window = if (usableDrawn.width > 0 && usableDrawn.height > 0) usableDrawn else com.korenskoy.yandexmusic.utils.currentWindowSizePx()
        val configuration = androidx.compose.ui.platform.LocalConfiguration.current
        val measuredScale = remember(resources, configuration, window, baseDensity.density, configTick) {
            val (screenW, screenH) = DisplayScale.realDisplaySizePx(this@MainActivity)
            DisplayScale.analyze(resources.displayMetrics, screenW, screenH, window.width, window.height)
        }
        val scaleHistory = remember { WindowScaleHistory() }
        val scaleInfo = scaleHistory.choose(measuredScale)
        SideEffect { scaleHistory.displayed(measuredScale, scaleInfo) }
        val uiScale = DisplayScale.effectiveScale(uiScaleAuto, uiScaleManual, scaleInfo)
        CompositionLocalProvider(
            com.korenskoy.yandexmusic.utils.LocalDisplayScaleInfo provides scaleInfo,
            LocalDensity provides Density(density = baseDensity.density * uiScale, fontScale = baseDensity.fontScale),
            LocalInterfaceScale provides uiScale,
            LocalExtraSafeInsets provides extraSafeInsets,
            LocalAppWindowSize provides usableDrawn,
            LocalFullscreenMode provides fullscreenMode
        ) {
            YandexMusicTheme(darkTheme = darkTheme) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = HiFi.palette.ground
                ) {
                    Box(Modifier.fillMaxSize().extraSafeInsetsPadding()) {
                        // Skip the splash when the app is re-entered with a session already on screen
                        AppNavigation(
                            skipSplash = restored,
                            openPlayerSignal = openPlayerSignal,
                            voiceSignal = voiceSignal,
                            launch = launch,
                            waveSignal = waveSignal,
                            tabSignal = tabSignal,
                            openUpdateSignal = openUpdateSignal
                        )
                        if (tampered) {
                            TamperBannerOverlay()
                        }
                    }
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            refreshMetricsIfChanged()
            val needsRehide = Build.VERSION.SDK_INT < Build.VERSION_CODES.R && latestFullscreenMode && !isInMultiWindowMode
            applySystemUi(latestDarkTheme, latestFullscreenMode, force = needsRehide)
        }
    }

    override fun onResume() {
        super.onResume()
        intent?.let(startBackgroundCoordinator::onContinueNotification)
        refreshMetricsIfChanged()
        AppIntegrity.probeUi(applicationContext)
        val needsRehide = Build.VERSION.SDK_INT < Build.VERSION_CODES.R && latestFullscreenMode && !isInMultiWindowMode
        applySystemUi(latestDarkTheme, latestFullscreenMode, force = needsRehide)
    }

    // The app, not an external intent, starts a one-shot recognition request. A dedicated code lets
    // us close a provider that otherwise keeps its "try again" screen up indefinitely in the car.
    private var voiceResult: kotlinx.coroutines.CompletableDeferred<String?>? = null
    private var voiceRequest = -1

    internal suspend fun awaitVoiceInput(prompt: String, timeoutMillis: Long, onUnavailable: () -> Unit): String? {
        if (voiceResult != null || isDestroyed || isFinishing) return null
        val answer = kotlinx.coroutines.CompletableDeferred<String?>()
        // Never consume an old activity's answer as a confirmation for a later request.
        val request = REQUEST_WHEEL_VOICE + nextVoiceRequest.getAndIncrement().mod(20_000)
        voiceResult = answer
        voiceRequest = request
        VoiceListeningState.begin()
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(VoiceInput.intent(prompt), request)
            return kotlinx.coroutines.withTimeoutOrNull(timeoutMillis.coerceIn(1L, WHEEL_VOICE_TIMEOUT_MS)) {
                answer.await()
            }
        } catch (_: android.content.ActivityNotFoundException) {
            onUnavailable()
            return null
        } catch (_: SecurityException) {
            onUnavailable()
            return null
        } finally {
            voiceRequest = -1
            voiceResult = null
            VoiceListeningState.end()
            if (!answer.isCompleted) {
                answer.cancel()
                runCatching { finishActivity(request) }
            }
        }
    }

    @Deprecated("The steering wheel's voice window needs its own request code to be closed")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != voiceRequest || requestCode < REQUEST_WHEEL_VOICE) return
        val phrase = if (resultCode == RESULT_OK) {
            data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        voiceResult?.complete(phrase)
    }

    override fun onDestroy() {
        voiceResult?.complete(null)
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(KEY_LAUNCH, launch)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshMetricsIfChanged()
        applyWindowInsetsMode(isInMultiWindowMode)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean) {
        @Suppress("DEPRECATION")
        super.onMultiWindowModeChanged(isInMultiWindowMode)
        applyWindowInsetsMode(isInMultiWindowMode)
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.O)
    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        applyWindowInsetsMode(isInMultiWindowMode)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_AUTO_LAUNCH, false)) {
            launch = android.os.SystemClock.elapsedRealtimeNanos()
        }
        prepareContinueNotification(intent, recreated = false)
        if (intent.getBooleanExtra(EXTRA_OPEN_PLAYER, false)) openPlayerSignal++
        if (intent.getBooleanExtra(EXTRA_OPEN_UPDATE, false)) openUpdateSignal++
        if (intent.action == ACTION_START_VOICE) voiceSignal++
        takeWidgetAsks(intent)
        playFromSearch(intent)
        if (shouldStartMinimized(intent)) handleStartMinimized(intent)
    }

    /** Assistant request "play <query> on Yandex Music Lite": same matching as voice search in the car. */
    private fun playFromSearch(intent: Intent) {
        if (intent.action != MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) return
        val query = intent.getStringExtra(SearchManager.QUERY)
        lifecycleScope.launch {
            val start = libraryTree.startAction(mediaId = "", searchQuery = query)
            if (start != null) {
                start()
                openPlayerSignal++
            } else {
                android.widget.Toast.makeText(this@MainActivity, R.string.auto_empty_search, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        AppPresence.incrementVisibleActivities()
        downloadStorage.refresh()
        val token = SessionToken(this, ComponentName(this, MusicService::class.java))
        controllerFuture = MediaController.Builder(this, token).buildAsync()
    }

    override fun onStop() {
        AppPresence.decrementVisibleActivities()
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onStop()
    }

    companion object {
        const val EXTRA_OPEN_PLAYER = "open_player"

        /** From [com.korenskoy.yandexmusic.data.updater.UpdateCheckWorker]: open the update dialog right away. */
        const val EXTRA_OPEN_UPDATE = "open_update"

        /** From [com.korenskoy.yandexmusic.data.start.DeviceStartReceiver]: treat wake as a fresh launch for startMusic. */
        const val EXTRA_AUTO_LAUNCH = "auto_launch"

        /** From autostart / external background intents fallback: run requested mode and move task back after first frame. */
        const val EXTRA_START_MINIMIZED = "start_minimized"

        internal fun shouldStartMinimized(intent: Intent?): Boolean =
            intent != null &&
                (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0 &&
                intent.getBooleanExtra(EXTRA_START_MINIMIZED, false)

        /** From a widget with nothing playing: the app opens and «Моя волна» starts. */
        const val EXTRA_START_WAVE = "start_wave"

        /** From a widget: the app opens on this page (a [com.korenskoy.yandexmusic.presentation.main.components.MainTab]'s route). */
        const val EXTRA_OPEN_TAB = "open_tab"
        private const val KEY_LAUNCH = "launch"

        /** Listen for a track by voice now: the steering wheel's button through the head unit or a key-mapping app. */
        const val ACTION_START_VOICE = "YandexMusicLite.KorenskoyR.START_VOICE"

        private const val REQUEST_WHEEL_VOICE = 7401
        private val nextVoiceRequest = java.util.concurrent.atomic.AtomicInteger()

        /** The voice window listens about 5 s and answers within a few more: no answer by then — nothing was said. */
        private const val WHEEL_VOICE_TIMEOUT_MS = 15_000L

        private fun currentMinuteOfDay(): Int {
            val cal = Calendar.getInstance()
            return cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        }
    }
}

@Composable
fun AppNavigation(
    skipSplash: Boolean = false,
    openPlayerSignal: Int = 0,
    voiceSignal: Int = 0,
    launch: Long = 0L,
    waveSignal: Int = 0,
    tabSignal: Pair<Int, String>? = null,
    openUpdateSignal: Int = 0
) {
    val navController = rememberNavController()
    val mainViewModel: MainViewModel = hiltViewModel()
    val isAuthorized by mainViewModel.isAuthorized.collectAsStateWithLifecycle()
    // Music is playing or a session was restored: open straight to the player UI, like Apple Music.
    val startDestination = remember {
        val hasSession = mainViewModel.currentTrack.value != null
        if (isAuthorized && (skipSplash || hasSession)) "main" else "splash"
    }

    LaunchedEffect(isAuthorized) {
        val currentRoute = navController.currentBackStackEntry?.destination?.route
        if (!isAuthorized && currentRoute != "splash" && currentRoute != "auth") {
            navController.navigate("auth") {
                popUpTo(0) { inclusive = true }
            }
        }
    }

    NavHost(
        navController = navController,
        startDestination = startDestination
    ) {
        composable("splash") {
            SplashScreen(
                onSplashFinished = {
                    val destination = if (isAuthorized) "main" else "auth"
                    navController.navigate(destination) {
                        popUpTo("splash") { inclusive = true }
                    }
                }
            )
        }
        composable("auth") {
            AuthScreen(
                onAuthSuccess = {
                    navController.navigate("main") {
                        popUpTo(0) { inclusive = true }
                    }
                }
            )
        }
        composable("main") {
            val plusBlocked by mainViewModel.plusBlocked.collectAsStateWithLifecycle()
            val checking by mainViewModel.plusChecking.collectAsStateWithLifecycle()
            val plusOutcome by mainViewModel.plusCheckOutcome.collectAsStateWithLifecycle()
            val activeAccount by mainViewModel.activeAccount.collectAsStateWithLifecycle()
            val activationRequired = activeAccount?.activated != true
            val needsVerification = activeAccount?.plusMissing != true
            // A failed check brings the retry screen back. Its composition must not
            // start another check until a real resume, reconnect or explicit retry.
            if (plusBlocked) {
                LifecycleResumeEffect(Unit) {
                    mainViewModel.recheckPlus()
                    onPauseOrDispose { }
                }
            }
            val accountVm: AccountViewModel = hiltViewModel()
            val allAccounts by accountVm.allAccounts.collectAsStateWithLifecycle()
            var showAccountDialog by remember { mutableStateOf(false) }
            var startupPickerHandled by rememberSaveable { mutableStateOf(false) }
            Box(Modifier.fillMaxSize()) {
                when {
                    activationRequired && needsVerification && checking && plusOutcome == null -> {
                        val palette = HiFi.palette
                        Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center) {
                            com.korenskoy.yandexmusic.presentation.hifi.HiFiBackdrop()
                            androidx.compose.foundation.layout.Column(
                                horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
                                verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(14.dp)
                            ) {
                                com.korenskoy.yandexmusic.presentation.hifi.HiFiActivityIndicator(size = 32.dp)
                                androidx.compose.material3.Text(
                                    text = androidx.compose.ui.res.stringResource(R.string.plus_checking_startup),
                                    color = palette.textSecondary
                                )
                            }
                        }
                    }
                    activationRequired -> {
                        val account by accountVm.accountName.collectAsStateWithLifecycle()
                        NoPlusScreen(
                            account = account,
                            checking = checking,
                            onCheck = mainViewModel::recheckPlus,
                            onOtherAccount = {
                                if (allAccounts.size > 1) showAccountDialog = true else navController.navigate("auth")
                            },
                            onSignOut = accountVm::logoutCurrentAccount,
                            offlineExpired = needsVerification,
                            checkOutcome = plusOutcome
                        )
                    }
                    else -> {
                        MainScreen(
                            viewModel = mainViewModel,
                            openPlayerSignal = openPlayerSignal,
                            voiceSignal = voiceSignal,
                            launch = launch,
                            waveSignal = waveSignal,
                            tabSignal = tabSignal,
                            openUpdateSignal = openUpdateSignal,
                            accountVm = accountVm,
                            onOpenAccounts = { showAccountDialog = true },
                            onNavigateToAuth = {
                                navController.navigate("auth")
                            }
                        )
                    }
                }
                com.korenskoy.yandexmusic.presentation.main.AccountHost(
                    accountVm = accountVm,
                    showManagement = showAccountDialog,
                    onCloseManagement = { showAccountDialog = false },
                    startupPickerHandled = startupPickerHandled,
                    onStartupPickerHandled = { startupPickerHandled = true },
                    onAddAccount = {
                        showAccountDialog = false
                        navController.navigate("auth")
                    }
                )
            }
        }
    }
}
