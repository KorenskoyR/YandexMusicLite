package com.korenskoy.yandexmusic.presentation.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.Lyrics
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Waves
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.download.TrackOfflineState
import com.korenskoy.yandexmusic.domain.model.RepeatMode
import com.korenskoy.yandexmusic.presentation.hifi.ActionWindow
import com.korenskoy.yandexmusic.presentation.hifi.GlassPillButton
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.hifi.hifiGlass

@Composable
internal fun PlayerMenu(
    title: String,
    offline: TrackOfflineState?,
    onDownload: () -> Unit,
    onAddToPlaylist: (() -> Unit)?,
    onTrackWave: (() -> Unit)?,
    lyricsOpen: Boolean,
    onLyrics: (() -> Unit)?,
    repeatMode: RepeatMode,
    onRepeat: (() -> Unit)?,
    shuffled: Boolean,
    onShuffle: (() -> Unit)?,
    timerActive: Boolean,
    onTimer: () -> Unit,
    onClose: () -> Unit
) {
    // Toggles update the open menu; actions opening another window release this dialog first.
    fun closeThenRun(action: (() -> Unit)?): (() -> Unit)? =
        if (action == null) null else ({ onClose(); action() })

    ActionWindow(title, "playerMenu", onClose) {
        Column(Modifier.fillMaxWidth().hifiGlass(RoundedCornerShape(20.dp))) {
            val downloadName = stringResource(when (offline) {
                TrackOfflineState.DOWNLOADING -> R.string.track_download_stop
                TrackOfflineState.DONE -> R.string.track_on_device
                else -> R.string.track_download
            })
            MenuRow(
                icon = when (offline) {
                    TrackOfflineState.DOWNLOADING -> Icons.Rounded.Stop
                    TrackOfflineState.DONE -> Icons.Rounded.DownloadDone
                    else -> Icons.Rounded.Download
                },
                label = if (offline == TrackOfflineState.DOWNLOADING || offline == TrackOfflineState.DONE) downloadName
                    else stringResource(R.string.interface_player_download),
                description = downloadName,
                action = closeThenRun(onDownload.takeIf { offline != null }),
                first = true
            )
            MenuRow(
                Icons.AutoMirrored.Filled.PlaylistAdd, stringResource(R.string.car_playlists_title),
                closeThenRun(onAddToPlaylist), description = stringResource(R.string.track_context_menu_dobavit_v_pleylist)
            )
            MenuRow(
                Icons.Rounded.Lyrics, stringResource(if (lyricsOpen) R.string.lyrics_hide else R.string.lyrics_show),
                closeThenRun(onLyrics), unavailable = stringResource(R.string.interface_player_unavailable_lyrics)
            )
            MenuRow(
                Icons.Rounded.Waves, stringResource(R.string.wave_by_track),
                closeThenRun(onTrackWave), description = stringResource(R.string.wave_by_track_cd)
            )
        }
        Column(Modifier.fillMaxWidth().hifiGlass(RoundedCornerShape(20.dp))) {
            val modesHint = stringResource(R.string.interface_player_modes_hint)
            val enabled = stringResource(R.string.interface_player_on)
            val disabled = stringResource(R.string.interface_player_off)
            MenuRow(
                icon = if (repeatMode == RepeatMode.ONE) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat,
                label = stringResource(R.string.cd_repeat), action = onRepeat,
                state = when (repeatMode) {
                    RepeatMode.OFF -> disabled
                    RepeatMode.ALL -> stringResource(R.string.interface_player_repeat_all)
                    RepeatMode.ONE -> stringResource(R.string.interface_player_repeat_one)
                },
                unavailable = modesHint, first = true
            )
            MenuRow(
                Icons.Rounded.Shuffle, stringResource(R.string.cd_shuffle),
                action = onShuffle, state = if (shuffled) enabled else disabled, unavailable = modesHint
            )
            MenuRow(
                Icons.Default.Bedtime, stringResource(R.string.cd_sleep_timer),
                action = closeThenRun(onTimer), state = enabled.takeIf { timerActive }
            )
        }
    }
}

@Composable
private fun MenuRow(
    icon: ImageVector,
    label: String,
    action: (() -> Unit)?,
    description: String = label,
    state: String? = null,
    unavailable: String = stringResource(R.string.interface_player_unavailable),
    first: Boolean = false
) {
    val palette = HiFi.palette
    val enabled = action != null
    val color = if (enabled) palette.textPrimary else palette.textSecondary
    val detail = if (enabled) state else unavailable
    if (!first) Spacer(Modifier.fillMaxWidth().height(1.dp).background(palette.hairline))
    Row(
        Modifier.fillMaxWidth().heightIn(min = 54.dp)
            .clickable(enabled = enabled, role = Role.Button) { action?.invoke() }
            .semantics(mergeDescendants = true) {
                contentDescription = description
                if (detail != null) stateDescription = detail
            }
            .padding(vertical = 10.dp, horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp), tint = color)
        Column(Modifier.weight(1f)) {
            Text(label, color = color, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            if (!enabled) Text(unavailable, color = palette.textSecondary, fontSize = 13.sp, lineHeight = 17.sp)
        }
        if (enabled && state != null) Text(state, color = palette.textSecondary, fontSize = 14.sp)
    }
}

@Composable
internal fun SleepTimerWindow(
    active: Boolean, allowEndOfTrack: Boolean, onMinutes: (Int) -> Unit, onEndOfTrack: () -> Unit,
    onCancel: () -> Unit, onClose: () -> Unit
) {
    ActionWindow(stringResource(R.string.cd_sleep_timer), "sleepTimer", onClose, maxWidth = 350.dp) {
        for (minutes in listOf(15, 30, 45, 60)) {
            GlassPillButton(
                stringResource(R.string.sleep_minutes, minutes), modifier = Modifier.fillMaxWidth(),
                onClick = { onClose(); onMinutes(minutes) }
            )
        }
        if (allowEndOfTrack) {
            GlassPillButton(
                stringResource(R.string.sleep_end_of_track), modifier = Modifier.fillMaxWidth(),
                onClick = { onClose(); onEndOfTrack() }
            )
        }
        if (active) {
            GlassPillButton(
                stringResource(R.string.sleep_off), modifier = Modifier.fillMaxWidth(),
                onClick = { onClose(); onCancel() }
            )
        }
    }
}
