package com.korenskoy.yandexmusic.presentation.main

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.history.HISTORY_KEEP_MS
import com.korenskoy.yandexmusic.data.history.ListenEvent
import com.korenskoy.yandexmusic.presentation.hifi.*
import com.korenskoy.yandexmusic.presentation.main.components.LocalTrackMenu
import com.korenskoy.yandexmusic.presentation.main.components.TrackItem
import com.korenskoy.yandexmusic.presentation.main.components.TrackMenuLauncher
import com.korenskoy.yandexmusic.presentation.voice.VoiceHistoryAction
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

internal val LocalOpenHistory = staticCompositionLocalOf<() -> Unit> { {} }

@Composable
internal fun HistoryWindow(
    vm: MainViewModel,
    uid: String,
    request: VoiceHistoryAction,
    onMenu: (TrackDetailsDto, Long) -> Unit,
    onDismiss: () -> Unit,
    onPicked: () -> Unit
) = key(uid) {
    val dao = vm.listening.dao
    val requestId = remember(request) { vm.voiceSessionId }
    val revision = remember(request) { vm.voicePlaybackRevision }
    val generation = remember(request) { vm.voiceAccountGeneration }
    var query by remember { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var blocked by remember { mutableStateOf(false) }
    var limit by remember { mutableIntStateOf(50) }
    val yesterday = request == VoiceHistoryAction.YESTERDAY
    val take = if (query.isBlank() && !yesterday) limit else 1000
    val paused by remember { dao.paused(uid) }.collectAsStateWithLifecycle(null)
    val events by remember(take) { dao.observe(uid, System.currentTimeMillis() - HISTORY_KEEP_MS, take) }
        .collectAsStateWithLifecycle(null)
    val local by vm.localLibrary.collectAsStateWithLifecycle()
    val current by vm.currentTrack.collectAsStateWithLifecycle()
    val playing by vm.isPlaying.collectAsStateWithLifecycle()
    val day = remember { SimpleDateFormat("d MMMM yyyy", Locale.getDefault()) }
    val time = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    val today = day.format(Date())
    val previous = day.format(Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }.time)
    val groups = remember(events, query, previous, yesterday) {
        events.orEmpty().filter {
            (it.title.contains(query.trim(), true) || it.artist.contains(query.trim(), true)) &&
                (!yesterday || day.format(Date(it.heardAt)) == previous)
        }.groupBy { day.format(Date(it.heardAt)) }
    }
    fun resolve(row: ListenEvent): TrackDetailsDto? = if (row.local) {
        local.tracks.firstOrNull { it.id == row.trackId }?.let(vm::localTrack)
    } else row.track().takeUnless { it.available == false }

    fun pick(row: ListenEvent) {
        if (resolve(row)?.let(vm::playFromHistory) == true) onPicked() else {
            blocked = true
            if (request == VoiceHistoryAction.PREVIOUS) vm.resumeAfterVoice(true, requestId)
        }
    }

    LaunchedEffect(request, events != null) {
        when (request) {
            VoiceHistoryAction.PAUSE, VoiceHistoryAction.RESUME -> {
                vm.pauseHistory(uid, request == VoiceHistoryAction.PAUSE)
                onDismiss()
            }
            VoiceHistoryAction.CLEAR -> confirm = true
            VoiceHistoryAction.PREVIOUS -> if (events != null) {
                val sameProfile = generation == vm.voiceAccountGeneration && vm.activeAccount.value?.uid == uid
                if (!sameProfile || requestId != vm.voiceSessionId || revision != vm.voicePlaybackRevision) {
                    onDismiss()
                    return@LaunchedEffect
                }
                val last = events.orEmpty().drop(if (events?.firstOrNull()?.trackId == current?.idString) 1 else 0)
                last.firstOrNull()?.let { pick(it) } ?: run {
                    blocked = true
                    vm.resumeAfterVoice(true, requestId)
                }
            }
            else -> Unit
        }
    }

    val p = HiFi.palette
    AppDialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize().background(p.scrim).windowInsetsPadding(WindowInsets.safeDrawing).imePadding()
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss)
            .padding(12.dp), contentAlignment = Alignment.Center) {
            Column(Modifier.widthIn(max = 600.dp).heightIn(max = 800.dp).fillMaxSize()
                .clip(HiFiDialogDefaults.Shape).background(p.sheetFill)
                .border(1.dp, p.glassBorder, HiFiDialogDefaults.Shape)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.crash_log_close), tint = p.textPrimary)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.listen_history), color = p.textPrimary, fontSize = 18.sp)
                        Text(stringResource(if (paused == true) R.string.listen_paused else R.string.listen_private),
                            color = p.textSecondary, fontSize = 12.sp)
                    }
                    IconButton(onClick = { menu = true }) {
                        Icon(Icons.Rounded.MoreVert, stringResource(R.string.cd_track_menu), tint = p.textPrimary)
                    }
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                    item {
                        OutlinedTextField(query, { query = it }, singleLine = true,
                            placeholder = { Text(stringResource(R.string.listen_search)) },
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp))
                    }
                    if (blocked || (events != null && groups.isEmpty())) item {
                        Text(stringResource(when {
                            blocked -> R.string.listen_unavailable
                            yesterday || query.isNotBlank() -> R.string.search_nothing_found
                            else -> R.string.listen_empty
                        }), color = p.textSecondary, modifier = Modifier.padding(16.dp))
                    }
                    groups.forEach { (date, rows) ->
                        item(key = date) {
                            Text(when (date) {
                                today -> stringResource(R.string.listen_today)
                                previous -> stringResource(R.string.listen_yesterday)
                                else -> date
                            }, Modifier.padding(start = 16.dp, top = 14.dp, bottom = 4.dp), color = p.textSecondary)
                        }
                        items(rows, key = { it.event }) { row ->
                            val track = resolve(row)
                            if (track != null) {
                                CompositionLocalProvider(LocalTrackMenu provides TrackMenuLauncher { t, _ -> onMenu(t, row.event) }) {
                                    TrackItem(track, isPlaying = playing && track.idString == current?.idString,
                                        onClick = { pick(row) }, playedTime = time.format(Date(row.heardAt)))
                                }
                            } else {
                                Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(row.title, color = p.textPrimary)
                                        Text(stringResource(R.string.listen_unavailable), color = p.textSecondary)
                                    }
                                    TextButton({ vm.removeListeningEvent(row.event) }) { Text(stringResource(R.string.listen_remove)) }
                                }
                            }
                        }
                    }
                    if (events?.size == take && take < 1000) item {
                        TextButton({ limit += 50 }) { Text(stringResource(R.string.listen_more)) }
                    }
                }
            }
        }
    }

    if (menu) ActionWindow(stringResource(R.string.listen_history), "history_menu", { menu = false }) {
        TextButton({ vm.pauseHistory(uid, paused != true); menu = false }) {
            Text(stringResource(if (paused == true) R.string.listen_resume else R.string.listen_pause))
        }
        TextButton({ menu = false; confirm = true }) { Text(stringResource(R.string.listen_clear)) }
    }
    if (confirm) HiFiAlertDialog(
        { confirm = false }, stringResource(R.string.listen_confirm),
        confirm = { TextButton({ vm.clearHistory(uid); confirm = false }) { Text(stringResource(R.string.listen_clear)) } },
        dismiss = { TextButton({ confirm = false }) { Text(stringResource(R.string.settings_cancel)) } }
    )
}
