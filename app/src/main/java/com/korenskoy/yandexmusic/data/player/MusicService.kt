package com.korenskoy.yandexmusic.data.player

import android.media.AudioDeviceInfo
import android.media.AudioDeviceCallback
import android.annotation.SuppressLint

import androidx.core.app.ServiceCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.NotificationCompat
import android.content.pm.ServiceInfo
import android.os.Looper
import android.os.Handler
import kotlinx.coroutines.delay
import android.os.Build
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

internal object MusicServiceFocusRules {
    fun shouldHoldFocus(isPlaying: Boolean, isStarting: Boolean): Boolean = isPlaying || isStarting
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
    lateinit var podcasts: PodcastPlayback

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

    /** The sound shared with other apps: the rules are in [FocusPolicy], Android's side is here. */
    private val focus = FocusPolicy(object : FocusPolicy.Actions {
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
                equalizer.close()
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
            playbackController.play()
            equalizer.announce(force = true)
        }
        override fun duck(on: Boolean) = playerRepository.setDucked(on)
    })

    /** Item picked in a car/browser; started by the play command that follows the selection. */
    private var pendingStart: (() -> Unit)? = null

    /** The saved session is being prepared for a Play from outside (headset, a head unit at power-on). */
    @Volatile
    private var resumptionPending = false

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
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
        if (focusChange == AudioManager.AUDIOFOCUS_GAIN && !focus.lastGainWasFromDuckOnly) equalizer.announce(force = true)
    }

    override fun onCreate() {
        super.onCreate()
        AppPresence.playerServiceRunning = true
        audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager
        val watch = CallAndAssistantWatch(
            context = applicationContext,
            audioManager = audioManager,
            scope = serviceScope,
            ownSessionIdProvider = { equalizer.audioSessionId },
            isOwnVoiceListening = { voiceListeningState.isOwnVoiceListening },
            shouldWatch = { playerRepository.isPlaying.value || playbackController.isStarting.value },
            onInterruptStarted = {
                journal.record(PlaybackJournal.Kind.FOCUS, detail = "CALL_START · ${callAndAssistantWatch?.diagnosticSnapshot().orEmpty()}")
                focusAbandonJob?.cancel()
                focus.onExternalCallOrAssistantStarted()
            },
            onInterruptEnded = { isAssistantOnly, durationMs ->
                journal.record(PlaybackJournal.Kind.FOCUS, detail = "CALL_END · ${callAndAssistantWatch?.diagnosticSnapshot().orEmpty()}")
                focus.onExternalCallOrAssistantEnded(isAssistantOnly = isAssistantOnly, durationMs = durationMs)
            }
        ).also { callAndAssistantWatch = it }
        watch.start()
        AppPresence.callActiveOrCooldownProvider = { watch.isCallActiveOrCooldown() }
        audioFocusBridge.attach(
            requestBeforePlay = {
                podcasts.yieldToMusic()
                focus.requestBeforePlay()
            },
            releaseNow = {
                playerRepository.dropStandby()
                focus.abandon()
                equalizer.close()
            },
            onAudioTrackReady = {
                if (playerRepository.isPlaying.value) equalizer.announce(force = true)
            }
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

        // Legacy broadcasts expected by Chinese OEM head units (Lixiang, Changan, Geely, FYT) for launcher widgets/cluster.
        var lastBroadcastTrackId: String? = null
        serviceScope.launch {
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
                        sendLegacyMediaBroadcast(action, track, playing)
                        if (action == "com.android.music.metachanged") {
                            sendLegacyMediaBroadcast("com.android.music.playstatechanged", track, playing)
                        }
                    }
                }
        }

        // Equalizer apps hear about the session when the sound starts and after a real pause, never per track
        equalizer.keepAnnounced(serviceScope, playerRepository.isPlaying)


        mediaLibrarySession?.let(::trackMediaSurface)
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
                // Ducking is handled by us (both players must duck together)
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
    private fun soundTakenBy(): String {
        val am = audioManager ?: return SoundTaker.APP
        val mode = am.mode
        if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE) return SoundTaker.CALL
        if (mode == AudioManager.MODE_IN_COMMUNICATION) return SoundTaker.VOICE_CHAT
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return SoundTaker.APP
        val usages = runCatching { am.activePlaybackConfigurations.map { it.audioAttributes.usage } }.getOrDefault(emptyList())
        return SoundTaker.byUsages(usages)
    }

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

    /** Selection resolves against our browse tree; never install a caller-provided URI in the engine. */
    private inner class PodcastSessionPlayer(
        val engine: Player,
        private var neighbors: PodcastTransportQueue.Neighbors
    ) : ForwardingPlayer(engine) {
        fun updateNeighbors(next: PodcastTransportQueue.Neighbors) {
            if (next == neighbors) return
            neighbors = next
            val commands = availableCommands
            val events = Player.Events(androidx.media3.common.FlagSet.Builder()
                .add(Player.EVENT_AVAILABLE_COMMANDS_CHANGED).build())
            adapters.keys.toList().forEach { listener ->
                listener.onAvailableCommandsChanged(commands)
                if (listener in adapters) listener.onEvents(this, events)
            }
        }

        private fun published(raw: Player.Commands): Player.Commands = raw.buildUpon().apply {
            remove(Player.COMMAND_CHANGE_MEDIA_ITEMS)
            add(Player.COMMAND_SET_MEDIA_ITEM)
            remove(Player.COMMAND_SEEK_TO_PREVIOUS)
            remove(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            remove(Player.COMMAND_SEEK_TO_NEXT)
            remove(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            if (neighbors.previous) { add(Player.COMMAND_SEEK_TO_PREVIOUS); add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM) }
            if (neighbors.next) { add(Player.COMMAND_SEEK_TO_NEXT); add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM) }
        }.build()
        override fun getAvailableCommands(): Player.Commands = published(super.getAvailableCommands())

        // ForwardingPlayer normally forwards the engine's *single-item* command list to listeners.
        // Keep notifications and connected controllers in sync even when only seekability changes.
        private val adapters = java.util.IdentityHashMap<Player.Listener, Player.Listener>()
        override fun addListener(listener: Player.Listener) {
            if (listener in adapters) return
            val adapter = PodcastSessionListener(listener, ::published)
            adapters[listener] = adapter
            super.addListener(adapter)
        }
        override fun removeListener(listener: Player.Listener) {
            adapters.remove(listener)?.let { super.removeListener(it) }
        }

        override fun seekToNext() = podcasts.skipEpisode(1)
        override fun seekToNextMediaItem() = podcasts.skipEpisode(1)
        override fun seekToPrevious() = podcasts.skipEpisode(-1)
        override fun seekToPreviousMediaItem() = podcasts.skipEpisode(-1)
        override fun isCommandAvailable(command: Int): Boolean = availableCommands.contains(command)

        override fun play() {
            if (pendingStart != null) startPendingOrPlay() else podcasts.playFromSession(engine)
        }
        override fun pause() { pendingStart = null; super.pause() }
        override fun stop() { pendingStart = null; super.stop() }
        override fun setPlayWhenReady(playWhenReady: Boolean) { if (playWhenReady) play() else pause() }
        override fun prepare() { if (pendingStart == null) podcasts.prepareFromSession(engine) }
        override fun setMediaItem(mediaItem: MediaItem) = Unit
        override fun setMediaItem(mediaItem: MediaItem, startPositionMs: Long) = Unit
        override fun setMediaItem(mediaItem: MediaItem, resetPosition: Boolean) = Unit
        override fun setMediaItems(mediaItems: MutableList<MediaItem>) = Unit
        override fun setMediaItems(mediaItems: MutableList<MediaItem>, resetPosition: Boolean) = Unit
        override fun setMediaItems(mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long) = Unit
    }

    private fun verifiedSystemAuto(controller: MediaSession.ControllerInfo): Boolean {
        if (controller.packageName != "com.google.android.projection.gearhead") return false
        val info = try { packageManager.getApplicationInfo(controller.packageName, 0) }
            catch (_: android.content.pm.PackageManager.NameNotFoundException) { return false }
        return info.uid == controller.uid && (info.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
    }

    private fun playerActivity(podcast: Boolean): PendingIntent {
        val intent = Intent(this, com.korenskoy.yandexmusic.MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (podcast) putExtra(com.korenskoy.yandexmusic.MainActivity.EXTRA_OPEN_TAB, "podcasts")
            else putExtra(com.korenskoy.yandexmusic.MainActivity.EXTRA_OPEN_PLAYER, true)
        }
        return PendingIntent.getActivity(this, if (podcast) 1 else 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun setupMediaSession(forwardingPlayer: ForwardingPlayer = createForwardingPlayer(playerRepository.getPlayer())) {
        val sessionCallback = object : MediaLibrarySession.Callback {
            /**
             * The service is exported, so any installed app may connect. The system, Bluetooth and this
             * app are trusted; other apps (widgets, watch/car launchers) get transport controls only.
             */
            override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo
            ): MediaSession.ConnectionResult {
                if (controller.isTrusted || controller.packageName == packageName) {
                    // Everything, plus the heart and "Не нравится" of the notification
                    val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
                        .add(SessionButtons.LIKE)
                        .add(SessionButtons.LIKED)
                        .add(SessionButtons.DISLIKE)
                        .build()
                    return MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                        .setAvailableSessionCommands(commands)
                        .build()
                }
                if (verifiedSystemAuto(controller)) {
                    return MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                        .setAvailableSessionCommands(MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS)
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
                        Player.COMMAND_SEEK_BACK,
                        Player.COMMAND_SEEK_FORWARD,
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

            override fun onMediaButtonEvent(
                session: MediaSession,
                controllerInfo: MediaSession.ControllerInfo,
                mediaButtonEvent: Intent
            ): Boolean {
                val keyEvent = IntentCompat.getParcelableExtra(mediaButtonEvent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    ?: return super.onMediaButtonEvent(session, controllerInfo, mediaButtonEvent)
                return if (handleMediaKeyEvent(keyEvent, controllerInfo.packageName)) {
                    true
                } else {
                    super.onMediaButtonEvent(session, controllerInfo, mediaButtonEvent)
                }
            }

            override fun onGetLibraryRoot(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<MediaItem>> =
                Futures.immediateFuture(LibraryResult.ofItem(libraryTree.root(), params))

            override fun onGetChildren(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                parentId: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = libraryFuture {
                val children = libraryTree.children(parentId)
                    ?: return@libraryFuture LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
                val from = (page.toLong() * pageSize).coerceAtMost(children.size.toLong()).toInt()
                val to = (from.toLong() + pageSize).coerceAtMost(children.size.toLong()).toInt()
                LibraryResult.ofItemList(children.subList(from, to), params)
            }

            override fun onGetItem(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                mediaId: String
            ): ListenableFuture<LibraryResult<MediaItem>> = libraryFuture {
                libraryTree.item(mediaId)?.let { LibraryResult.ofItem(it, null) }
                    ?: LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
            }

            // A car or another browser picked an item: PlaybackController builds the real queue,
            // the forwarding player ignores the metadata-only items it is then given.
            override fun onSetMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>,
                startIndex: Int,
                startPositionMs: Long
            ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                pendingStart = null
                val index = if (startIndex in mediaItems.indices) startIndex else 0
                val picked = mediaItems.getOrNull(index) ?: return Futures.immediateFailedFuture(IllegalArgumentException("Empty selection"))
                val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
                serviceScope.launch {
                    try {
                        val query = picked.requestMetadata.searchQuery
                        if (picked.mediaId.isEmpty() && query.isNullOrBlank() && podcasts.sessionPlayer.value != null) {
                            throw IllegalArgumentException("Missing selection")
                        }
                        val start = libraryTree.startAction(picked.mediaId, query)
                            ?: throw IllegalArgumentException("Unknown media item")
                        pendingStart = start
                        // Only the ID crosses to the forwarding player, which retains its own queue.
                        future.set(MediaSession.MediaItemsWithStartPosition(listOf(MediaItem.Builder()
                            .setMediaId(picked.mediaId).build()), 0, startPositionMs))
                    } catch (e: Exception) {
                        future.setException(e)
                    }
                }
                return future
            }

            override fun onAddMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>
            ): ListenableFuture<MutableList<MediaItem>> {
                if (podcasts.sessionPlayer.value != null) {
                    return Futures.immediateFailedFuture(UnsupportedOperationException("Podcast playlist is read-only"))
                }
                return super.onAddMediaItems(mediaSession, controller, mediaItems)
            }

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle
            ): ListenableFuture<SessionResult> {
                if (podcasts.sessionPlayer.value != null) {
                    return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
                }
                val track = playbackController.currentTrack.value
                    ?: return Futures.immediateFuture(SessionResult(SessionError.ERROR_INVALID_STATE))
                val action = customCommand.customAction
                when {
                    // The heart, liked or not: the same as the app's heart
                    SessionButtons.isHeart(action) -> reactions.toggleLike(track)
                    action == SessionButtons.DISLIKE.customAction -> reactions.dislike(track)
                    else -> return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }

            // Headset/Bluetooth Play or the system media card when the app process is not running
            override fun onPlaybackResumption(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                isForPlayback: Boolean
            ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                if (podcasts.sessionPlayer.value != null) {
                    return Futures.immediateFailedFuture(UnsupportedOperationException("No saved podcast session"))
                }
                val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
                resumptionPending = true
                serviceScope.launch {
                    val resumable = try {
                        playbackController.prepareResumption(startPlayback = isForPlayback)
                    } finally {
                        resumptionPending = false
                    }
                    if (resumable == null) {
                        future.setException(UnsupportedOperationException("No saved session to resume"))
                    } else {
                        future.set(MediaSession.MediaItemsWithStartPosition(listOf(resumable.first), 0, resumable.second))
                    }
                }
                return future
            }
        }

        if (mediaLibrarySession == null) {
            val session = MediaLibrarySession.Builder(this, forwardingPlayer, sessionCallback)
                .setSessionActivity(playerActivity(podcast = false))
                .build()
            mediaLibrarySession = session
            addSession(session)
        } else {
            mediaLibrarySession?.player = forwardingPlayer
        }
    }

    private data class PodcastSurface(val engine: Player?, val neighbors: PodcastTransportQueue.Neighbors, val canSeek: Boolean)

    /** Keep one session and switch transport controls alongside its engine, never in a second collector. */
    private fun trackMediaSurface(session: MediaSession) {
        serviceScope.launch {
            val podcastSurface = combine(podcasts.sessionPlayer, podcasts.transportNeighbors, podcasts.state) { engine, neighbors, now ->
                PodcastSurface(engine, neighbors, now.durationMs > 0L && now.error == null)
            }.distinctUntilChanged()
            val musicButtons = combine(playbackController.currentTrack, reactions.likedTrackIds, reactions.favoriteStationIds) { track, _, _ ->
                SessionButtons.buttonsFor(this@MusicService, track, track != null && reactions.isLiked(track))
            }.distinctUntilChanged()
            var displayedMusic: Player? = null
            var displayedButtons: List<androidx.media3.session.CommandButton>? = null
            combine(playerRepository.activePlayerState, podcastSurface, musicButtons, ::Triple).collect { (music, podcast, reactions) ->
                val old = session.player
                val engine = podcast.engine
                val next = if (engine == null) {
                    if (old is PodcastSessionPlayer || displayedMusic !== music) createForwardingPlayer(music) else old
                } else if (old is PodcastSessionPlayer && old.engine === engine) {
                    old.apply { updateNeighbors(podcast.neighbors) }
                } else {
                    PodcastSessionPlayer(engine, podcast.neighbors)
                }
                if (engine == null) displayedMusic = music
                val buttons = if (engine == null) reactions else if (podcast.canSeek) SessionButtons.podcastButtons() else emptyList()
                if (session.player !== next) {
                    session.player = next
                    session.setSessionActivity(playerActivity(podcast = engine != null))
                }
                if (displayedButtons != buttons) {
                    session.setMediaButtonPreferences(buttons)
                    displayedButtons = buttons
                }
            }
        }
    }

    private fun <T : Any> libraryFuture(block: suspend () -> LibraryResult<T>): ListenableFuture<LibraryResult<T>> {
        val future = SettableFuture.create<LibraryResult<T>>()
        serviceScope.launch {
            future.set(
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("MusicService", "Browse request failed", e)
                    LibraryResult.ofError(SessionError.ERROR_UNKNOWN)
                }
            )
        }
        return future
    }

    /**
     * Transport commands from the notification, lock screen and headsets go through the
     * [PlaybackController], so they get the same queue, crossfade and error recovery as the app UI.
     */
    private fun createForwardingPlayer(activePlayer: Player): ForwardingPlayer {
        return object : ForwardingPlayer(activePlayer) {
            override fun getAvailableCommands(): Player.Commands {
                return super.getAvailableCommands().buildUpon()
                    .add(Player.COMMAND_PLAY_PAUSE)
                    .add(Player.COMMAND_STOP)
                    .add(Player.COMMAND_SEEK_TO_NEXT)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                    .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .add(Player.COMMAND_SET_REPEAT_MODE)
                    .add(Player.COMMAND_SET_SHUFFLE_MODE)
                    .build()
            }

            override fun isCommandAvailable(command: Int): Boolean =
                availableCommands.contains(command)

            override fun getPlayWhenReady(): Boolean =
                super.getPlayWhenReady() || playbackController.isStarting.value

            override fun play() {
                noteKey(R.string.journal_key_play)
                startPendingOrPlay()
            }
            override fun pause() {
                noteKey(R.string.journal_key_pause)
                pendingStart = null
                val pkg = mediaLibrarySession?.controllerForCurrentRequest?.packageName
                // If an incoming phone call / BT SCO triggers AVRCP pause before focus loss, keep resumeOnGain intact
                if (audioFocusBridge.isCallActive() || focus.lostForAWhile) {
                    playbackController.pauseForFocus(StopCause.FOCUS_TRANSIENT, pkg)
                } else {
                    // From outside the app: the notification, the lock screen, a headset, a car; who it was is kept
                    playbackController.pause(StopCause.USER_DEVICE, pkg)
                }
            }
            override fun stop() {
                noteKey(R.string.journal_key_pause)
                pendingStart = null
                val pkg = mediaLibrarySession?.controllerForCurrentRequest?.packageName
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
            override fun seekToPreviousMediaItem() {
                seekToPrevious()
            }
        }
    }

    private fun sendLegacyMediaBroadcast(action: String, track: TrackDetailsDto, playing: Boolean) {
        runCatching {
            val intent = Intent(action).apply {
                putExtra("id", track.idString.toLongOrNull() ?: track.idString.hashCode().toLong())
                putExtra("artist", track.artists.joinToString { it.name ?: "" }.ifBlank { "Unknown Artist" })
                putExtra("album", track.albums.firstOrNull()?.title.orEmpty())
                putExtra("track", track.title.orEmpty())
                putExtra("duration", track.durationMs ?: 0L)
                putExtra("position", playerRepository.progress.value)
                putExtra("playing", playing)
                putExtra("isplaying", playing)
                putExtra("package", packageName)
                putExtra("packageName", packageName)
            }
            sendBroadcast(intent)
        }
    }

    private fun startPendingOrPlay() {
        val start = pendingStart
        pendingStart = null
        if (start != null) start() else playbackController.play()
    }

    /**
     * A command from outside the app (a steering wheel, a headset, the shade, a car's screen) in the journal with
     * where it came from: the first song after a head unit's sleep did not answer the wheel, and only such a line
     * tells whether the press reached the app at all. The app's own screens are not written.
     */
    private fun noteKey(what: Int) {
        val session = mediaLibrarySession
        val controller = session?.controllerForCurrentRequest
        // Media buttons (a wheel, a headset) and the shade come through the session's own notification controller,
        // which is this app's package: told apart from the app's own screens, which are not written
        val viaButtonsOrShade = controller != null && session.isMediaNotificationController(controller)
        if (controller?.packageName == packageName && !viaButtonsOrShade) return
        val from = if (viaButtonsOrShade) getString(R.string.journal_key_buttons) else controller?.packageName
        journal.record(PlaybackJournal.Kind.MEDIA_KEY, title = playbackController.currentTrack.value?.title, detail = listOfNotNull(getString(what), from).joinToString(" · "))
    }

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
        podcasts.sessionPlayer.value?.let { player ->
            when (action) {
                MediaButtonAction.PLAY -> podcasts.playFromSession(player)
                MediaButtonAction.PAUSE -> player.pause()
                MediaButtonAction.PLAY_PAUSE -> podcasts.toggle()
                MediaButtonAction.STOP -> player.stop()
                MediaButtonAction.NEXT -> podcasts.skipEpisode(1)
                MediaButtonAction.PREVIOUS -> podcasts.skipEpisode(-1)
                MediaButtonAction.IGNORE -> return false
            }
            return true
        }
        val sourceLabel = callerPackage ?: "media_button"
        when (action) {
            MediaButtonAction.PLAY -> {
                journal.record(PlaybackJournal.Kind.MEDIA_KEY, title = playbackController.currentTrack.value?.title, detail = listOfNotNull(getString(R.string.journal_key_play), sourceLabel).joinToString(" · "))
                startPendingOrPlay()
            }
            MediaButtonAction.PAUSE -> {
                journal.record(PlaybackJournal.Kind.MEDIA_KEY, title = playbackController.currentTrack.value?.title, detail = listOfNotNull(getString(R.string.journal_key_pause), sourceLabel).joinToString(" · "))
                pendingStart = null
                if (audioFocusBridge.isCallActive() || callAndAssistantWatch?.isCallOrAssistantActive() == true || focus.lostForAWhile) {
                    playbackController.pauseForFocus(StopCause.FOCUS_TRANSIENT, sourceLabel, silent = true)
                } else {
                    focus.recordUserDevicePause()
                    playbackController.pause(StopCause.USER_DEVICE, sourceLabel)
                }
            }
            MediaButtonAction.PLAY_PAUSE -> {
                if (MediaButtonRules.shouldToggleToPause(playerRepository.isPlaying.value, playbackController.isStarting.value)) {
                    journal.record(PlaybackJournal.Kind.MEDIA_KEY, title = playbackController.currentTrack.value?.title, detail = listOfNotNull(getString(R.string.journal_key_pause), sourceLabel).joinToString(" · "))
                    pendingStart = null
                    focus.recordUserDevicePause()
                    playbackController.pause(StopCause.USER_DEVICE, sourceLabel)
                } else {
                    journal.record(PlaybackJournal.Kind.MEDIA_KEY, title = playbackController.currentTrack.value?.title, detail = listOfNotNull(getString(R.string.journal_key_play), sourceLabel).joinToString(" · "))
                    startPendingOrPlay()
                }
            }
            MediaButtonAction.STOP -> {
                journal.record(PlaybackJournal.Kind.MEDIA_KEY, title = playbackController.currentTrack.value?.title, detail = listOfNotNull(getString(R.string.journal_key_pause), sourceLabel).joinToString(" · "))
                pendingStart = null
                if (playerRepository.isPlaying.value || playbackController.isStarting.value) {
                    journal.recordExplicitStop(StopCause.USER_DEVICE, playbackController.currentTrack.value?.title, sourceLabel)
                }
                playbackController.pause(StopCause.USER_DEVICE, sourceLabel)
                playerRepository.stop()
                focus.abandon()
                equalizer.close()
                playbackController.persistNow()
            }
            MediaButtonAction.NEXT -> {
                journal.record(PlaybackJournal.Kind.MEDIA_KEY, title = playbackController.currentTrack.value?.title, detail = listOfNotNull(getString(R.string.journal_key_next), sourceLabel).joinToString(" · "))
                playbackController.playNext()
            }
            MediaButtonAction.PREVIOUS -> {
                journal.record(PlaybackJournal.Kind.MEDIA_KEY, title = playbackController.currentTrack.value?.title, detail = listOfNotNull(getString(R.string.journal_key_prev), sourceLabel).joinToString(" · "))
                playbackController.playPrev()
            }
            MediaButtonAction.IGNORE -> return false
        }
        return true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val fromFgsExtra = intent?.getBooleanExtra(EXTRA_STARTED_FOREGROUND, false) == true
        var isDownWakeKey = false
        // On cold start without a loaded track, let PLAY/PLAY_PAUSE fall through to MediaLibraryService -> onPlaybackResumption
        if (intent?.action == Intent.ACTION_MEDIA_BUTTON) {
            val key = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            if (key != null) {
                isDownWakeKey = key.action == KeyEvent.ACTION_DOWN && MediaButtonRules.shouldWakeStoppedService(key.keyCode)
                if (key.action == KeyEvent.ACTION_DOWN) {
                    journal.record(PlaybackJournal.Kind.MEDIA_KEY, detail = getString(R.string.journal_key_at_start, KeyEvent.keyCodeToString(key.keyCode)))
                }
                val action = MediaButtonRules.routeAction(key.keyCode)
                val deferToColdResumption = podcasts.sessionPlayer.value == null && playbackController.currentTrack.value == null &&
                    (action == MediaButtonAction.PLAY || action == MediaButtonAction.PLAY_PAUSE)
                if (!deferToColdResumption) {
                    handleMediaKeyEvent(key)
                }
            }
        }
        super.onStartCommand(intent, flags, startId)
        // Fulfill Android 8+ startForegroundService() contract synchronously inside onStartCommand()
        // right after super.onStartCommand() so Media3 sets resumptionPending before any watcher check.
        if (ForegroundPromiseRules.shouldPromoteImmediately(fromFgsExtra, Build.VERSION.SDK_INT, isDownWakeKey, isPlaybackOngoing, promiseForegroundActive)) {
            keepTheForegroundPromise()
        }
        return START_NOT_STICKY
    }

    /**
     * Enters foreground immediately with a quiet notification so Android 8+ never throws RemoteServiceException
     * while the saved session is still resolving or resuming.
     */
    // ServiceCompat passes the type only where Android has it (10+); before that it is ignored
    @SuppressLint("InlinedApi")
    private fun keepTheForegroundPromise() {
        if (ForegroundPromiseRules.hasPlayerTakenOver(isPlaybackOngoing, playbackController.isStarting.value) && promiseForegroundActive) return
        val note = NotificationCompat.Builder(this, PLAYBACK_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notification_preparing))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .build()
        val result = runCatching {
            ServiceCompat.startForeground(this, PROMISE_NOTIFICATION_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        }
        result.onSuccess {
            promiseForegroundActive = true
            AppPresence.foregroundPromiseActive = true
            journal.record(PlaybackJournal.Kind.SERVICE, detail = "FGS promise ok")
            promiseWatchHandler.removeCallbacksAndMessages(null)
            promiseWatchHandler.postDelayed({ watchThePromise(PROMISE_WATCH_MS) }, PROMISE_STEP_MS)
        }.onFailure { err ->
            promiseForegroundActive = false
            AppPresence.foregroundPromiseActive = false
            Log.w(TAG, "Could not keep the foreground promise", err)
            com.korenskoy.yandexmusic.data.crash.CrashLog.recordNonFatal("MusicService.FGS", err)
            journal.record(PlaybackJournal.Kind.SERVICE, detail = "FGS promise fail: ${err.javaClass.simpleName}")
            stopSelf()
        }
    }

    /** Leaves the foreground of the quiet note: to the player's notification, or out when nothing plays. */
    private fun watchThePromise(leftMs: Long) {
        val playerTookOver = ForegroundPromiseRules.hasPlayerTakenOver(isPlaybackOngoing, playbackController.isStarting.value)
        val stillWorking = ForegroundPromiseRules.shouldKeepWaiting(resumptionPending, playerRepository.isPlaying.value, playbackController.isStarting.value)
        if (playerTookOver) {
            promiseForegroundActive = false
            AppPresence.foregroundPromiseActive = false
            NotificationManagerCompat.from(this).cancel(PROMISE_NOTIFICATION_ID)
            return
        }
        if (!stillWorking || leftMs <= 0) {
            promiseForegroundActive = false
            AppPresence.foregroundPromiseActive = false
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        promiseWatchHandler.postDelayed({ watchThePromise(leftMs - PROMISE_STEP_MS) }, PROMISE_STEP_MS)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        playbackController.persistNow()
        if (!playerRepository.isPlaying.value && podcasts.sessionPlayer.value?.playWhenReady != true) {
            // Paused: remove the notification but keep the session, so the app reopens on the same track.
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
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
        callAndAssistantWatch?.stop()
        callAndAssistantWatch = null
        AppPresence.callActiveOrCooldownProvider = null
        audioFocusBridge.detach()
        runCatching { audioManager?.unregisterAudioDeviceCallback(outputChanges) }
        promiseWatchHandler.removeCallbacksAndMessages(null)
        promiseForegroundActive = false
        AppPresence.foregroundPromiseActive = false
        focusHandler.removeCallbacksAndMessages(null)
        AppPresence.playerServiceRunning = false
        serviceScope.cancel()
        focus.abandon()
        equalizer.close()
        mediaLibrarySession?.run {
            removeSession(this)
            release()
            mediaLibrarySession = null
        }
        podcasts.release()
        super.onDestroy()
    }

    companion object {
        const val PLAYBACK_CHANNEL_ID = "yandex_music_lite_playback_channel"
        const val EXTRA_STARTED_FOREGROUND = "com.korenskoy.yandexmusic.extra.STARTED_FOREGROUND"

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

        /** When to look who took the sound: at once it may not play yet; a navigator speaks within seconds. */
        private val SOUND_TAKER_WAITS_MS = longArrayOf(700L, 2_000L, 4_000L)

        private const val PROMISE_STEP_MS = 1_000L
        /** A resumption still not done after this is not coming. */
        private const val PROMISE_WATCH_MS = 30_000L
        private const val PROMISE_NOTIFICATION_ID = 7_301
        private const val TAG = "MusicService"
    }
}
