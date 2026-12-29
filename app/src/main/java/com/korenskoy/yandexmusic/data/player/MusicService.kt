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
import kotlinx.coroutines.flow.first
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
    fun ownsWatch(startId: Int, latestStartId: Int, promiseActive: Boolean): Boolean =
        promiseActive && startId == latestStartId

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
    private var callAndAssistantWatch: CallAndAssistantWatch? = null

    private var diagnostics: FocusDiagnostics? = null
    private val mediaFocus = Media3PlaybackFocus(this, ::onMediaFocusChanged)

    private val focus: FocusPolicy = FocusPolicy(object : FocusPolicy.Actions {
        private var interruptedRevision: Long? = null

        override fun onDecision(decision: FocusDecision) = journal.focusTrace.decision(decision)

        override fun request(): Int = mediaFocus.request().also { result ->
            diagnostics?.signal(FocusEvent.REQUEST, result)
            if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                journal.record(
                    PlaybackJournal.Kind.FOCUS,
                    detail = "REQ_${focusResultName(result)} · ${callAndAssistantWatch?.diagnosticSnapshot().orEmpty()}"
                )
            }
        }

        override fun abandon() {
            interruptedRevision = null
            mediaFocus.abandon()
            diagnostics?.signal(FocusEvent.RELEASE)
        }

        override fun canResume(): Boolean {
            val blocked = when {
                audioFocusBridge.headUnitAsleep -> FocusEvent.BLOCK_SLEEP
                playbackController.mediaMute.muted -> FocusEvent.BLOCK_MUTE
                interruptedRevision != null && interruptedRevision != playbackController.playbackRequestRevision ->
                    FocusEvent.BLOCK_REPLACED
                else -> return true
            }
            diagnostics?.signal(blocked)
            return false
        }

        override fun wantsToPlay(): Boolean = hasPlaybackIntent()
        override fun hasPendingStart(): Boolean = playbackController.hasPendingStartForFocusLoss()
        override fun wasRecentlyInterruptedByOutput(): Boolean = journal.lastPause()?.let {
            it.cause == StopCause.OUTPUT_GONE && (System.currentTimeMillis() - it.atMs) <= 4_000L
        } == true
        override fun pause(cause: StopCause) {
            // All three focus causes pause silently without emitting a listener command.
            val ticket = playbackController.pauseForFocus(cause, silent = true)
            if (cause == StopCause.FOCUS_LOST) {
                interruptedRevision = null
                playerRepository.dropStandby()
                equalizer.close()
            } else {
                interruptedRevision = playbackController.playbackRequestRevision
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
                journal.amendPause(ticket, who)
            }
        }
        override fun resume() {
            interruptedRevision = null
            playbackController.play()
            equalizer.announce(force = false)
        }
        override fun duck(on: Boolean) = playerRepository.setDucked(on)
    })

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
    private var muteObserverRegistered = false

    // OEM broadcasts contain vendor-specific extras. Trust only the system music stream state.
    private val muteObserver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: Intent) {
            if (intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", AudioManager.STREAM_MUSIC) !=
                AudioManager.STREAM_MUSIC
            ) return
            refreshMediaMute()
        }
    }

    private fun refreshMediaMute() {
        val muted = runCatching { audioManager?.isStreamMute(AudioManager.STREAM_MUSIC) }.getOrNull() ?: return
        diagnostics?.levels()
        if (playbackController.mediaMute.muted != muted) {
            playbackController.onMediaMute(muted, diagnostics?.frame())
        }
    }

    private val transport = SessionTransport(
        service = this,
        serviceScope = serviceScope,
        focus = focus,
        currentSession = { mediaLibrarySession },
        cancelFocusAbandon = { focusAbandonJob?.cancel() },
        traceStart = { traceStart(it) }
    )

    @Volatile
    private var promiseForegroundActive = false
    private var latestStartId = 0
    private val serviceInstance = SystemClock.elapsedRealtimeNanos().toString(36)
    private var soundTrace: Job? = null

    private fun traceStart(event: String, startId: Int = latestStartId) {
        journal.record(
            PlaybackJournal.Kind.SERVICE,
            detail = "FGS instance=$serviceInstance startId=$startId t=${SystemClock.elapsedRealtime()} $event"
        )
    }

    private val promiseWatchHandler = Handler(Looper.getMainLooper())
    private val focusHandler = Handler(Looper.getMainLooper())

    private fun onMediaFocusChanged(focusChange: Int) {
        diagnostics?.focusChanged(focusChange)
        // A very short call may have started since the last pre-Android 12 mode poll.
        if (focusChange == AudioManager.AUDIOFOCUS_GAIN) callAndAssistantWatch?.refreshAudioMode()
        journal.record(
            PlaybackJournal.Kind.FOCUS,
            detail = "${focusChangeName(focusChange)} · ${callAndAssistantWatch?.diagnosticSnapshot().orEmpty()}"
        )
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS || focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            playbackController.mediaMute.cancelResume()
        }
        val wasDucked = focus.isDucked
        focus.onFocusChange(focusChange)
        if (wasDucked != focus.isDucked) diagnostics?.signal(FocusEvent.LEVEL)
        // The alert or the call is over: an equalizer that lost the session gets it back (skip simple duck exits)
        val gainedAfterInterrupt = focusChange == AudioManager.AUDIOFOCUS_GAIN && !focus.lastGainWasFromDuckOnly
        if (gainedAfterInterrupt && focus.hasFocus && playerRepository.isPlaying.value) {
            equalizer.announce(force = false)
        }
    }

    override fun onCreate() {
        super.onCreate()
        traceStart("created")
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
                transport.handleMediaKeyEvent(event, "media_button")
            } else {
                focusHandler.post { transport.handleMediaKeyEvent(event, "media_button") }
                true
            }
        }
        audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager
        muteObserverRegistered = runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                this, muteObserver,
                android.content.IntentFilter("android.media.STREAM_MUTE_CHANGED_ACTION").apply {
                    addAction("android.media.VOLUME_CHANGED_ACTION")
                },
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }.isSuccess
        refreshMediaMute()
        val watch = CallAndAssistantWatch(
            context = applicationContext,
            audioManager = audioManager,
            scope = serviceScope,
            ownSessionIdProvider = { equalizer.audioSessionId },
            isOwnVoiceListening = { voiceListeningState.isOwnVoiceListening },
            shouldWatch = { playerRepository.isPlaying.value || playbackController.isStarting.value || focus.isDucked },
            shouldWatchRecentlyPaused = { focus.lostForAWhile || focus.resumeOnGain || playbackController.mediaMute.muted },
            onInterruptStarted = { isAssistantOnly ->
                diagnostics?.signal(if (isAssistantOnly) FocusEvent.ASSISTANT_OBSERVED else FocusEvent.CALL_OBSERVED)
                val tag = if (isAssistantOnly) "ASSISTANT_OBSERVED" else "CALL_OBSERVED"
                journal.record(PlaybackJournal.Kind.FOCUS, detail = "$tag · ${callAndAssistantWatch?.diagnosticSnapshot().orEmpty()}")
                if (!isAssistantOnly) {
                    playbackController.mediaMute.cancelResume()
                    focus.onCallRouteChanged(true)
                }
            },
            onInterruptEnded = { isAssistantOnly, _ ->
                diagnostics?.signal(if (isAssistantOnly) FocusEvent.ASSISTANT_END else FocusEvent.CALL_END)
                val tag = if (isAssistantOnly) "ASSISTANT_END" else "CALL_END"
                journal.record(PlaybackJournal.Kind.FOCUS, detail = "$tag · ${callAndAssistantWatch?.diagnosticSnapshot().orEmpty()}")
                if (!isAssistantOnly) focus.onCallRouteChanged(false)
            }
        ).also { callAndAssistantWatch = it }
        diagnostics = FocusDiagnostics(journal.focusTrace, serviceScope, playerRepository, playbackController, audioManager, watch)
        diagnostics?.levels()
        diagnostics?.devices()
        watch.onPromptChanged = { event ->
            if (playerRepository.isPlaying.value || playbackController.isStarting.value || journal.focusTrace.active()) {
                diagnostics?.signal(event)
            }
        }
        watch.start()
        AppPresence.callActiveOrCooldownProvider = { watch.isCallActiveOrCooldown() }
        audioFocusBridge.onSleepBlocked = { diagnostics?.signal(FocusEvent.BLOCK_SLEEP) }
        audioFocusBridge.attach(
            requestBeforePlay = {
                focus.requestBeforePlay().also { granted -> if (granted) diagnostics?.start() }
            },
            releaseNow = {
                diagnostics?.signal(FocusEvent.SLEEP)
                transport.cancelButtonRestore()
                transport.rememberSelection(null)
                focusAbandonJob?.cancel()
                playerRepository.dropStandby()
                focus.abandon()
                equalizer.close()
            },
            onAudioTrackReady = {
                if (playerRepository.isPlaying.value) {
                    equalizer.announce(force = false)
                }
            },
            isScoActive = watch::isScoConnected,
            onCallBlocked = {
                diagnostics?.signal(FocusEvent.CALL_BLOCKED)
                watch.refreshAudioMode()
                if (watch.isCallActive()) focus.onCallRouteChanged(true)
            }
        )
        // Headphones, a speaker or a car coming and going while the music plays: the journal tells when
        runCatching { audioManager?.registerAudioDeviceCallback(outputChanges, Handler(Looper.getMainLooper())) }

        // Explicit user/device/sleep pause releases system audio focus immediately instead of waiting 600 ms.
        serviceScope.launch {
            playbackController.listenerPauses.collect {
                focusAbandonJob?.cancel()
                focus.onListenerPause()
            }
        }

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
                    // A queued true emission can arrive after a permanent loss cancelled the start.
                    val stillActive = playerRepository.isPlaying.value || playbackController.isStarting.value
                    val active = wantsSound && stillActive && !audioFocusBridge.headUnitAsleep
                    watch.onPlaybackActivity(active)
                    if (active) {
                        callAndAssistantWatch?.captureMicBaseline()
                        focus.onWantsToPlay(true)
                    } else {
                        focusAbandonJob = serviceScope.launch {
                            delay(600L)
                            // Stay subscribed to LOSS through the bounded radio backoff. Never request focus here.
                            playbackController.awaitRadioReconnect()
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
                transport.rememberSelection(null)
            }
        }

        // The silent incoming slot was already paused. ExoPlayer sends no second pause
        // event when the virtual playing state ends, so refresh the existing session.
        serviceScope.launch {
            playerRepository.pausedHandoffs.collect { slot ->
                if (slot !== playerRepository.activePlayerState.value) return@collect
                if (slot.playWhenReady || playerRepository.isPlaying.value || playbackController.isStarting.value) return@collect
                mediaLibrarySession?.player = transport.createForwardingPlayer(slot)
            }
        }

        // The active player may be replaced after Play, invalidating the original position samples.
        serviceScope.launch {
            combine(playerRepository.currentTrackId, playerRepository.isPlaying) { _, playing -> playing }
                .collect { if (it) diagnostics?.start(observed = true) }
        }

        // A StateFlow collector can resume after the outgoing slot has already sent STATE_NONE.
        playerRepository.onSessionPlayerChanged = { slot ->
            mediaLibrarySession?.player = transport.createForwardingPlayer(slot)
            if (slot.playWhenReady) diagnostics?.start(observed = true)
        }
    }

    /**
     * What took the sound, as far as Android tells another app: a call, a voice chat, a navigator, an assistant,
     * a notification or an alarm, a game; otherwise some other app with sound.
     */
    private fun soundTakenBy(): String = resolveSoundTaker(audioManager)

    private fun setupMediaSession(forwardingPlayer: ForwardingPlayer = transport.createForwardingPlayer(playerRepository.getPlayer())) {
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
            handleMediaKeyEvent = transport::handleMediaKeyEvent,
            libraryFuture = ::libraryFuture,
            itemFuture = ::libraryFuture,
            onPendingStart = transport::rememberSelection,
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
                if (promiseForegroundActive) traceStart("Media3 takeover (notification)")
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
        latestStartId = startId
        val received = SystemClock.elapsedRealtime()
        val fromFgsExtra = intent?.getBooleanExtra(EXTRA_STARTED_FOREGROUND, false) == true
        val bgMode = BackgroundStartMode.fromName(intent?.getStringExtra(EXTRA_BG_MODE))
        val key = if (intent?.action == Intent.ACTION_MEDIA_BUTTON && bgMode == null) {
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        } else null
        val down = key?.action == KeyEvent.ACTION_DOWN
        val wake = key != null && down && MediaButtonRules.shouldWakeStoppedService(key.keyCode)
        val clearedIdle = backgroundIdleActive && (down || (bgMode != null && bgMode != BackgroundStartMode.IDLE))
        if (clearedIdle) backgroundIdleActive = false

        // No key processing, session restoration or Media3 callback may precede the FGS acknowledgement.
        if (ForegroundPromiseRules.shouldPromoteImmediately(fromFgsExtra, Build.VERSION.SDK_INT, wake, isPlaybackOngoing, promiseForegroundActive)) {
            if (!keepTheForegroundPromise(startId)) return START_NOT_STICKY
        } else if (clearedIdle && !isPlaybackOngoing) {
            promiseForegroundActive = true
            AppPresence.foregroundPromiseActive = true
        }
        if (promiseForegroundActive) armPromiseWatch(startId)

        if (key != null || fromFgsExtra || bgMode != null) {
            val sent = intent?.getLongExtra(EXTRA_BUTTON_RECEIVED_MS, received) ?: received
            traceStart("received=$received sent=$sent key=${key?.keyCode} action=${key?.action} fgs=$fromFgsExtra")
        }
        var handledLocally = bgMode != null
        if (key != null) {
            if (down) {
                journal.record(PlaybackJournal.Kind.MEDIA_KEY, detail = getString(R.string.journal_key_at_start, KeyEvent.keyCodeToString(key.keyCode)))
            }
            handledLocally = transport.handleMediaKeyEvent(key)
        }
        // Consume a locally handled command exactly once, including a cold PLAY.
        super.onStartCommand(if (handledLocally) null else intent, flags, startId)
        if (bgMode != null) {
            transport.cancelButtonRestore()
            val bgSignal = intent?.getStringExtra(EXTRA_BG_SIGNAL).orEmpty().ifBlank { "bg" }
            backgroundStartPending = true
            handleBackgroundStart(bgMode, bgSignal)
        }
        return START_NOT_STICKY
    }

    private fun armPromiseWatch(startId: Int) {
        promiseWatchHandler.removeCallbacksAndMessages(null)
        val deadline = SystemClock.elapsedRealtime() + PROMISE_WATCH_MS
        promiseWatchHandler.postDelayed({ watchThePromise(startId, deadline) }, PROMISE_STEP_MS)
        soundTrace?.cancel()
        soundTrace = serviceScope.launch {
            playerRepository.soundingTrackId.first { it != null }
            traceStart("audio rendered", startId)
        }
    }

    private fun handleBackgroundStart(mode: BackgroundStartMode, signal: String) {
        val startId = latestStartId
        backgroundStartJob?.cancel()
        backgroundStartJob = serviceScope.launch {
            try {
                startBackgroundCoordinator.execute(
                    mode = mode,
                    signal = signal,
                    onIdleReady = { if (latestStartId == startId) enterBackgroundIdleState() },
                    onStopService = { if (latestStartId == startId) stopAfterRejectedBackgroundStart() }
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
        soundTrace?.cancel()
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
        finishStart(latestStartId, wasForeground, "rejected")
    }

    private fun finishStart(startId: Int, removeNotification: Boolean, reason: String) {
        // Android may already have queued a newer start which has not reached onStartCommand.
        // Never tear down its service or shared notification from an earlier timer.
        if (startId != latestStartId || !stopSelfResult(startId)) {
            traceStart("stop skipped: newer start", startId)
            return
        }
        traceStart("stopSelfResult accepted: $reason", startId)
        backgroundIdleActive = false
        backgroundStartPending = false
        promiseWatchHandler.removeCallbacksAndMessages(null)
        soundTrace?.cancel()
        backgroundStartJob?.cancel()
        transport.finishButtonRestore()
        if (removeNotification) {
            promiseForegroundActive = false
            AppPresence.foregroundPromiseActive = false
            AppPresence.playerServiceInForeground = false
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            traceStart("stopForeground", startId)
        }
    }

    @SuppressLint("InlinedApi")
    private fun keepTheForegroundPromise(startId: Int): Boolean {
        val calledAt = SystemClock.elapsedRealtime()
        val result = runCatching {
            val note = buildPromiseNotification()
            ServiceCompat.startForeground(this, PROMISE_NOTIFICATION_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        }
        result.onSuccess {
            promiseForegroundActive = true
            AppPresence.foregroundPromiseActive = true
            AppPresence.playerServiceInForeground = true
            traceStart("startForeground called=$calledAt returned notification=$PROMISE_NOTIFICATION_ID")
        }.onFailure { err ->
            Log.w(TAG, "Could not keep the foreground promise", err)
            com.korenskoy.yandexmusic.data.crash.CrashLog.recordNonFatal("MusicService.FGS", err)
            traceStart("startForeground called=$calledAt failed=${err.javaClass.simpleName}")
            if (!isPlaybackOngoing) finishStart(startId, promiseForegroundActive, "promotion failed")
        }
        return result.isSuccess
    }

    private fun watchThePromise(startId: Int, deadline: Long) {
        if (!ForegroundPromiseRules.ownsWatch(startId, latestStartId, promiseForegroundActive)) return
        if (ForegroundPromiseRules.hasPlayerTakenOver(isPlaybackOngoing, playbackController.isStarting.value)) {
            // Media3 owns this same notification ID. Do not remove it.
            traceStart("Media3 takeover (watch)")
            promiseForegroundActive = false
            backgroundIdleActive = false
            AppPresence.foregroundPromiseActive = false
            AppPresence.playerServiceInForeground = true
            return
        }
        if (backgroundIdleActive) return
        val stillWorking = ForegroundPromiseRules.shouldKeepWaiting(
            resumptionPending || backgroundStartPending || transport.restoringFromButton,
            playerRepository.isPlaying.value,
            playbackController.isStarting.value
        )
        if (!stillWorking || (SystemClock.elapsedRealtime() >= deadline && !playerRepository.isPlaying.value)) {
            finishStart(startId, true, if (stillWorking) "timeout" else "idle")
            return
        }
        promiseWatchHandler.postDelayed({ watchThePromise(startId, deadline) }, PROMISE_STEP_MS)
    }

    private fun hasPlaybackIntent(): Boolean =
        playerRepository.isPlaying.value || playbackController.isStarting.value || playbackController.radioReconnectPending

    override fun onTaskRemoved(rootIntent: Intent?) {
        playbackController.persistNow()
        val awaitingFocus = focus.resumeOnGain || focus.lostForAWhile
        val startPending = promiseForegroundActive || resumptionPending || backgroundStartPending
        if (!hasPlaybackIntent() && !awaitingFocus && !startPending) {
            // Paused with no pending resumption: stop service while keeping saved session on disk.
            if (latestStartId > 0) stopSelfResult(latestStartId) else stopSelf()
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
            diagnostics?.devices()
            if (addedDevices.any(::isPersonalOutput)) diagnostics?.signal(FocusEvent.OUTPUT_ADDED)
            addedDevices.filter(::isPersonalOutput).forEach { journal.record(PlaybackJournal.Kind.OUTPUT_CHANGED, detail = "подключён " + AudioOutputs.describe(it)) }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            // Unplugging a muted headset can restore the speaker stream volume. Do not start it.
            diagnostics?.devices()
            if (removedDevices.any(::isPersonalOutput)) {
                diagnostics?.signal(FocusEvent.OUTPUT_GONE)
                playbackController.mediaMute.cancelResume()
            }
            removedDevices.filter(::isPersonalOutput).forEach { journal.record(PlaybackJournal.Kind.OUTPUT_CHANGED, detail = "отключён " + AudioOutputs.describe(it)) }
        }
    }

    /** Headphones, a speaker, a car: not the call channel of the same Bluetooth device. */
    private fun isPersonalOutput(device: AudioDeviceInfo) = AudioOutputs.isExternal(device) && device.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO

    override fun onDestroy() {
        diagnostics?.signal(FocusEvent.SERVICE_END)
        diagnostics = null
        traceStart("destroyed")
        playbackController.cancelRadioReconnect()
        if (muteObserverRegistered) unregisterReceiver(muteObserver)
        playbackController.mediaMute.cancelResume()
        playbackController.onMediaMute(false)
        if (playerRepository.isPlaying.value) {
            journal.record(PlaybackJournal.Kind.SERVICE, title = playbackController.currentTrack.value?.title, detail = "onDestroy while playing")
        }
        clearListener()
        focusAbandonJob?.cancel()
        focusAbandonJob = null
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
        playerRepository.onSessionPlayerChanged = null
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
        internal const val EXTRA_BUTTON_RECEIVED_MS = "com.korenskoy.yandexmusic.extra.BUTTON_RECEIVED_MS"
        const val EXTRA_BG_MODE = "com.korenskoy.yandexmusic.extra.BG_MODE"
        const val EXTRA_BG_SIGNAL = "com.korenskoy.yandexmusic.extra.BG_SIGNAL"

        /** When to look who took the sound: at once it may not play yet; a navigator speaks within seconds. */
        private val SOUND_TAKER_WAITS_MS = longArrayOf(700L, 2_000L, 4_000L)

        private const val PROMISE_STEP_MS = 1_000L
        /** A resumption still not done after this is not coming. */
        private const val PROMISE_WATCH_MS = 30_000L
        internal const val MAX_LIBRARY_PAGE_SIZE = 200
        internal const val PROMISE_NOTIFICATION_ID = DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID
        private const val TAG = "MusicService"
    }
}

/** A single owner for browser selections, button deduplication and cold-start restoration. */
@OptIn(UnstableApi::class)
private class SessionTransport(
    private val service: MusicService,
    private val serviceScope: CoroutineScope,
    private val focus: FocusPolicy,
    private val currentSession: () -> MediaLibraryService.MediaLibrarySession?,
    private val cancelFocusAbandon: () -> Unit,
    private val traceStart: (String) -> Unit
) {
    // Hilt injects the service after construction. Resolve these only when a command arrives.
    private val playerRepository get() = service.playerRepository
    private val playbackController get() = service.playbackController
    private val journal get() = service.journal
    private val equalizer get() = service.equalizer
    private val audioFocusBridge get() = service.audioFocusBridge

    private val mediaKeys = MediaKeyHistory()
    private var buttonRestore: Job? = null
    private var buttonRevision: Long? = null
    val restoringFromButton: Boolean get() = buttonRestore?.isActive == true

    /** Item picked in a car/browser; started by the play command that follows the selection. */
    private var pendingStart: (() -> Unit)? = null
    private var pendingStartAtMs = 0L

    fun rememberSelection(start: (() -> Unit)?) {
        pendingStart = start
        pendingStartAtMs = if (start != null) SystemClock.elapsedRealtime() else 0L
    }

    fun finishButtonRestore() {
        if (buttonRevision == playbackController.playbackRequestRevision && !playerRepository.isPlaying.value) {
            playbackController.pause(StopCause.OFFLINE, "media button start ended")
        }
        cancelButtonRestore()
    }

    /**
     * Transport commands from the notification, lock screen and headsets go through the
     * [PlaybackController], so they get the same queue, crossfade and error recovery as the app UI.
     */
    fun createForwardingPlayer(activePlayer: Player): ForwardingPlayer =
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
            currentControllerPackage = { currentSession()?.controllerForCurrentRequest?.packageName },
            handlePauseCommand = { source ->
                mediaKeys.onSessionPause()
                handlePauseCommand(source)
            },
            logExternalVolumeChange = ::logExternalVolumeChange
        )

    private fun logExternalVolumeChange(change: String) {
        val pkg = currentSession()?.controllerForCurrentRequest?.packageName ?: "unknown"
        journal.record(
            PlaybackJournal.Kind.SERVICE,
            title = playbackController.currentTrack.value?.title,
            detail = "ext $change · $pkg"
        )
    }

    private fun handlePauseCommand(sourceLabel: String?) {
        cancelButtonRestore()
        pendingStart = null
        // An explicit transport Pause cancels resumption even during a transient interruption.
        cancelFocusAbandon()
        playbackController.pause(StopCause.USER_DEVICE, sourceLabel, silent = audioFocusBridge.isCallActive() || focus.lostForAWhile)
        focus.onListenerPause()
    }

    private fun startPendingOrPlay() {
        val start = pendingStart
        val ageMs = SystemClock.elapsedRealtime() - pendingStartAtMs
        pendingStart = null
        pendingStartAtMs = 0L
        if (audioFocusBridge.headUnitAsleep) return
        if (start != null && ageMs in 0L..PENDING_START_TTL_MS) start() else playbackController.play()
    }

    fun cancelButtonRestore() {
        buttonRestore?.cancel()
        buttonRestore = null
        buttonRevision = null
    }

    /** A cold key must not turn a queue that is still loading into an empty queue and start a different wave. */
    private fun resumeFromButton() {
        if (audioFocusBridge.headUnitAsleep) return
        if (pendingStart != null) {
            startPendingOrPlay()
            return
        }
        if (restoringFromButton || playerRepository.isPlaying.value || playbackController.isStarting.value) return
        val revision = playbackController.playbackRequestRevision
        buttonRestore = serviceScope.launch {
            playbackController.awaitRestoredSession()
            if (revision != playbackController.playbackRequestRevision || playerRepository.isPlaying.value) return@launch
            if (playbackController.currentTrack.value == null || !playbackController.currentPlaybackAllowed()) {
                traceStart("resume unavailable")
                return@launch
            }
            playbackController.play()
            buttonRevision = playbackController.playbackRequestRevision
        }
    }

    /**
     * A command from outside the app (a steering wheel, a headset, the shade, a car's screen) in the journal with
     * where it came from: the first song after a head unit's sleep did not answer the wheel, and only such a line
     * tells whether the press reached the app at all. The app's own screens are not written.
     */
    private fun noteKey(what: Int) =
        service.recordSessionKey(currentSession(), service.packageName, what, journal, playbackController.currentTrack.value?.title)

    fun handleMediaKeyEvent(keyEvent: KeyEvent, callerPackage: String? = null): Boolean {
        if (keyEvent.keyCode == KeyEvent.KEYCODE_VOLUME_MUTE) {
            if (keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount == 0 &&
                mediaKeys.accept(keyEvent.keyCode, AppMediaButtonReceiver.nowMs())
            ) playbackController.onMediaMute(!playbackController.mediaMute.muted)
            return true
        }
        val action = MediaButtonRules.routeAction(keyEvent.keyCode)
        if (action == MediaButtonAction.IGNORE) return false
        if (keyEvent.action == KeyEvent.ACTION_UP) return true
        if (keyEvent.action != KeyEvent.ACTION_DOWN) return false
        if (keyEvent.repeatCount > 0 && MediaButtonRules.shouldWakeStoppedService(keyEvent.keyCode)) return true
        val nowMs = AppMediaButtonReceiver.nowMs()
        if (!mediaKeys.accept(keyEvent.keyCode, nowMs)) return true
        val sourceLabel = callerPackage ?: "media_button"
        if (action == MediaButtonAction.PLAY_PAUSE && restoringFromButton) {
            handlePauseCommand(sourceLabel)
            return true
        }
        if (!MediaButtonRules.shouldWakeStoppedService(keyEvent.keyCode)) cancelButtonRestore()
        return service.dispatchMediaKeyAction(
            action = action,
            sourceLabel = sourceLabel,
            playbackController = playbackController,
            playerRepository = playerRepository,
            journal = journal,
            focus = focus,
            equalizer = equalizer,
            startPendingOrPlay = ::resumeFromButton,
            handlePauseCommand = ::handlePauseCommand,
            clearPendingStart = { pendingStart = null }
        )
    }

    companion object {
        private const val PENDING_START_TTL_MS = 10_000L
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
    onPendingStart: ((() -> Unit)?) -> Unit,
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

    private val clients = CarLibraryClients(libraryTree)
    private var nextSelection = 0L

    init {
        serviceScope.coroutineContext[Job]?.invokeOnCompletion { clients.close() }
    }

    override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
        clients.disconnect(controller)
    }

    override fun onGetLibraryRoot(
        session: MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: MediaLibraryService.LibraryParams?
    ): ListenableFuture<LibraryResult<MediaItem>> {
        val root = libraryTree.root(clients.root(session, browser, params))
        val response = LibraryParams.Builder()
            .setExtras(Bundle(root.mediaMetadata.extras ?: Bundle.EMPTY))
            .setRecent(params?.isRecent == true)
            .setOffline(params?.isOffline == true)
            .setSuggested(params?.isSuggested == true)
            .build()
        return Futures.immediateFuture(LibraryResult.ofItem(root, response))
    }

    override fun onGetChildren(
        session: MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: MediaLibraryService.LibraryParams?
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        val lease = clients.lease(session, browser)
        return libraryFuture {
            if (!playbackController.activatedProfile()) {
                return@libraryFuture LibraryResult.ofError(SessionError.ERROR_SESSION_PREMIUM_ACCOUNT_REQUIRED)
            }
            val items = clients.children(browser, parentId, page, pageSize, lease)
                ?: return@libraryFuture LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
            LibraryResult.ofItemList(items, params)
        }
    }

    override fun onGetItem(
        session: MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        mediaId: String
    ): ListenableFuture<LibraryResult<MediaItem>> {
        val lease = clients.lease(session, browser)
        return itemFuture {
            val item = if (mediaId.startsWith(CarCatalogue.QUEUE_TRACK)) {
                clients.queue(browser)?.items?.firstOrNull { it.mediaId == mediaId }
            } else clients.found(browser)?.items?.firstOrNull { it.mediaId == mediaId } ?: libraryTree.item(mediaId)
            item?.let { LibraryResult.ofItem(clients.cover(it, lease), null) }
                ?: LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
        }
    }

    override fun onSearch(
        session: MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        params: MediaLibraryService.LibraryParams?
    ): ListenableFuture<LibraryResult<Void>> = runLibraryFuture(serviceScope) {
        val found = clients.search(browser, query)
            ?: return@runLibraryFuture LibraryResult.ofError(SessionError.ERROR_IO)
        kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
            if (clients.found(browser, query) === found) {
                session.notifySearchResultChanged(browser, query, found.items.size, params)
            }
        }
        LibraryResult.ofVoid(params)
    }

    override fun onGetSearchResult(
        session: MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        page: Int,
        pageSize: Int,
        params: MediaLibraryService.LibraryParams?
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        val lease = clients.lease(session, browser)
        return libraryFuture {
            val found = clients.found(browser, query)
                ?: return@libraryFuture LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
            val indices = CarCatalogue.page(found.items.size, page, pageSize, MusicService.MAX_LIBRARY_PAGE_SIZE)
            LibraryResult.ofItemList(indices.map { clients.cover(found.items[it], lease) }, params)
        }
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
        val request = ++nextSelection
        val revision = playbackController.playbackRequestRevision
        onPendingStart(null)
        serviceScope.launch {
            try {
                if (!playbackController.activatedProfile()) {
                    future.setException(IllegalStateException("Profile activation required"))
                    return@launch
                }
                val picked = mediaItems.getOrNull(index)
                val query = picked?.requestMetadata?.searchQuery
                val id = picked?.mediaId
                val start = when {
                    id == null -> null
                    id.startsWith("search/") -> clients.found(controller)?.action(id)
                    id.startsWith(CarCatalogue.QUEUE_TRACK) -> clients.queue(controller)?.action(id)
                    else -> libraryTree.startAction(id, query)
                }
                if (future.isCancelled || request != nextSelection || revision != playbackController.playbackRequestRevision) {
                    future.cancel(false)
                    return@launch
                }
                if (start != null) {
                    onPendingStart {
                        if (request == nextSelection && revision == playbackController.playbackRequestRevision) start()
                    }
                    future.set(MediaSession.MediaItemsWithStartPosition(mediaItems, index, startPositionMs))
                } else {
                    val message = when {
                        !playbackController.catalogueAvailable() -> R.string.catalogue_requires_plus
                        !query.isNullOrBlank() -> R.string.auto_empty_search
                        else -> R.string.auto_invalid_item
                    }
                    mediaSession.sendError(controller, SessionError(SessionError.ERROR_BAD_VALUE, libraryTree.message(message)))
                    future.setException(UnsupportedOperationException("No matching playable item"))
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
        if (!playbackController.canPlay(track) || track.isLocal) {
            return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
        }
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

internal fun TrackDetailsDto.isFiniteSessionItem(mediaId: String?): Boolean {
    if (mediaId.isNullOrBlank() || mediaId != idString) return false
    return !isRadio && !mediaId.startsWith("radio_") && (durationMs ?: 0L) > 0L
}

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
): ForwardingPlayer = object : SessionCommandPlayer(activePlayer) {
    override fun getPlayWhenReady(): Boolean =
        super.getPlayWhenReady() || playbackController.isStarting.value || playerRepository.isAwaitingIncoming

    override fun isPlaying(): Boolean =
        super.isPlaying() || playerRepository.isAwaitingIncoming

    override fun isCurrentMediaItemLive(): Boolean {
        // A progressive MP3 without a length or seek map looks live to ExoPlayer. For live items
        // Media3 hides both positions from Android. Only correct the matching finite track here.
        if (!super.isCurrentMediaItemLive()) return false
        return playbackController.currentTrack.value?.isFiniteSessionItem(currentMediaItem?.mediaId) != true
    }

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
        playbackController.onMediaMute(muted)
    }
    override fun setDeviceMuted(muted: Boolean, flags: Int) {
        if (muted) logExternalVolumeChange("setDeviceMuted=true flags=$flags")
        super.setDeviceMuted(muted, flags)
        playbackController.onMediaMute(muted)
    }
    override fun seekToPreviousMediaItem() {
        seekToPrevious()
    }
}
