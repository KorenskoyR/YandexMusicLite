package com.korenskoy.yandexmusic.data.player

import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Metadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi

/**
 * Keep callbacks consistent with the queue's commands. Kotlin interface delegation skips
 * Java default methods, including all Player.Listener callbacks. Forward each one explicitly.
 */
@OptIn(UnstableApi::class)
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
internal class SessionCommandListener(
    private val target: Player.Listener,
    private val commands: () -> Player.Commands
) : Player.Listener {
    override fun onEvents(player: Player, events: Player.Events) = target.onEvents(player, events)
    override fun onTimelineChanged(timeline: Timeline, reason: Int) = target.onTimelineChanged(timeline, reason)
    override fun onMediaItemTransition(item: MediaItem?, reason: Int) = target.onMediaItemTransition(item, reason)
    override fun onTracksChanged(value: Tracks) = target.onTracksChanged(value)
    override fun onMediaMetadataChanged(value: MediaMetadata) = target.onMediaMetadataChanged(value)
    override fun onPlaylistMetadataChanged(value: MediaMetadata) = target.onPlaylistMetadataChanged(value)
    override fun onIsLoadingChanged(value: Boolean) = target.onIsLoadingChanged(value)
    override fun onLoadingChanged(value: Boolean) = target.onLoadingChanged(value)
    override fun onAvailableCommandsChanged(value: Player.Commands) = target.onAvailableCommandsChanged(commands())
    override fun onTrackSelectionParametersChanged(value: TrackSelectionParameters) =
        target.onTrackSelectionParametersChanged(value)
    override fun onPlayerStateChanged(playWhenReady: Boolean, state: Int) =
        target.onPlayerStateChanged(playWhenReady, state)
    override fun onPlaybackStateChanged(value: Int) = target.onPlaybackStateChanged(value)
    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) =
        target.onPlayWhenReadyChanged(playWhenReady, reason)
    override fun onPlaybackSuppressionReasonChanged(value: Int) = target.onPlaybackSuppressionReasonChanged(value)
    override fun onIsPlayingChanged(value: Boolean) = target.onIsPlayingChanged(value)
    override fun onRepeatModeChanged(value: Int) = target.onRepeatModeChanged(value)
    override fun onShuffleModeEnabledChanged(value: Boolean) = target.onShuffleModeEnabledChanged(value)
    override fun onPlayerError(value: PlaybackException) = target.onPlayerError(value)
    override fun onPlayerErrorChanged(value: PlaybackException?) = target.onPlayerErrorChanged(value)
    override fun onPositionDiscontinuity(value: Int) = target.onPositionDiscontinuity(value)
    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) =
        target.onPositionDiscontinuity(oldPosition, newPosition, reason)
    override fun onPlaybackParametersChanged(value: PlaybackParameters) = target.onPlaybackParametersChanged(value)
    override fun onSeekBackIncrementChanged(value: Long) = target.onSeekBackIncrementChanged(value)
    override fun onSeekForwardIncrementChanged(value: Long) = target.onSeekForwardIncrementChanged(value)
    override fun onMaxSeekToPreviousPositionChanged(value: Long) = target.onMaxSeekToPreviousPositionChanged(value)
    override fun onAudioSessionIdChanged(value: Int) = target.onAudioSessionIdChanged(value)
    override fun onAudioAttributesChanged(value: AudioAttributes) = target.onAudioAttributesChanged(value)
    override fun onVolumeChanged(value: Float) = target.onVolumeChanged(value)
    override fun onSkipSilenceEnabledChanged(value: Boolean) = target.onSkipSilenceEnabledChanged(value)
    override fun onDeviceInfoChanged(value: DeviceInfo) = target.onDeviceInfoChanged(value)
    override fun onDeviceVolumeChanged(volume: Int, muted: Boolean) = target.onDeviceVolumeChanged(volume, muted)
    override fun onVideoSizeChanged(value: VideoSize) = target.onVideoSizeChanged(value)
    override fun onSurfaceSizeChanged(width: Int, height: Int) = target.onSurfaceSizeChanged(width, height)
    override fun onRenderedFirstFrame() = target.onRenderedFirstFrame()
    override fun onCues(value: List<Cue>) = target.onCues(value)
    override fun onCues(value: CueGroup) = target.onCues(value)
    override fun onMetadata(value: Metadata) = target.onMetadata(value)
}
