package com.korenskoy.yandexmusic.presentation.podcast

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.hifi.HiFiAlertDialog
import com.korenskoy.yandexmusic.presentation.hifi.HiFiDialogAction
import com.korenskoy.yandexmusic.presentation.hifi.HiFiDialogActionKind
import com.korenskoy.yandexmusic.data.download.TrackOfflineState
import com.korenskoy.yandexmusic.data.podcast.PodcastDownload
import com.korenskoy.yandexmusic.data.podcast.PodcastHistoryEntry
import com.korenskoy.yandexmusic.presentation.player.TrackDownloadButton
import com.korenskoy.yandexmusic.presentation.hifi.GlassCircleButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material3.Icon
import java.util.Locale

private val SizeLocale = Locale.forLanguageTag("ru")

internal fun podcastBytesLabel(bytes: Long): String {
    val n = bytes.coerceAtLeast(0L)
    val kb = 1024L
    val mb = kb * kb
    val gb = mb * kb
    val (unit, label) = when {
        n >= gb -> gb to "ГБ"
        n >= mb -> mb to "МБ"
        n >= kb -> kb to "КБ"
        else -> return "$n Б"
    }
    val number = String.format(SizeLocale, "%.1f", n.toDouble() / unit).removeSuffix(",0")
    return "$number $label"
}

/** Unverified enclosure size is only a preview, never used to invent progress. */
internal fun downloadCaption(download: PodcastDownload?, expectedBytes: Long? = null): String? {
    if (download == null) return expectedBytes?.takeIf { it > 0L }?.let { "Размер · ≈" + podcastBytesLabel(it) }

    val loaded = download.bytes.coerceAtLeast(0L)
    val size = podcastBytesLabel(loaded)
    if (download.ready) return if (loaded > 0L) "Офлайн · $size" else "Офлайн"

    val total = download.total?.takeIf { it > 0L && it >= loaded }
    if (total == null) return "Загружается · $size / ?"
    val percent = (loaded.toDouble() / total * 100.0).toInt().coerceIn(0, 100)
    return "Загружается · $size / ${podcastBytesLabel(total)} · $percent%"
}

@Composable
internal fun PodcastDownloadControl(
    entry: PodcastHistoryEntry,
    download: PodcastDownload?,
    onAction: (PodcastAction) -> Unit,
    size: Dp = 44.dp,
    expectedBytes: Long? = entry.episode.enclosureBytes,
    isSizeLoading: Boolean = false,
) {
    var dialog by rememberSaveable(entry.feedUrl, entry.episodeKey) { mutableStateOf<TrackOfflineState?>(null) }
    val state = when {
        download?.ready == true -> TrackOfflineState.DONE
        download != null -> TrackOfflineState.DOWNLOADING
        else -> TrackOfflineState.NONE
    }
    val bytes = expectedBytes?.takeIf { it > 0L }
    LaunchedEffect(state) {
        if (dialog != state) dialog = null
    }
    if (state == TrackOfflineState.DONE) GlassCircleButton(
        onClick = { dialog = state }, contentDescription = "Удалить скачанный выпуск", size = size
    ) {
        Icon(Icons.Rounded.DeleteOutline, contentDescription = null, tint = HiFi.palette.textPrimary)
    } else TrackDownloadButton(state, {
        when (state) {
            TrackOfflineState.NONE -> {
                dialog = state
                if (bytes == null && !isSizeLoading) onAction(PodcastAction.LookupSize(entry))
            }
            TrackOfflineState.DONE -> dialog = state
            TrackOfflineState.DOWNLOADING -> onAction(PodcastAction.Download(download?.entry ?: entry)) // active download: cancel
        }
    }, size = size)

    val dismiss = { dialog = null }
    when {
        dialog == TrackOfflineState.NONE && state == TrackOfflineState.NONE -> HiFiAlertDialog(
            onDismissRequest = dismiss,
            title = "Скачать выпуск?",
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("«${entry.episode.title}»", color = HiFi.palette.textPrimary)
                    Text(when {
                        bytes != null -> "Размер: около ${podcastBytesLabel(bytes)}"
                        isSizeLoading -> "Уточняем размер…"
                        else -> "Сервер не сообщил размер."
                    }, color = HiFi.palette.textSecondary)
                }
            },
            confirm = {
                HiFiDialogAction("Скачать", { dismiss(); onAction(PodcastAction.Download(entry)) },
                    enabled = !isSizeLoading || bytes != null)
            },
            dismiss = { HiFiDialogAction("Отмена", dismiss, HiFiDialogActionKind.Quiet) }
        )
        dialog == TrackOfflineState.DONE && state == TrackOfflineState.DONE -> HiFiAlertDialog(
            onDismissRequest = dismiss,
            title = "Удалить загрузку?",
            content = { Text("«${entry.episode.title}» останется в подкасте, но будет недоступен офлайн.") },
            confirm = { HiFiDialogAction("Удалить", { dismiss(); onAction(PodcastAction.RemoveDownload(download?.entry ?: entry)) }, HiFiDialogActionKind.Danger) },
            dismiss = { HiFiDialogAction("Отмена", dismiss, HiFiDialogActionKind.Quiet) }
        )
    }
}

@Composable
internal fun PodcastDownloadIssueRow(
    message: String,
    entry: PodcastHistoryEntry?,
    onAction: (PodcastAction) -> Unit,
    showEpisodeTitle: Boolean = true,
) {
    if (showEpisodeTitle && entry != null) Text(entry.episode.title, color = HiFi.palette.textPrimary, fontSize = 13.sp)
    Text(message, color = HiFi.palette.danger, fontSize = 13.sp)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (entry != null) TextButton(onClick = { onAction(PodcastAction.Download(entry)) }) {
            Text("Повторить загрузку")
        }
        TextButton(onClick = { onAction(PodcastAction.ClearDownloadError) }) { Text("Понятно") }
    }
}
