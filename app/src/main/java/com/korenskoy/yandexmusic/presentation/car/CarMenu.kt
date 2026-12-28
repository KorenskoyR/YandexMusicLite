package com.korenskoy.yandexmusic.presentation.car

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Lyrics
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Shuffle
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.domain.model.RepeatMode
import com.korenskoy.yandexmusic.presentation.hifi.ActionWindow
import com.korenskoy.yandexmusic.presentation.hifi.GlassPillButton
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.hifi.HiFiAlertDialog
import com.korenskoy.yandexmusic.presentation.hifi.HiFiDialogAction
import com.korenskoy.yandexmusic.presentation.hifi.HiFiDialogActionKind
import com.korenskoy.yandexmusic.presentation.hifi.hifiAnodized
import com.korenskoy.yandexmusic.presentation.hifi.hifiGlass

private data class CarAction(
    val icon: ImageVector,
    val title: String,
    val action: (() -> Unit)?,
    val selected: Boolean = false,
    val description: String = title,
    val state: String? = null,
    val keepOpen: Boolean = false
)

@Composable
internal fun CarMenu(
    active: CarSource?,
    lyricsOpen: Boolean,
    returnToWave: Boolean,
    repeatMode: RepeatMode,
    shuffled: Boolean,
    onWave: () -> Unit,
    onLibrary: () -> Unit,
    onRadio: () -> Unit,
    onLyrics: (() -> Unit)?,
    onTrackWave: (() -> Unit)?,
    onShare: (() -> Unit)?,
    onAdd: (() -> Unit)?,
    onRepeat: (() -> Unit)?,
    onShuffle: (() -> Unit)?,
    onExit: () -> Unit,
    onClose: () -> Unit
) {
    val items = listOf(
        CarAction(Icons.Rounded.Waves, stringResource(R.string.car_source_wave), onWave, active == CarSource.WAVE),
        CarAction(Icons.Rounded.LibraryMusic, stringResource(R.string.car_source_music), onLibrary, active == CarSource.LIKED || active == CarSource.DOWNLOADED),
        CarAction(Icons.Rounded.Radio, stringResource(R.string.car_source_radio), onRadio, active == CarSource.RADIO),
        CarAction(
            Icons.Rounded.Lyrics, stringResource(R.string.lyrics_short), onLyrics, lyricsOpen,
            description = stringResource(if (lyricsOpen) R.string.lyrics_hide else R.string.lyrics_show)
        ),
        CarAction(Icons.Rounded.Waves, stringResource(if (returnToWave) R.string.wave_back_to_mine else R.string.wave_by_track), onTrackWave),
        CarAction(Icons.Rounded.Share, stringResource(R.string.cd_share), onShare),
        CarAction(
            if (repeatMode == RepeatMode.ONE) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat,
            stringResource(R.string.cd_repeat), onRepeat, repeatMode != RepeatMode.OFF,
            state = stringResource(when (repeatMode) {
                RepeatMode.ONE -> R.string.interface_player_repeat_one
                RepeatMode.ALL -> R.string.interface_player_repeat_all
                RepeatMode.OFF -> R.string.interface_player_off
            }),
            keepOpen = true
        ),
        CarAction(
            Icons.Rounded.Shuffle, stringResource(R.string.cd_shuffle), onShuffle, shuffled,
            state = stringResource(if (shuffled) R.string.interface_player_on else R.string.interface_player_off),
            keepOpen = true
        )
    )
    ActionWindow(
        title = stringResource(R.string.interface_menu), tag = "carMenu", onClose = onClose,
        maxWidth = 860.dp,
        footer = {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally)
            ) {
                if (onAdd != null) {
                    GlassPillButton(
                        stringResource(R.string.car_playlists_title),
                        onClick = { onClose(); onAdd() }, icon = Icons.AutoMirrored.Rounded.PlaylistAdd,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                }
                GlassPillButton(
                    stringResource(R.string.interface_car_exit),
                    onClick = { onClose(); onExit() }, icon = Icons.AutoMirrored.Rounded.ArrowBack,
                    modifier = Modifier.weight(1f, fill = false)
                )
            }
        }
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val columns = when {
                maxWidth >= 570.dp -> 4
                maxWidth >= 225.dp -> 2
                else -> 1
            }
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items.chunked(columns).forEach { group ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        group.forEach { action -> MenuItem(action, onClose, Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun MenuItem(item: CarAction, onClose: () -> Unit, modifier: Modifier) {
    val palette = HiFi.palette
    val enabled = item.action != null
    val selected = enabled && item.selected
    val color = when {
        !enabled -> palette.textTertiary
        selected -> palette.onMetal
        else -> palette.textPrimary
    }
    val shape = RoundedCornerShape(18.dp)
    val state = if (enabled) item.state else stringResource(R.string.interface_player_unavailable)
    Column(
        modifier
            .heightIn(min = 88.dp)
            .then(if (selected) Modifier.hifiAnodized(shape) else Modifier.hifiGlass(shape))
            .clickable(enabled = enabled, role = Role.Button) {
                if (!item.keepOpen) onClose()
                item.action?.invoke()
            }
            .semantics(mergeDescendants = true) {
                contentDescription = item.description
                if (state != null) stateDescription = state
            }
            .padding(vertical = 10.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically)
    ) {
        Icon(item.icon, contentDescription = null, modifier = Modifier.size(26.dp), tint = color)
        Text(item.title, textAlign = TextAlign.Center, fontWeight = FontWeight.Bold, fontSize = 15.sp, color = color)
    }
}

@Composable
internal fun ExitCarDialog(onConfirm: () -> Unit, onCancel: () -> Unit) {
    HiFiAlertDialog(
        title = stringResource(R.string.interface_car_exit_confirm),
        onDismissRequest = onCancel,
        content = { Text(stringResource(R.string.interface_car_exit_hint)) },
        confirm = { HiFiDialogAction(stringResource(R.string.interface_car_exit), onConfirm) },
        dismiss = { HiFiDialogAction(stringResource(R.string.settings_cancel), onCancel, HiFiDialogActionKind.Quiet) }
    )
}
