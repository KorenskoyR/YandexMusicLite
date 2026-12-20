package com.korenskoy.yandexmusic.data.player

import androidx.media3.common.*
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup

/**
 * Player.Listener is a Java interface with default no-ops. Kotlin 'by' leaves those
 * defaults in place and silently loses the entire event stream. Forward every callback
 * explicitly, changing only the single-item engine's command set. ForwardingPlayer
 * supplies the session-facing player to onEvents, including its queue-aware commands.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION", "PARAMETER_NAME_CHANGED_ON_OVERRIDE")
internal class PodcastSessionListener(
    private val target: Player.Listener,
    private val publish: (Player.Commands) -> Player.Commands
) : Player.Listener {
    override fun onAvailableCommandsChanged(commands: Player.Commands) =
        target.onAvailableCommandsChanged(publish(commands))

    override fun onEvents(player: Player, events: Player.Events) = target.onEvents(player, events)
    override fun onTimelineChanged(timeline: Timeline, reason: Int) = target.onTimelineChanged(timeline, reason)
    override fun onMediaItemTransition(item: MediaItem?, reason: Int) = target.onMediaItemTransition(item, reason)
    override fun onTracksChanged(tracks: Tracks) = target.onTracksChanged(tracks)
    override fun onMediaMetadataChanged(metadata: MediaMetadata) = target.onMediaMetadataChanged(metadata)
    override fun onPlaylistMetadataChanged(metadata: MediaMetadata) = target.onPlaylistMetadataChanged(metadata)
    override fun onIsLoadingChanged(loading: Boolean) = target.onIsLoadingChanged(loading)
    override fun onLoadingChanged(loading: Boolean) = target.onLoadingChanged(loading)
    override fun onTrackSelectionParametersChanged(parameters: TrackSelectionParameters) =
        target.onTrackSelectionParametersChanged(parameters)
    override fun onPlayerStateChanged(ready: Boolean, state: Int) = target.onPlayerStateChanged(ready, state)
    override fun onPlaybackStateChanged(state: Int) = target.onPlaybackStateChanged(state)
    override fun onPlayWhenReadyChanged(ready: Boolean, reason: Int) = target.onPlayWhenReadyChanged(ready, reason)
    override fun onPlaybackSuppressionReasonChanged(reason: Int) = target.onPlaybackSuppressionReasonChanged(reason)
    override fun onIsPlayingChanged(playing: Boolean) = target.onIsPlayingChanged(playing)
    override fun onRepeatModeChanged(mode: Int) = target.onRepeatModeChanged(mode)
    override fun onShuffleModeEnabledChanged(enabled: Boolean) = target.onShuffleModeEnabledChanged(enabled)
    override fun onPlayerError(error: PlaybackException) = target.onPlayerError(error)
    override fun onPlayerErrorChanged(error: PlaybackException?) = target.onPlayerErrorChanged(error)
    override fun onPositionDiscontinuity(reason: Int) = target.onPositionDiscontinuity(reason)
    override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) =
        target.onPositionDiscontinuity(old, new, reason)
    override fun onPlaybackParametersChanged(parameters: PlaybackParameters) = target.onPlaybackParametersChanged(parameters)
    override fun onSeekBackIncrementChanged(ms: Long) = target.onSeekBackIncrementChanged(ms)
    override fun onSeekForwardIncrementChanged(ms: Long) = target.onSeekForwardIncrementChanged(ms)
    override fun onMaxSeekToPreviousPositionChanged(ms: Long) = target.onMaxSeekToPreviousPositionChanged(ms)
    override fun onVideoSizeChanged(size: VideoSize) = target.onVideoSizeChanged(size)
    override fun onSurfaceSizeChanged(width: Int, height: Int) = target.onSurfaceSizeChanged(width, height)
    override fun onRenderedFirstFrame() = target.onRenderedFirstFrame()
    override fun onAudioSessionIdChanged(id: Int) = target.onAudioSessionIdChanged(id)
    override fun onAudioAttributesChanged(attributes: AudioAttributes) = target.onAudioAttributesChanged(attributes)
    override fun onVolumeChanged(volume: Float) = target.onVolumeChanged(volume)
    override fun onSkipSilenceEnabledChanged(enabled: Boolean) = target.onSkipSilenceEnabledChanged(enabled)
    override fun onCues(cues: List<Cue>) = target.onCues(cues)
    override fun onCues(group: CueGroup) = target.onCues(group)
    override fun onMetadata(metadata: Metadata) = target.onMetadata(metadata)
    override fun onDeviceInfoChanged(info: DeviceInfo) = target.onDeviceInfoChanged(info)
    override fun onDeviceVolumeChanged(volume: Int, muted: Boolean) = target.onDeviceVolumeChanged(volume, muted)
}
