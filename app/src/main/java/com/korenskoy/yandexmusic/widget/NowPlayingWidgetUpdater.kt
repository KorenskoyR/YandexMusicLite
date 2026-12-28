package com.korenskoy.yandexmusic.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.res.Configuration
import android.util.Log
import androidx.glance.appwidget.updateAll
import com.korenskoy.yandexmusic.data.player.PlaybackController
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.data.player.ScreenInteractiveState
import com.korenskoy.yandexmusic.data.player.TrackReactions
import com.korenskoy.yandexmusic.domain.model.AppThemeMode
import com.korenskoy.yandexmusic.domain.model.ThemePolicy
import com.korenskoy.yandexmusic.domain.model.ThemeScheduleType
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import java.util.Calendar
import javax.inject.Inject
import javax.inject.Singleton

private const val SECOND_MS = 1_000L

/** Follow the player's clock, including changes in speed, buffering and seeks. Never queue old frames. */
internal fun Flow<Long>.widgetSeconds(): Flow<Long> =
    map { it.coerceAtLeast(0L) / SECOND_MS }.distinctUntilChanged().conflate()

internal fun shouldRunProgressTicker(
    isPlaying: Boolean,
    isScreenInteractive: Boolean,
    isPlusBlocked: Boolean,
    isRadio: Boolean = false,
    hasProgressWidget: Boolean = true
): Boolean {
    return isPlaying && canDisplayPosition(isScreenInteractive, isPlusBlocked, isRadio, hasProgressWidget)
}

private fun canDisplayPosition(awake: Boolean, blocked: Boolean, radio: Boolean, hasProgress: Boolean) =
    awake && !blocked && !radio && hasProgress

internal data class WidgetPresence(
    val hasLine: Boolean,
    val hasPlayer: Boolean,
    val hasCover: Boolean
) {
    val hasProgress: Boolean get() = hasLine || hasPlayer
    val hasAny: Boolean get() = hasLine || hasPlayer || hasCover
}

internal fun notifyWidgetPresenceChanged(context: Context) {
    runCatching {
        EntryPointAccessors.fromApplication(context.applicationContext, WidgetDependencies::class.java)
            .widgetUpdater()
            .onWidgetsChanged()
    }
}

/**
 * Redraws only installed widgets when the track, source, play state, theme, seek, Plus gate, or reaction changes.
 * Progress comes from the current playhead only while a progress widget can display it.
 */
@Singleton
class NowPlayingWidgetUpdater @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val playbackController: PlaybackController,
    private val trackReactions: TrackReactions,
    private val settingsRepository: SettingsRepository,
    private val screenInteractiveState: ScreenInteractiveState
) {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, t ->
            Log.w(TAG, "Widget updater coroutine error", t)
        }
    )
    private var started = false
    private val presenceVersion = MutableStateFlow(0L)
    @Volatile
    private var lastNightMask: Int = -1

    private data class SnapshotKey(
        val trackId: String?,
        val playing: Boolean,
        val liked: Boolean,
        val plusBlocked: Boolean,
        val source: PlaylistSource
    )

    // The track ID also restarts observation if two short tracks show the same second.
    private data class ProgressTarget(val trackId: String, val widgets: WidgetPresence, val playing: Boolean)

    private data class ThemeConfig(
        val mode: AppThemeMode,
        val scheduleType: ThemeScheduleType,
        val lightMin: Int,
        val darkMin: Int
    )

    @OptIn(FlowPreview::class)
    fun start() {
        if (started) return
        started = true
        lastNightMask = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val reactionState = combine(trackReactions.likedTrackIds, trackReactions.favoriteStationIds) { l, s -> l to s }
        val trackState = combine(
            playbackController.currentTrack,
            playbackController.isPlaying,
            playbackController.plusBlocked,
            playbackController.currentSource
        ) { track, playing, blocked, source ->
            Triple(track, playing to (blocked && !playbackController.canPlay(track)), source)
        }
        val playbackState = combine(trackState, reactionState) { (track, flags, source), (likedIds, favStations) ->
            val liked = track != null && (
                if (track.isRadio) track.idString.removePrefix("radio_") in favStations
                else track.likeKey in likedIds
            )
            SnapshotKey(track?.idString, flags.first, liked, flags.second, source)
        }
        val themeState = combine(
            settingsRepository.themeMode,
            settingsRepository.themeScheduleType,
            settingsRepository.themeLightMinutes,
            settingsRepository.themeDarkMinutes
        ) { mode, scheduleType, lightMin, darkMin ->
            ThemeConfig(mode, scheduleType, lightMin, darkMin)
        }
        combine(playbackState, themeState) { p, t -> p to t }
            .distinctUntilChanged()
            .debounce(300)
            .onEach {
                val presence = currentPresence()
                if (!presence.hasAny) return@onEach
                playbackController.currentTrack.value?.let { WidgetArtCache.preload(context, it) }
                WidgetClock.advance()
                updatePresent(presence, includeCover = true)
            }
            .launchIn(scope)

        // Always recover the latest state after waking, including any artwork changes.
        screenInteractiveState.isInteractive
            .drop(1)
            .filter { it }
            .onEach {
                val presence = currentPresence()
                if (!presence.hasAny) return@onEach
                WidgetClock.advance()
                updatePresent(presence, includeCover = true)
            }
            .launchIn(scope)

        // Resolve installed types on state changes, never on every 100 ms player sample.
        scope.launch {
            combine(trackState, screenInteractiveState.isInteractive, presenceVersion) { state, awake, _ ->
                val (track, flags) = state
                val (playing, blocked) = flags
                if (track == null || (track.durationMs ?: 0L) <= 0L) return@combine null
                val presence = currentPresence()
                val ticking = shouldRunProgressTicker(playing, awake, blocked, track.isRadio, presence.hasProgress)
                val paused = !playing && canDisplayPosition(awake, blocked, track.isRadio, presence.hasProgress)
                if (ticking || paused) ProgressTarget(track.idString, presence, ticking) else null
            }
                .distinctUntilChanged()
                .collectLatest { target ->
                    if (target == null) return@collectLatest
                    // A seek can finish after the seek command, even when paused. Observe the committed value.
                    val updates = if (target.playing) {
                        playbackController.progress.widgetSeconds()
                    } else {
                        playbackController.progress
                    }
                    updates.collect {
                        WidgetClock.advanceProgress()
                        updatePresent(target.widgets, includeCover = false)
                    }
                }
        }

        // Schedule ticker runs only when at least one widget is installed and updates widgets only when the theme flips
        scope.launch {
            combine(themeState, screenInteractiveState.isInteractive, presenceVersion) { theme, interactive, _ ->
                theme to (theme.mode == AppThemeMode.SCHEDULE && interactive && currentPresence().hasAny)
            }
                .distinctUntilChanged()
                .collectLatest { (theme, active) ->
                    if (!active) return@collectLatest
                    var lastLight = computeIsLight(theme)
                    while (true) {
                        delay(SCHEDULE_TICK_MS)
                        val presence = currentPresence()
                        if (!presence.hasAny) break
                        val nowLight = computeIsLight(theme)
                        if (nowLight != lastLight) {
                            lastLight = nowLight
                            WidgetClock.advance()
                            updatePresent(presence, includeCover = true)
                        }
                    }
                }
        }
    }

    fun onWidgetsChanged() {
        presenceVersion.value = presenceVersion.value + 1
    }

    fun onConfigurationChanged(newUiMode: Int) {
        val nightMask = newUiMode and Configuration.UI_MODE_NIGHT_MASK
        if (nightMask == lastNightMask) return
        lastNightMask = nightMask
        scope.launch {
            val presence = currentPresence()
            if (!presence.hasAny) return@launch
            val mode = runCatching { settingsRepository.themeMode.first() }.getOrNull()
            if (mode == AppThemeMode.AUTO) {
                WidgetClock.advance()
                updatePresent(presence, includeCover = true)
            }
        }
    }

    private fun computeIsLight(theme: ThemeConfig): Boolean {
        val cal = Calendar.getInstance()
        val nowMinutes = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val systemDark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        return ThemePolicy.isLightTheme(
            mode = theme.mode,
            scheduleType = theme.scheduleType,
            lightMinutes = theme.lightMin,
            darkMinutes = theme.darkMin,
            nowMinutes = nowMinutes,
            systemDark = systemDark
        )
    }

    private fun currentPresence(): WidgetPresence {
        val mgr = runCatching { AppWidgetManager.getInstance(context) }.getOrNull()
            ?: return WidgetPresence(hasLine = false, hasPlayer = false, hasCover = false)
        fun has(cls: Class<*>): Boolean =
            runCatching { mgr.getAppWidgetIds(ComponentName(context, cls)).isNotEmpty() }.getOrDefault(false)
        return WidgetPresence(
            hasLine = has(NowPlayingWidgetReceiver::class.java),
            hasPlayer = has(PlayerWidgetReceiver::class.java),
            hasCover = has(CoverWidgetReceiver::class.java)
        )
    }

    private suspend fun updatePresent(presence: WidgetPresence, includeCover: Boolean) {
        if (presence.hasLine) runCatching { NowPlayingWidget().updateAll(context) }
        if (presence.hasPlayer) runCatching { PlayerWidget().updateAll(context) }
        if (includeCover && presence.hasCover) runCatching { CoverWidget().updateAll(context) }
    }

    private companion object {
        const val TAG = "NowPlayingWidgetUpdater"
        const val SCHEDULE_TICK_MS = 60_000L
    }
}
