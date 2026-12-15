package com.korenskoy.yandexmusic.widget

import android.content.Context
import androidx.glance.appwidget.updateAll
import com.korenskoy.yandexmusic.data.player.PlaybackController
import com.korenskoy.yandexmusic.data.player.ScreenInteractiveState
import com.korenskoy.yandexmusic.data.player.TrackReactions
import com.korenskoy.yandexmusic.domain.model.AppThemeMode
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

internal const val WIDGET_ACTIVE_TICK_MS = 4_000L

/** Progress ticker runs every 4s only while music plays, screen is on, and Plus is valid (#10, #16, #23). */
internal fun shouldRunProgressTicker(
    isPlaying: Boolean,
    isScreenInteractive: Boolean,
    isPlusBlocked: Boolean
): Boolean = isPlaying && isScreenInteractive && !isPlusBlocked

/**
 * Redraws every widget when the track, play state, theme, seek, Plus gate, or like/favourite reaction changes.
 * Also ticks the progress bar every 4 seconds while screen is interactive and stops ticking completely when screen is off.
 */
@Singleton
class NowPlayingWidgetUpdater @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val playbackController: PlaybackController,
    private val trackReactions: TrackReactions,
    private val settingsRepository: SettingsRepository,
    private val screenInteractiveState: ScreenInteractiveState
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var started = false

    private data class SnapshotKey(
        val trackId: String?,
        val playing: Boolean,
        val liked: Boolean,
        val plusBlocked: Boolean
    )

    @OptIn(FlowPreview::class)
    fun start() {
        if (started) return
        started = true
        val playbackState = combine(
            playbackController.currentTrack,
            playbackController.isPlaying,
            trackReactions.likedTrackIds,
            trackReactions.favoriteStationIds,
            playbackController.plusBlocked
        ) { track, playing, likedIds, favStations, blocked ->
            val liked = track != null && (
                if (track.isRadio) track.idString.removePrefix("radio_") in favStations
                else track.idString in likedIds
            )
            SnapshotKey(track?.idString, playing, liked, blocked)
        }
        val themeState = combine(
            settingsRepository.themeMode,
            settingsRepository.themeScheduleType,
            settingsRepository.themeLightMinutes,
            settingsRepository.themeDarkMinutes
        ) { mode, scheduleType, lightMin, darkMin ->
            listOf(mode, scheduleType, lightMin, darkMin)
        }
        combine(playbackState, themeState) { p, t -> p to t }
            .distinctUntilChanged()
            .debounce(300)
            .onEach {
                WidgetClock.advance()
                updateAll()
            }
            .launchIn(scope)

        // Immediate refresh on seek events or screen wake-up (#16)
        playbackController.seekEvents
            .onEach {
                WidgetClock.advance()
                updateAll()
            }
            .launchIn(scope)
        screenInteractiveState.isInteractive
            .drop(1)
            .filter { it }
            .onEach {
                WidgetClock.advance()
                updateAll()
            }
            .launchIn(scope)

        // Active 4s progress bar ticker ONLY while screen is on & playing; cancelled when screen turns off
        scope.launch {
            combine(
                playbackController.isPlaying,
                screenInteractiveState.isInteractive,
                playbackController.plusBlocked,
                ::shouldRunProgressTicker
            )
                .distinctUntilChanged()
                .collectLatest { tick ->
                    while (tick) {
                        delay(WIDGET_ACTIVE_TICK_MS)
                        WidgetClock.advance()
                        updateAll()
                    }
                }
        }
        scope.launch {
            combine(settingsRepository.themeMode, screenInteractiveState.isInteractive) { mode, interactive ->
                mode == AppThemeMode.SCHEDULE && interactive
            }
                .distinctUntilChanged()
                .collectLatest { active ->
                    if (active) {
                        while (true) {
                            delay(SCHEDULE_TICK_MS)
                            WidgetClock.advance()
                            updateAll()
                        }
                    }
                }
        }
    }

    private suspend fun updateAll() {
        runCatching { NowPlayingWidget().updateAll(context) }
        runCatching { PlayerWidget().updateAll(context) }
        runCatching { CoverWidget().updateAll(context) }
    }

    private companion object {
        const val SCHEDULE_TICK_MS = 60_000L
    }
}
