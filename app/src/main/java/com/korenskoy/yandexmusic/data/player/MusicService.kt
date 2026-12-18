package com.korenskoy.yandexmusic.data.player

import android.media.AudioDeviceInfo
import android.media.AudioDeviceCallback
import android.annotation.SuppressLint

import androidx.core.app.ServiceCompat
import androidx.core.app.NotificationCompat
import android.content.pm.ServiceInfo
import android.os.Looper
import android.os.Handler
import kotlinx.coroutines.delay
import android.os.Build
import android.os.SystemClock
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.os.Bundle
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.SessionCommands
import kotlinx.coroutines.CancellationException
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.domain.model.RepeatMode
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionCommand
import com.korenskoy.yandexmusic.R

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.media.AudioManager
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import androidx.media3.common.Player
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.SessionError
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.korenskoy.yandexmusic.domain.repository.PlayerRepository
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

import android.view.KeyEvent
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import com.korenskoy.yandexmusic.data.start.BackgroundStartMode
import com.korenskoy.yandexmusic.data.start.StartBackgroundCoordinator

internal object MusicServiceFocusRules {
    private const val LOW_VOLUME_LOG_THRESHOLD = 0.05f

    fun shouldHoldFocus(isPlaying: Boolean, isStarting: Boolean): Boolean = isPlaying || isStarting

    fun shouldLogExternalVolume(volume: Float): Boolean = volume < LOW_VOLUME_LOG_THRESHOLD
}

internal object ForegroundPromiseRules {
    fun shouldPromoteImmediately(
        fromFgsExtra: Boolean,
        sdkInt: Int,
        isDownWakeKey: Boolean,
        isPlaybackOngoing: Boolean,
        promiseActive: Boolean
    ): Boolean = fromFgsExtra || (sdkInt >= Build.VERSION_CODES.O && isDownWakeKey && !isPlaybackOngoing && !promiseActive)

    fun shouldKeepWaiting(resumptionPending: Boolean, isPlaying: Boolean, isStarting: Boolean): Boolean =
        resumptionPending || isPlaying || isStarting

    fun hasPlayerTakenOver(isPlaybackOngoing: Boolean, isStarting: Boolean): Boolean =
        isPlaybackOngoing && !isStarting
}

@OptIn(UnstableApi::class)
@AndroidEntryPoint
class MusicService : MediaLibraryService() {

    @Inject
    lateinit var playerRepository: PlayerRepository

    @Inject
    lateinit var playbackController: PlaybackController

    @Inject
    lateinit var libraryTree: MediaLibraryTree

    @Inject
    lateinit var reactions: TrackReactions

    @Inject
    lateinit var equalizer: SystemEqualizer

    @Inject
    lateinit var audioFocusBridge: AudioFocusBridge

    @Inject
    lateinit var journal: PlaybackJournal

    @Inject
    lateinit var voiceListeningState: VoiceListeningState

    private var focusAbandonJob: Job? = null
    private var eqCloseJob: Job? = null
    private var callResumeFallbackJob: Job? = null
    private var callAndAssistantWatch: CallAndAssistantWatch? = null

    /** The sound shared with other apps: the rules are in [FocusPolicy], Android's side is here. */
    private val focus: FocusPolicy = FocusPolicy(object : FocusPolicy.Actions {
        override fun request(): Int = requestSystemAudioFocus()
        override fun abandon() = abandonSystemAudioFocus()
        override fun wantsToPlay(): Boolean = playerRepository.isPlaying.value || playbackController.isStarting.value
        override fun wasRecentlyInterruptedByOutput(): Boolean = journal.lastPause()?.let {
            it.cause == StopCause.OUTPUT_GONE && (System.currentTimeMillis() - it.atMs) <= 4_000L
        } == true
        override fun isAssistantActive(): Boolean = callAndAssistantWatch?.isAssistantActive() == true
        override fun isCallOrAssistantActive(): Boolean =
            audioFocusBridge.isCallActive() || callAndAssistantWatch?.isCallOrAssistantActive() == true
        override fun pause(cause: StopCause) {
            if (cause == StopCause.FOCUS_LOST) {
                playbackController.pause(cause, silent = true)
                playerRepository.dropStandby()
                eqCloseJob?.cancel()
                eqCloseJob = serviceScope.launch {
                    delay(EQ_CLOSE_DELAY_MS)
                    val inactive = !playerRepository.isPlaying.value && !playbackController.isStarting.value && !focus.hasFocus
                    val noInterrupt = !audioFocusBridge.isCallActive() && callAndAssistantWatch?.isCallOrAssistantActive() != true
                    if (inactive && noInterrupt) {
                        equalizer.close()
                    }
                }
            } else {
                // For a while (call/assistant): mute immediately (< 10ms) and cancel pending start without marking listener pause
                playbackController.pauseForFocus(cause, silent = true)
            }
            // Who took the sound shows a moment later, when it plays; a navigator or an assistant may take a few
            // seconds to speak, so it is asked again before settling on "another app" (Android 9 head unit, 1.14.12)
            serviceScope.launch {
                var who = SoundTaker.APP
                for (wait in SOUND_TAKER_WAITS_MS) {
                    delay(wait)
                    who = soundTakenBy()
                    if (who != SoundTaker.APP) break
                }
                journal.amendLastPause(who)
            }
        }
        override fun resume() {
            eqCloseJob?.cancel()
            playbackController.play()
            equalizer.announce(force = false)
        }
        override fun duck(on: Boolean) = playerRepository.setDucked(on)
        override fun scheduleCallResumeFallback(delayMs: Long, action: () -> Unit) {
            callResumeFallbackJob?.cancel()
            callResumeFallbackJob = serviceScope.launch {
                delay(delayMs)
                action()
            }
        }
        override fun cancelCallResumeFallback() {
            callResumeFallbackJob?.cancel()
            callResumeFallbackJob = null
        }
    })

    /** Item picked in a car/browser; started by the play command that follows the selection. */
    private var pendingStart: (() -> Unit)? = null
    private var pendingStartAtMs: Long = 0L

    /** The saved session is being prepared for a Play from outside (headset, a head unit at power-on). */
    @Volatile
    private var resumptionPending = false

    private val serviceScope = CoroutineScope(
        Dispatchers.Main + SupervisorJob() + CoroutineExceptionHandler { _, e ->
            Log.e(TAG, "Uncaught MusicService coroutine error", e)
            com.korenskoy.yandexmusic.data.crash.CrashLog.recordNonFatal("MusicService", e)
        }
    )
    private var mediaLibrarySession: MediaLibrarySession? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private var lastMediaKeyCode = KeyEvent.KEYCODE_UNKNOWN
    private var lastMediaKeyAtMs = 0L

    @Volatile
    private var promiseForegroundActive = false

    private val promiseWatchHandler = Handler(Looper.getMainLooper())
    private val focusHandler = Handler(Looper.getMainLooper())

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        journal.record(
            PlaybackJournal.Kind.FOCUS,
            detail = "${focusChangeName(focusChange)} · ${callAndAssistantWatch?.diagnosticSnapshot().orEmpty()}"
        )
        focus.onFocusChange(focusChange)
        // The alert or the call is over: an equalizer that lost the session gets it back (skip simple duck exits)
        val gainedAfterInterrupt = focusChange == AudioManager.AUDIOFOCUS_GAIN && !focus.lastGainWasFromDuckOnly
        if (gainedAfterInterrupt && focus.hasFocus && playerRepository.isPlaying.value) {
            eqCloseJob?.cancel()
            equalizer.announce(force = false)
        }
    }

    override fun onCreate() {
        super.onCreate()
        AppPresence.playerServiceRunning = true
        setListener(object : Listener {
            override fun onForegroundServiceStartNotAllowedException() {
                Log.w(TAG, "MediaSessionService blocked from starting foreground service from background")
                AppPresence.playerServiceInForeground = false
                journal.record(PlaybackJournal.Kind.SERVICE, detail = "FGS start blocked by OS")
            }
        })
        AppPresence.mediaButtonHandler = { keyCode ->
            val event = KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
            if (Looper.myLooper() == Looper.getMainLooper()) {
                handleMediaKeyEvent(event, "media_button")
            } else {
                focusHandler.post { handleMediaKeyEvent(event, "media_button") }
                true
            }
        }
        audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager
        val watch = CallAndAssistantWatch(
            context = applicationContext,
            audioManager = audioManager,
            scope = serviceScope,
            ownSessionIdProvider = { equalizer.audioSessionId },
            isOwnVoiceListening = { voiceListeningState.isOwnVoiceListening },
            shouldWatch = { playerRepository.isPlaying.value || playbackController.isStarting.value || focus.isDucked },
            shouldWatchRecentlyPaused = {
                val recentDevicePause = journal.lastPause()?.let {
                    it.cause == StopCause.USER_DEVICE && (System.currentTimeMillis() - it.atMs) <= RECENT_DEVICE_PAUSE_WATCH_MS
                } == true
                recentDevicePause || focus.lostForAWhile || focus.resumeOnGain
            },
            onInterruptStarted = { isAssistantOnly ->
                val tag = if (isAssistantOnly) "ASSISTANT_START" else "CALL_START"
                journal.record(PlaybackJournal.Kind.FOCUS, detail = "$tag · ${callAndAssistantWatch?.diagnosticSnapshot().orEmpty()}")
                focusAbandonJob?.cancel()
                focus.onExternalCallOrAssistantStarted()
            },
            onInterruptEnded = { isAssistantOnly, durationMs ->
                val tag = if (isAssistantOnly) "ASSISTANT_END" else "CALL_END"
                journal.record(PlaybackJournal.Kind.FOCUS, detail = "$tag · ${callAndAssistantWatch?.diagnosticSnapshot().orEmpty()}")
                focus.onExternalCallOrAssistantEnded(isAssistantOnly = isAssistantOnly, durationMs = durationMs)
            }
        ).also { callAndAssistantWatch = it }
        watch.start()
        AppPresence.callActiveOrCooldownProvider = { watch.isCallActiveOrCooldown() }
        audioFocusBridge.attach(
            requestBeforePlay = { focus.requestBeforePlay() },
            releaseNow = {
                eqCloseJob?.cancel()
                playerRepository.dropStandby()
                focus.abandon()
                equalizer.close()
            },
            onAudioTrackReady = {
                if (playerRepository.isPlaying.value) {
                    eqCloseJob?.cancel()
                    equalizer.announce(force = false)
                }
            },
            isScoActive = { watch.isScoConnected() }
        )
        // Headphones, a speaker or a car coming and going while the music plays: the journal tells when
        runCatching { audioManager?.registerAudioDeviceCallback(outputChanges, Handler(Looper.getMainLooper())) }

        // Channels exist from Android 8; on 7.1 the notification simply has none
        serviceScope.launch { playbackController.listenerPauses.collect { focus.onListenerPause() } }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                PLAYBACK_CHANNEL_ID,
                "Yandex Music Lite",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_description)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager?.createNotificationChannel(channel)
        }

        val notificationProvider = DefaultMediaNotificationProvider.Builder(this)
            .setChannelId(PLAYBACK_CHANNEL_ID)
            .setChannelName(com.korenskoy.yandexmusic.R.string.app_name)
            .build()
            .apply { setSmallIcon(com.korenskoy.yandexmusic.R.drawable.ic_notification) }
        setMediaNotificationProvider(notificationProvider)

        setupMediaSession()

        // Track isPlaying || isStarting via StateFlow to request/abandon system audio focus without dropping it
        // during player swaps or slow network track starts (> 600 ms).
        serviceScope.launch {
            combine(playerRepository.isPlaying, playbackController.isStarting) { playing, starting ->
                MusicServiceFocusRules.shouldHoldFocus(playing, starting)
            }
                .distinctUntilChanged()
                .collect { wantsSound ->
                    focusAbandonJob?.cancel()
                    if (wantsSound) {
                        callAndAssistantWatch?.captureMicBaseline()
                        focus.onWantsToPlay(true)
                    } else {
                        focusAbandonJob = serviceScope.launch {
                            delay(600L)
                            if (!MusicServiceFocusRules.shouldHoldFocus(playerRepository.isPlaying.value, playbackController.isStarting.value)) {
                                focus.onWantsToPlay(false)
                            }
                        }
                    }
                }
        }

        observeLegacyMediaBroadcasts(serviceScope, playbackController, playerRepository)

        // Equalizer apps hear about the session when the sound starts and after a real pause, never per track
        equalizer.onAnnounced = { journal.recordEqAnnounce() }
        equalizer.keepAnnounced(serviceScope, playerRepository.isPlaying)


        // Clear stale pending browser start whenever another track becomes active.
        serviceScope.launch {
            playbackController.currentTrack.collect {
                pendingStart = null
                pendingStartAtMs = 0L
            }
        }

        // Dynamically update MediaLibrarySession when active player swaps
        serviceScope.launch {
            playerRepository.activePlayerState.collect { activePl ->
                val forwardingPl = createForwardingPlayer(activePl)
                if (mediaLibrarySession == null) {
                    setupMediaSession(forwardingPl)
                } else {
                    mediaLibrarySession?.player = forwardingPl
                }
            }
        }
    }

    /** Android's answer: one of AUDIOFOCUS_REQUEST_*, or [FocusPolicy.UNAVAILABLE] without an AudioManager. */
    private fun requestSystemAudioFocus(): Int {
        val result = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            // Android 7.1: the request without attributes, the same listener (no delayed gain there)
            try {
                @Suppress("DEPRECATION")
                audioManager?.requestAudioFocus(audioFocusChangeListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            } catch (e: SecurityException) {
                Log.e("MusicService", "Audio focus request failed", e)
                null
            }
        } else try {
            val playbackAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val request = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(playbackAttributes)
                .setAcceptsDelayedFocusGain(true)
                // Keep standard ducking contract (matches official YM and 1.17.2-1.17.4) so OEM stacks such as
                // Geely/Flyme CarAudioService do not convert MAY_DUCK radar/nav alerts into a pause (#66);
                // Alice (#57) is paused via AudioRecordingCallback (fresh unmuted VOICE_RECOGNITION) and CAN_DUCK.
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(audioFocusChangeListener, focusHandler)
                .build()
                .also { focusRequest = it }
            audioManager?.requestAudioFocus(request)
        } catch (e: Exception) {
            Log.e("MusicService", "Unexpected error", e)
            null
        }
        val mapped = result ?: FocusPolicy.UNAVAILABLE
        if (mapped != AudioManager.AUDIOFOCUS_REQUEST_GRANTED && mapped != FocusPolicy.UNAVAILABLE) {
            journal.record(
                PlaybackJournal.Kind.FOCUS,
                detail = "REQ_${focusResultName(mapped)} · ${callAndAssistantWatch?.diagnosticSnapshot().orEmpty()}"
            )
        }
        return mapped
    }

    /**
     * What took the sound, as far as Android tells another app: a call, a voice chat, a navigator, an assistant,
     * a notification or an alarm, a game; otherwise some other app with sound.
     */
    private fun soundTakenBy(): String = resolveSoundTaker(audioManager)

    private fun abandonSystemAudioFocus() {
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                @Suppress("DEPRECATION")
                audioManager?.abandonAudioFocus(audioFocusChangeListener)
            } else {
                focusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
            }
        } catch (e: Exception) {
            Log.e("MusicService", "Unexpected error", e)
        }
    }

    private fun setupMediaSession(forwardingPlayer: ForwardingPlayer = createForwardingPlayer(playerRepository.getPlayer())) {
        // Tapping the notification opens the full-screen player, like Apple Music
        val intent = Intent(this, com.korenskoy.yandexmusic.MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(com.korenskoy.yandexmusic.MainActivity.EXTRA_OPEN_PLAYER, true)
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val sessionCallback = buildMediaLibrarySessionCallback(
            ownPackage = packageName,
            libraryTree = libraryTree,
            playbackController = playbackController,
            reactions = reactions,
            serviceScope = serviceScope,
            handleMediaKeyEvent = ::handleMediaKeyEvent,
            libraryFuture = ::libraryFuture,
            itemFuture = ::libraryFuture,
            onPendingStart = { start ->
                pendingStart = start
                pendingStartAtMs = SystemClock.elapsedRealtime()
            },
            onResumptionPendingChanged = { resumptionPending = it }
        )

        if (mediaLibrarySession == null) {
            val session = MediaLibrarySession.Builder(this, forwardingPlayer, sessionCallback)
                .setSessionActivity(pendingIntent)
                .build()
            mediaLibrarySession = session
            addSession(session)
            showReactionButtons(session)
        } else {
            mediaLibrarySession?.player = forwardingPlayer
        }
    }

    /** The heart and "Не нравится" follow the playing track and its like (from here or from the app). */
    private fun showReactionButtons(session: MediaSession) {
        serviceScope.launch {
            combine(playbackController.currentTrack, reactions.likedTrackIds, reactions.favoriteStationIds) { track, _, _ ->
                SessionButtons.buttonsFor(this@MusicService, track, track != null && reactions.isLiked(track))
            }
                .distinctUntilChanged()
                .collect { session.setMediaButtonPreferences(it) }
        }
    }

    private fun <T : Any> libraryFuture(block: suspend () -> LibraryResult<T>): ListenableFuture<LibraryResult<T>> =
        runLibraryFuture(serviceScope, block)

    /**
     * Transport commands from the notification, lock screen and headsets go through the
     * [PlaybackController], so they get the same queue, crossfade and error recovery as the app UI.
     */
    private fun createForwardingPlayer(activePlayer: Player): ForwardingPlayer =
        buildMusicForwardingPlayer(
            activePlayer = activePlayer,
            playbackController = playbackController,
            playerRepository = playerRepository,
            journal = journal,
            focus = focus,
            equalizer = equalizer,
            noteKey = ::noteKey,
            startPendingOrPlay = ::startPendingOrPlay,
            clearPendingStart = { pendingStart = null },
            currentControllerPackage = { mediaLibrarySession?.controllerForCurrentRequest?.packageName },
            handlePauseCommand = ::handlePauseCommand,
            logExternalVolumeChange = ::logExternalVolumeChange
        )

    private fun logExternalVolumeChange(change: String) {
        val pkg = mediaLibrarySession?.controllerForCurrentRequest?.packageName ?: "unknown"
        journal.record(
            PlaybackJournal.Kind.SERVICE,
            title = playbackController.currentTrack.value?.title,
            detail = "ext $change · $pkg"
        )
    }

    private fun handlePauseCommand(sourceLabel: String?) {
        pendingStart = null
        if (audioFocusBridge.isCallActive() ||
            callAndAssistantWatch?.isCallOrAssistantActive() == true ||
            focus.lostForAWhile
        ) {
            playbackController.pauseForFocus(StopCause.FOCUS_TRANSIENT, sourceLabel, silent = true)
        } else {
            focus.recordUserDevicePause()
            focus.onListenerPause()
            playbackController.pause(StopCause.USER_DEVICE, sourceLabel)
        }
    }

    private fun startPendingOrPlay() {
        val start = pendingStart
        val ageMs = SystemClock.elapsedRealtime() - pendingStartAtMs
        pendingStart = null
        pendingStartAtMs = 0L
        if (start != null && ageMs in 0L..PENDING_START_TTL_MS) start() else playbackController.play()
    }

    /**
     * A command from outside the app (a steering wheel, a headset, the shade, a car's screen) in the journal with
     * where it came from: the first song after a head unit's sleep did not answer the wheel, and only such a line
     * tells whether the press reached the app at all. The app's own screens are not written.
     */
    private fun noteKey(what: Int) =
        recordSessionKey(mediaLibrarySession, packageName, what, journal, playbackController.currentTrack.value?.title)

    private fun handleMediaKeyEvent(keyEvent: KeyEvent, callerPackage: String? = null): Boolean {
        val action = MediaButtonRules.routeAction(keyEvent.keyCode)
        if (action == MediaButtonAction.IGNORE) return false
        if (keyEvent.action == KeyEvent.ACTION_UP) return true
        if (keyEvent.action != KeyEvent.ACTION_DOWN) return false
        val nowMs = AppMediaButtonReceiver.nowMs()
        if (MediaButtonRules.isDuplicatePress(keyEvent.keyCode, lastMediaKeyCode, nowMs, lastMediaKeyAtMs)) {
            return true
        }
        lastMediaKeyCode = keyEvent.keyCode
        lastMediaKeyAtMs = nowMs
        val sourceLabel = callerPackage ?: "media_button"
        return dispatchMediaKeyAction(
            action = action,
            sourceLabel = sourceLabel,
            playbackController = playbackController,
            playerRepository = playerRepository,
            journal = journal,
            focus = focus,
            equalizer = equalizer,
            startPendingOrPlay = ::startPendingOrPlay,
            handlePauseCommand = ::handlePauseCommand,
            clearPendingStart = { pendingStart = null }
        )
    }

    @Inject
    lateinit var startBackgroundCoordinator: StartBackgroundCoordinator

    private var backgroundStartJob: Job? = null

    @Volatile
    private var backgroundStartPending = false

    @Volatile
    private var backgroundIdleActive = false

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        if (isPlaybackOngoing) {
            backgroundIdleActive = false
            if (ForegroundPromiseRules.hasPlayerTakenOver(isPlaybackOngoing, playbackController.isStarting.value)) {
                promiseForegroundActive = false
                AppPresence.foregroundPromiseActive = false
            }
        }
        val keepForeground = startInForegroundRequired ||
            promiseForegroundActive ||
            backgroundIdleActive ||
            resumptionPending ||
            backgroundStartPending ||
            playbackController.isStarting.value
        super.onUpdateNotification(session, keepForeground)
        AppPresence.playerServiceInForeground = keepForeground || isPlaybackOngoing
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val fromFgsExtra = intent?.getBooleanExtra(EXTRA_STARTED_FOREGROUND, false) == true
        val bgMode = BackgroundStartMode.fromName(intent?.getStringExtra(EXTRA_BG_MODE))
        val bgSignal = intent?.getStringExtra(EXTRA_BG_SIGNAL).orEmpty().ifBlank { "bg" }
        var isDownWakeKey = false
        var handledLocally = false
        var clearedIdle = false
        if (bgMode != null) {
            backgroundStartPending = true
            if (bgMode != BackgroundStartMode.IDLE && backgroundIdleActive) {
                backgroundIdleActive = false
                clearedIdle = true
            }
            handledLocally = true
        }
        // On cold start without a loaded track, let PLAY/PLAY_PAUSE fall through to MediaLibraryService -> onPlaybackResumption
        if (intent?.action == Intent.ACTION_MEDIA_BUTTON) {
            val key = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            if (key != null) {
                if (backgroundIdleActive) {
                    backgroundIdleActive = false
                    clearedIdle = true
                }
                isDownWakeKey = key.action == KeyEvent.ACTION_DOWN && MediaButtonRules.shouldWakeStoppedService(key.keyCode)
                if (key.action == KeyEvent.ACTION_DOWN) {
                    journal.record(PlaybackJournal.Kind.MEDIA_KEY, detail = getString(R.string.journal_key_at_start, KeyEvent.keyCodeToString(key.keyCode)))
                }
                val action = MediaButtonRules.routeAction(key.keyCode)
                val deferToColdResumption = playbackController.currentTrack.value == null &&
                    (action == MediaButtonAction.PLAY || action == MediaButtonAction.PLAY_PAUSE)
                if (!deferToColdResumption) {
                    handledLocally = handleMediaKeyEvent(key)
                }
            }
        }
        // Pass null intent when already handled locally so Media3 does not dispatch the same media button twice.
        super.onStartCommand(if (handledLocally) null else intent, flags, startId)
        // Fulfill Android 8+ startForegroundService() contract synchronously inside onStartCommand()
        // right after super.onStartCommand() so Media3 sets resumptionPending before any watcher check.
        if (ForegroundPromiseRules.shouldPromoteImmediately(fromFgsExtra, Build.VERSION.SDK_INT, isDownWakeKey, isPlaybackOngoing, promiseForegroundActive)) {
            keepTheForegroundPromise(fromFgsExtra)
        } else if (clearedIdle && !isPlaybackOngoing) {
            promiseForegroundActive = true
            promiseWatchHandler.removeCallbacksAndMessages(null)
            promiseWatchHandler.postDelayed({ watchThePromise(PROMISE_WATCH_MS) }, PROMISE_STEP_MS)
        }
        if (bgMode != null) {
            if (fromFgsExtra && !promiseForegroundActive) {
                backgroundStartPending = false
            } else {
                handleBackgroundStart(bgMode, bgSignal)
            }
        }
        return START_NOT_STICKY
    }

    private fun handleBackgroundStart(mode: BackgroundStartMode, signal: String) {
        backgroundStartJob?.cancel()
        backgroundStartJob = serviceScope.launch {
            try {
                startBackgroundCoordinator.execute(
                    mode = mode,
                    signal = signal,
                    onIdleReady = { enterBackgroundIdleState() },
                    onStopService = { stopAfterRejectedBackgroundStart() }
                )
            } finally {
                if (backgroundStartJob === coroutineContext[Job]) {
                    backgroundStartPending = false
                }
            }
        }
    }

    @SuppressLint("InlinedApi")
    private fun enterBackgroundIdleState() {
        backgroundIdleActive = true
        val track = playbackController.currentTrack.value
        mediaLibrarySession?.let { session ->
            session.setMediaButtonPreferences(
                SessionButtons.buttonsFor(this, track, track != null && reactions.isLiked(track))
            )
        }
        if (isPlaybackOngoing) {
            backgroundIdleActive = false
            return
        }
        promiseWatchHandler.removeCallbacksAndMessages(null)
        val readyNote = buildIdleReadyNotification(track?.title)
        runCatching {
            ServiceCompat.startForeground(this, PROMISE_NOTIFICATION_ID, readyNote, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        }.onSuccess {
            promiseForegroundActive = false
            AppPresence.foregroundPromiseActive = false
            AppPresence.playerServiceInForeground = true
        }.onFailure { err ->
            backgroundIdleActive = false
            journal.record(PlaybackJournal.Kind.SERVICE, detail = "IDLE FGS note fail: ${err.javaClass.simpleName}")
            if (promiseForegroundActive) stopAfterRejectedBackgroundStart()
        }
    }

    private fun stopAfterRejectedBackgroundStart() {
        val wasForeground = promiseForegroundActive || backgroundIdleActive
        backgroundIdleActive = false
        backgroundStartPending = false
        promiseWatchHandler.removeCallbacksAndMessages(null)
        if (wasForeground) {
            promiseForegroundActive = false
            AppPresence.foregroundPromiseActive = false
            AppPresence.playerServiceInForeground = false
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
        stopSelf()
    }

    /**
     * Enters foreground immediately with a quiet notification so Android 8+ never throws RemoteServiceException
     * while the saved session is still resolving or resuming.
     */
    // ServiceCompat passes the type only where Android has it (10+); before that it is ignored
    @SuppressLint("InlinedApi")
    private fun keepTheForegroundPromise(fromFgsExtra: Boolean = false) {
        if (!fromFgsExtra && ForegroundPromiseRules.hasPlayerTakenOver(isPlaybackOngoing, playbackController.isStarting.value) && promiseForegroundActive) return
        val note = buildPromiseNotification()
        val result = runCatching {
            ServiceCompat.startForeground(this, PROMISE_NOTIFICATION_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        }
        result.onSuccess {
            promiseForegroundActive = true
            AppPresence.foregroundPromiseActive = true
            AppPresence.playerServiceInForeground = true
            journal.record(PlaybackJournal.Kind.SERVICE, detail = "FGS promise ok")
            promiseWatchHandler.removeCallbacksAndMessages(null)
            promiseWatchHandler.postDelayed({ watchThePromise(PROMISE_WATCH_MS) }, PROMISE_STEP_MS)
        }.onFailure { err ->
            promiseForegroundActive = false
            AppPresence.foregroundPromiseActive = false
            AppPresence.playerServiceInForeground = false
            Log.w(TAG, "Could not keep the foreground promise", err)
            com.korenskoy.yandexmusic.data.crash.CrashLog.recordNonFatal("MusicService.FGS", err)
            journal.record(PlaybackJournal.Kind.SERVICE, detail = "FGS promise fail: ${err.javaClass.simpleName}")
            stopSelf()
        }
    }

    /** Leaves the foreground of the quiet note: to the player's notification, or out when nothing plays. */
    private fun watchThePromise(leftMs: Long) {
        val playerTookOver = ForegroundPromiseRules.hasPlayerTakenOver(isPlaybackOngoing, playbackController.isStarting.value)
        val stillWorking = ForegroundPromiseRules.shouldKeepWaiting(resumptionPending || backgroundStartPending, playerRepository.isPlaying.value, playbackController.isStarting.value)
        if (playerTookOver) {
            // Shares DEFAULT_NOTIFICATION_ID (1001) with Media3's live notification — do not cancel it.
            promiseForegroundActive = false
            backgroundIdleActive = false
            AppPresence.foregroundPromiseActive = false
            AppPresence.playerServiceInForeground = isPlaybackOngoing
            return
        }
        if (backgroundIdleActive) return
        if (!stillWorking || leftMs <= 0) {
            promiseForegroundActive = false
            AppPresence.foregroundPromiseActive = false
            AppPresence.playerServiceInForeground = false
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        promiseWatchHandler.postDelayed({ watchThePromise(leftMs - PROMISE_STEP_MS) }, PROMISE_STEP_MS)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        playbackController.persistNow()
        val activePlayback = playerRepository.isPlaying.value || playbackController.isStarting.value
        val awaitingFocus = focus.resumeOnGain || focus.lostForAWhile
        if (!activePlayback && !awaitingFocus) {
            // Paused with no pending resumption: stop service while keeping saved session on disk.
            stopSelf()
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaLibrarySession
    }

    /** The first call lists what is already there: only later changes are news. */
    private var outputsKnown = false

    private val outputChanges = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (!outputsKnown) {
                outputsKnown = true
                return
            }
            addedDevices.filter(::isPersonalOutput).forEach { journal.record(PlaybackJournal.Kind.OUTPUT_CHANGED, detail = "подключён " + AudioOutputs.describe(it)) }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            removedDevices.filter(::isPersonalOutput).forEach { journal.record(PlaybackJournal.Kind.OUTPUT_CHANGED, detail = "отключён " + AudioOutputs.describe(it)) }
        }
    }

    /** Headphones, a speaker, a car: not the call channel of the same Bluetooth device. */
    private fun isPersonalOutput(device: AudioDeviceInfo) = AudioOutputs.isExternal(device) && device.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO

    override fun onDestroy() {
        if (playerRepository.isPlaying.value) {
            journal.record(PlaybackJournal.Kind.SERVICE, title = playbackController.currentTrack.value?.title, detail = "onDestroy while playing")
        }
        clearListener()
        eqCloseJob?.cancel()
        eqCloseJob = null
        callAndAssistantWatch?.stop()
        callAndAssistantWatch = null
        AppPresence.callActiveOrCooldownProvider = null
        AppPresence.mediaButtonHandler = null
        audioFocusBridge.detach()
        runCatching { audioManager?.unregisterAudioDeviceCallback(outputChanges) }
        promiseWatchHandler.removeCallbacksAndMessages(null)
        backgroundStartJob?.cancel()
        backgroundStartJob = null
        backgroundStartPending = false
        backgroundIdleActive = false
        promiseForegroundActive = false
        AppPresence.foregroundPromiseActive = false
        AppPresence.playerServiceInForeground = false
        focusHandler.removeCallbacksAndMessages(null)
        AppPresence.playerServiceRunning = false
        serviceScope.cancel()
        focus.abandon()
        equalizer.onAnnounced = {}
        equalizer.close()
        mediaLibrarySession?.run {
            removeSession(this)
            release()
            mediaLibrarySession = null
        }
        super.onDestroy()
    }

    companion object {
        const val PLAYBACK_CHANNEL_ID = "yandex_music_lite_playback_channel"
        const val EXTRA_STARTED_FOREGROUND = "com.korenskoy.yandexmusic.extra.STARTED_FOREGROUND"
        const val EXTRA_BG_MODE = "com.korenskoy.yandexmusic.extra.BG_MODE"
        const val EXTRA_BG_SIGNAL = "com.korenskoy.yandexmusic.extra.BG_SIGNAL"

        /** When to look who took the sound: at once it may not play yet; a navigator speaks within seconds. */
        private val SOUND_TAKER_WAITS_MS = longArrayOf(700L, 2_000L, 4_000L)

        private const val PROMISE_STEP_MS = 1_000L
        /** A resumption still not done after this is not coming. */
        private const val PROMISE_WATCH_MS = 30_000L
        private const val EQ_CLOSE_DELAY_MS = 2_500L
        private const val RECENT_DEVICE_PAUSE_WATCH_MS = 3_000L
        private const val PENDING_START_TTL_MS = 10_000L
        internal const val MAX_LIBRARY_PAGE_SIZE = 200
        internal const val PROMISE_NOTIFICATION_ID = DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID
        private const val TAG = "MusicService"
    }
}

@OptIn(UnstableApi::class)
private fun buildMediaLibrarySessionCallback(
    ownPackage: String,
    libraryTree: MediaLibraryTree,
    playbackController: PlaybackController,
    reactions: TrackReactions,
    serviceScope: CoroutineScope,
    handleMediaKeyEvent: (KeyEvent, String?) -> Boolean,
    libraryFuture: (suspend () -> LibraryResult<ImmutableList<MediaItem>>) -> ListenableFuture<LibraryResult<ImmutableList<MediaItem>>>,
    itemFuture: (suspend () -> LibraryResult<MediaItem>) -> ListenableFuture<LibraryResult<MediaItem>>,
    onPendingStart: (() -> Unit) -> Unit,
    onResumptionPendingChanged: (Boolean) -> Unit
): MediaLibraryService.MediaLibrarySession.Callback = object : MediaLibraryService.MediaLibrarySession.Callback {
    override fun onConnect(
        session: MediaSession,
        controller: MediaSession.ControllerInfo
    ): MediaSession.ConnectionResult = buildSessionConnectionResult(session, controller, ownPackage)

    override fun onMediaButtonEvent(
        session: MediaSession,
        controllerInfo: MediaSession.ControllerInfo,
        mediaButtonEvent: Intent
    ): Boolean {
        val keyEvent = IntentCompat.getParcelableExtra(mediaButtonEvent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            ?: return super.onMediaButtonEvent(session, controllerInfo, mediaButtonEvent)
        if (keyEvent.keyCode == KeyEvent.KEYCODE_HEADSETHOOK) {
            return super.onMediaButtonEvent(session, controllerInfo, mediaButtonEvent)
        }
        return if (handleMediaKeyEvent(keyEvent, controllerInfo.packageName)) {
            true
        } else {
            super.onMediaButtonEvent(session, controllerInfo, mediaButtonEvent)
        }
    }

    override fun onGetLibraryRoot(
        session: MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: MediaLibraryService.LibraryParams?
    ): ListenableFuture<LibraryResult<MediaItem>> =
        Futures.immediateFuture(LibraryResult.ofItem(libraryTree.root(), params))

    override fun onGetChildren(
        session: MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: MediaLibraryService.LibraryParams?
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = libraryFuture {
        if (playbackController.isPlusBlocked()) {
            return@libraryFuture LibraryResult.ofError(SessionError.ERROR_SESSION_PREMIUM_ACCOUNT_REQUIRED)
        }
        val children = libraryTree.children(parentId)
            ?: return@libraryFuture LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
        val safePage = page.coerceAtLeast(0).toLong()
        val safeSize = pageSize.coerceIn(1, MusicService.MAX_LIBRARY_PAGE_SIZE).toLong()
        val from = (safePage * safeSize).coerceAtMost(children.size.toLong()).toInt()
        val to = (from.toLong() + safeSize).coerceAtMost(children.size.toLong()).toInt()
        LibraryResult.ofItemList(children.subList(from, to), params)
    }

    override fun onGetItem(
        session: MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        mediaId: String
    ): ListenableFuture<LibraryResult<MediaItem>> = itemFuture {
        libraryTree.item(mediaId)?.let { LibraryResult.ofItem(it, null) }
            ?: LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
    }

    override fun onSetMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
        val index = if (startIndex in mediaItems.indices) startIndex else 0
        serviceScope.launch {
            try {
                if (playbackController.isPlusBlocked()) {
                    future.setException(IllegalStateException("Yandex Plus required"))
                    return@launch
                }
                val picked = mediaItems.getOrNull(index)
                val start = libraryTree.startAction(picked?.mediaId.orEmpty(), picked?.requestMetadata?.searchQuery)
                if (start != null) {
                    onPendingStart(start)
                    future.set(MediaSession.MediaItemsWithStartPosition(mediaItems, index, startPositionMs))
                } else {
                    future.setException(UnsupportedOperationException("Unknown media item"))
                }
            } catch (e: CancellationException) {
                future.cancel(false)
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                Log.e("MusicService", "onSetMediaItems failed", e)
                future.setException(e)
            }
        }
        return future
    }

    override fun onCustomCommand(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        customCommand: SessionCommand,
        args: Bundle
    ): ListenableFuture<SessionResult> {
        val track = playbackController.currentTrack.value
            ?: return Futures.immediateFuture(SessionResult(SessionError.ERROR_INVALID_STATE))
        val action = customCommand.customAction
        when {
            SessionButtons.isHeart(action) -> reactions.toggleLike(track)
            action == SessionButtons.DISLIKE.customAction -> reactions.dislike(track)
            else -> return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
        }
        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }

    override fun onPlaybackResumption(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        isForPlayback: Boolean
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
        onResumptionPendingChanged(true)
        serviceScope.launch {
            try {
                val resumable = try {
                    playbackController.prepareResumption(startPlayback = isForPlayback)
                } finally {
                    onResumptionPendingChanged(false)
                }
                if (resumable == null) {
                    future.setException(UnsupportedOperationException("No saved session to resume"))
                } else {
                    future.set(MediaSession.MediaItemsWithStartPosition(listOf(resumable.first), 0, resumable.second))
                }
            } catch (e: CancellationException) {
                future.cancel(false)
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                Log.e("MusicService", "onPlaybackResumption failed", e)
                future.setException(e)
            }
        }
        return future
    }
}

private fun android.content.Context.observeLegacyMediaBroadcasts(
    scope: CoroutineScope,
    playbackController: PlaybackController,
    playerRepository: PlayerRepository
) {
    var lastBroadcastTrackId: String? = null
    scope.launch {
        combine(playbackController.currentTrack, playerRepository.isPlaying) { track, playing -> track to playing }
            .distinctUntilChanged()
            .collect { (track, playing) ->
                if (track != null) {
                    val action = if (track.idString != lastBroadcastTrackId) {
                        lastBroadcastTrackId = track.idString
                        "com.android.music.metachanged"
                    } else {
                        "com.android.music.playstatechanged"
                    }
                    sendLegacyMediaBroadcast(action, track, playing, playerRepository.progress.value)
                    if (action == "com.android.music.metachanged") {
                        sendLegacyMediaBroadcast("com.android.music.playstatechanged", track, playing, playerRepository.progress.value)
                    }
                }
            }
    }
}

private fun android.content.Context.dispatchMediaKeyAction(
    action: MediaButtonAction,
    sourceLabel: String,
    playbackController: PlaybackController,
    playerRepository: PlayerRepository,
    journal: PlaybackJournal,
    focus: FocusPolicy,
    equalizer: SystemEqualizer,
    startPendingOrPlay: () -> Unit,
    handlePauseCommand: (String?) -> Unit,
    clearPendingStart: () -> Unit
): Boolean {
    val title = playbackController.currentTrack.value?.title
    when (action) {
        MediaButtonAction.PLAY -> {
            journal.record(PlaybackJournal.Kind.MEDIA_KEY, title = title, detail = listOfNotNull(getString(R.string.journal_key_play), sourceLabel).joinToString(" · "))
            startPendingOrPlay()
        }
        MediaButtonAction.PAUSE -> {
            journal.record(PlaybackJournal.Kind.MEDIA_KEY, title = title, detail = listOfNotNull(getString(R.string.journal_key_pause), sourceLabel).joinToString(" · "))
            handlePauseCommand(sourceLabel)
        }
        MediaButtonAction.PLAY_PAUSE -> {
            if (MediaButtonRules.shouldToggleToPause(playerRepository.isPlaying.value, playbackController.isStarting.value)) {
                journal.record(PlaybackJournal.Kind.MEDIA_KEY, title = title, detail = listOfNotNull(getString(R.string.journal_key_pause), sourceLabel).joinToString(" · "))
                handlePauseCommand(sourceLabel)
            } else {
                journal.record(PlaybackJournal.Kind.MEDIA_KEY, title = title, detail = listOfNotNull(getString(R.string.journal_key_play), sourceLabel).joinToString(" · "))
                startPendingOrPlay()
            }
        }
        MediaButtonAction.STOP -> {
            journal.record(PlaybackJournal.Kind.MEDIA_KEY, title = title, detail = listOfNotNull(getString(R.string.journal_key_pause), sourceLabel).joinToString(" · "))
            clearPendingStart()
            if (playerRepository.isPlaying.value || playbackController.isStarting.value) {
                journal.recordExplicitStop(StopCause.USER_DEVICE, title, sourceLabel)
            }
            playbackController.pause(StopCause.USER_DEVICE, sourceLabel)
            playerRepository.stop()
            focus.abandon()
            equalizer.close()
            playbackController.persistNow()
        }
        MediaButtonAction.NEXT -> {
            journal.record(PlaybackJournal.Kind.MEDIA_KEY, title = title, detail = listOfNotNull(getString(R.string.journal_key_next), sourceLabel).joinToString(" · "))
            playbackController.playNext()
        }
        MediaButtonAction.PREVIOUS -> {
            journal.record(PlaybackJournal.Kind.MEDIA_KEY, title = title, detail = listOfNotNull(getString(R.string.journal_key_prev), sourceLabel).joinToString(" · "))
            playbackController.playPrev()
        }
        MediaButtonAction.IGNORE -> return false
    }
    return true
}

@OptIn(UnstableApi::class)
private fun android.content.Context.recordSessionKey(
    session: MediaLibraryService.MediaLibrarySession?,
    ownPackage: String,
    what: Int,
    journal: PlaybackJournal,
    title: String?
) {
    val controller = session?.controllerForCurrentRequest
    val viaButtonsOrShade = controller != null && session.isMediaNotificationController(controller)
    if (controller?.packageName == ownPackage && !viaButtonsOrShade) return
    val from = if (viaButtonsOrShade) getString(R.string.journal_key_buttons) else controller?.packageName
    journal.record(PlaybackJournal.Kind.MEDIA_KEY, title = title, detail = listOfNotNull(getString(what), from).joinToString(" · "))
}

@OptIn(UnstableApi::class)
private fun <T : Any> runLibraryFuture(
    scope: CoroutineScope,
    block: suspend () -> LibraryResult<T>
): ListenableFuture<LibraryResult<T>> {
    val future = SettableFuture.create<LibraryResult<T>>()
    scope.launch(Dispatchers.IO) {
        try {
            future.set(block())
        } catch (e: CancellationException) {
            future.cancel(false)
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            Log.e("MusicService", "Browse request failed", e)
            future.set(LibraryResult.ofError(SessionError.ERROR_UNKNOWN))
        }
    }
    return future
}

private fun resolveSoundTaker(am: AudioManager?): String {
    if (am == null) return SoundTaker.APP
    val mode = am.mode
    if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE) return SoundTaker.CALL
    if (mode == AudioManager.MODE_IN_COMMUNICATION) return SoundTaker.VOICE_CHAT
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return SoundTaker.APP
    val usages = runCatching { am.activePlaybackConfigurations.map { it.audioAttributes.usage } }.getOrDefault(emptyList())
    return SoundTaker.byUsages(usages)
}

@OptIn(UnstableApi::class)
private fun buildSessionConnectionResult(
    session: MediaSession,
    controller: MediaSession.ControllerInfo,
    ownPackage: String
): MediaSession.ConnectionResult {
    if (controller.isTrusted || controller.packageName == ownPackage || isAllowedCarHost(controller.packageName)) {
        val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
            .add(SessionButtons.LIKE)
            .add(SessionButtons.LIKED)
            .add(SessionButtons.DISLIKE)
            .build()
        return MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
            .setAvailableSessionCommands(commands)
            .build()
    }
    val transportOnly = Player.Commands.Builder()
        .addAll(
            Player.COMMAND_PLAY_PAUSE,
            Player.COMMAND_STOP,
            Player.COMMAND_PREPARE,
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_METADATA,
            Player.COMMAND_GET_TIMELINE
        )
        .build()
    return MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
        .setAvailablePlayerCommands(transportOnly)
        .setAvailableSessionCommands(SessionCommands.EMPTY)
        .build()
}

private val CAR_HOSTS = setOf("com.google.android.projection.gearhead", "com.android.car.media")
private val CAR_HOST_PREFIXES = listOf("com.syu.", "com.fyt.", "com.teyes.", "com.dudu.", "com.ts.", "com.tw.")

private fun isAllowedCarHost(pkg: String?): Boolean {
    if (pkg.isNullOrBlank()) return false
    return pkg in CAR_HOSTS || CAR_HOST_PREFIXES.any { pkg.startsWith(it) }
}

private fun focusChangeName(change: Int): String = when (change) {
    AudioManager.AUDIOFOCUS_GAIN -> "GAIN"
    AudioManager.AUDIOFOCUS_LOSS -> "LOSS"
    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> "LOSS_TRANSIENT"
    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> "CAN_DUCK"
    else -> "FOCUS_$change"
}

private fun focusResultName(result: Int): String = when (result) {
    AudioManager.AUDIOFOCUS_REQUEST_FAILED -> "FAILED"
    AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> "DELAYED"
    else -> result.toString()
}

private fun android.content.Context.sendLegacyMediaBroadcast(
    action: String,
    track: TrackDetailsDto,
    playing: Boolean,
    positionMs: Long
) {
    runCatching {
        val intent = Intent(action).apply {
            putExtra("id", track.idString.toLongOrNull() ?: track.idString.hashCode().toLong())
            putExtra("artist", track.artists.joinToString { it.name ?: "" }.ifBlank { "Unknown Artist" })
            putExtra("album", track.albums.firstOrNull()?.title.orEmpty())
            putExtra("track", track.title.orEmpty())
            putExtra("duration", track.durationMs ?: 0L)
            putExtra("position", positionMs)
            putExtra("playing", playing)
            putExtra("isplaying", playing)
            putExtra("package", packageName)
            putExtra("packageName", packageName)
        }
        sendBroadcast(intent)
    }
}

private fun android.content.Context.buildIdleReadyNotification(trackTitle: String?) =
    NotificationCompat.Builder(this, MusicService.PLAYBACK_CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(trackTitle ?: getString(R.string.app_name))
        .setContentText(getString(R.string.notification_bg_ready))
        .setContentIntent(
            PendingIntent.getActivity(
                this,
                MusicService.PROMISE_NOTIFICATION_ID,
                Intent(this, com.korenskoy.yandexmusic.MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setSilent(true)
        .build()

private fun android.content.Context.buildPromiseNotification() =
    NotificationCompat.Builder(this, MusicService.PLAYBACK_CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(getString(R.string.notification_preparing))
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setSilent(true)
        .build()

@OptIn(UnstableApi::class)
private fun buildMusicForwardingPlayer(
    activePlayer: Player,
    playbackController: PlaybackController,
    playerRepository: PlayerRepository,
    journal: PlaybackJournal,
    focus: FocusPolicy,
    equalizer: SystemEqualizer,
    noteKey: (Int) -> Unit,
    startPendingOrPlay: () -> Unit,
    clearPendingStart: () -> Unit,
    currentControllerPackage: () -> String?,
    handlePauseCommand: (String?) -> Unit,
    logExternalVolumeChange: (String) -> Unit
): ForwardingPlayer = object : ForwardingPlayer(activePlayer) {
    override fun getAvailableCommands(): Player.Commands =
        super.getAvailableCommands().buildUpon()
            .add(Player.COMMAND_PLAY_PAUSE)
            .add(Player.COMMAND_STOP)
            .add(Player.COMMAND_SEEK_TO_NEXT)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS)
            .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .add(Player.COMMAND_SET_REPEAT_MODE)
            .add(Player.COMMAND_SET_SHUFFLE_MODE)
            .build()

    override fun isCommandAvailable(command: Int): Boolean =
        availableCommands.contains(command)

    override fun getPlayWhenReady(): Boolean =
        super.getPlayWhenReady() || playbackController.isStarting.value || playerRepository.isAwaitingIncoming

    override fun isPlaying(): Boolean =
        super.isPlaying() || playerRepository.isAwaitingIncoming

    override fun play() {
        noteKey(R.string.journal_key_play)
        startPendingOrPlay()
    }
    override fun pause() {
        noteKey(R.string.journal_key_pause)
        handlePauseCommand(currentControllerPackage())
    }
    override fun stop() {
        noteKey(R.string.journal_key_pause)
        clearPendingStart()
        val pkg = currentControllerPackage()
        if (playerRepository.isPlaying.value || playbackController.isStarting.value) {
            journal.recordExplicitStop(StopCause.USER_DEVICE, playbackController.currentTrack.value?.title, pkg)
        }
        // Car head units (e.g. Voyah Free, Issue #46) send TransportControls.stop() when locking/leaving the car.
        playbackController.pause(StopCause.USER_DEVICE, pkg)
        playerRepository.stop()
        focus.abandon()
        equalizer.close()
        playbackController.persistNow()
    }
    override fun getShuffleModeEnabled(): Boolean = playbackController.shuffled.value
    override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) {
        val track = playbackController.currentTrack.value
        val supports = PlaybackQueue.supportsRepeatAndShuffle(playbackController.currentSource.value, track?.isRadio == true)
        if (supports && shuffleModeEnabled != playbackController.shuffled.value) {
            playbackController.toggleShuffle()
        }
    }
    override fun getRepeatMode(): Int = when (playbackController.repeatMode.value) {
        RepeatMode.OFF -> Player.REPEAT_MODE_OFF
        RepeatMode.ALL -> Player.REPEAT_MODE_ALL
        RepeatMode.ONE -> Player.REPEAT_MODE_ONE
    }
    override fun setRepeatMode(repeatMode: Int) {
        val track = playbackController.currentTrack.value
        if (!PlaybackQueue.supportsRepeatAndShuffle(playbackController.currentSource.value, track?.isRadio == true)) return
        val mode = when (repeatMode) {
            Player.REPEAT_MODE_ONE -> RepeatMode.ONE
            Player.REPEAT_MODE_ALL -> RepeatMode.ALL
            else -> RepeatMode.OFF
        }
        playbackController.setRepeatMode(mode)
    }
    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (playWhenReady) {
            noteKey(R.string.journal_key_play)
            startPendingOrPlay()
        } else {
            pause()
        }
    }
    override fun prepare() {
        // A failed/idle stream is re-resolved by the controller on play()
    }
    // The queue belongs to PlaybackController; external controllers (resumption, system UI)
    // must not replace the loaded stream with metadata-only items.
    override fun setMediaItem(mediaItem: MediaItem) = Unit
    override fun setMediaItem(mediaItem: MediaItem, startPositionMs: Long) = Unit
    override fun setMediaItem(mediaItem: MediaItem, resetPosition: Boolean) = Unit
    override fun setMediaItems(mediaItems: MutableList<MediaItem>) = Unit
    override fun setMediaItems(mediaItems: MutableList<MediaItem>, resetPosition: Boolean) = Unit
    override fun setMediaItems(mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long) = Unit
    override fun seekTo(positionMs: Long) {
        playbackController.seekTo(positionMs)
    }
    override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
        playbackController.seekTo(positionMs)
    }
    override fun seekToNext() {
        noteKey(R.string.journal_key_next)
        playbackController.playNext()
    }
    override fun seekToPrevious() {
        noteKey(R.string.journal_key_prev)
        playbackController.playPrev()
    }
    override fun seekToNextMediaItem() {
        seekToNext()
    }
    override fun setVolume(volume: Float) {
        if (MusicServiceFocusRules.shouldLogExternalVolume(volume)) {
            logExternalVolumeChange("setVolume=$volume")
        }
        super.setVolume(volume)
    }
    @Suppress("OVERRIDE_DEPRECATION")
    override fun setDeviceVolume(volume: Int) {
        if (volume <= 0) logExternalVolumeChange("setDeviceVolume=$volume")
        @Suppress("DEPRECATION")
        super.setDeviceVolume(volume)
    }
    override fun setDeviceVolume(volume: Int, flags: Int) {
        if (volume <= 0) logExternalVolumeChange("setDeviceVolume=$volume flags=$flags")
        super.setDeviceVolume(volume, flags)
    }
    @Suppress("OVERRIDE_DEPRECATION")
    override fun setDeviceMuted(muted: Boolean) {
        if (muted) logExternalVolumeChange("setDeviceMuted=true")
        @Suppress("DEPRECATION")
        super.setDeviceMuted(muted)
    }
    override fun setDeviceMuted(muted: Boolean, flags: Int) {
        if (muted) logExternalVolumeChange("setDeviceMuted=true flags=$flags")
        super.setDeviceMuted(muted, flags)
    }
    override fun seekToPreviousMediaItem() {
        seekToPrevious()
    }
}
