package com.korenskoy.yandexmusic.presentation.main.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.player.BackgroundWork.Policy
import com.korenskoy.yandexmusic.data.player.PlaybackJournal
import com.korenskoy.yandexmusic.data.player.PlaybackJournal.Event
import com.korenskoy.yandexmusic.data.player.PlaybackJournal.Kind
import com.korenskoy.yandexmusic.data.player.ProcessExits
import com.korenskoy.yandexmusic.data.player.Recovery
import com.korenskoy.yandexmusic.presentation.hifi.ActionWindow
import com.korenskoy.yandexmusic.presentation.hifi.GlassPillButton
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.hifi.hifiGlass
import java.text.SimpleDateFormat
import java.util.Date

internal fun Policy.titleResource(): Int = when (this) {
    Policy.RESTRICTED -> R.string.background_limited
    Policy.OPTIMIZED -> R.string.background_normal
    Policy.EXEMPT -> R.string.background_unrestricted
    Policy.UNKNOWN -> R.string.background_unavailable
}

/** KILLED is reconstructed at startup. Its payload is the process exit time, or the last saved playback sample. */
internal fun Event.observedAt(): Long = if (kind == Kind.KILLED && valueMs > 0L) valueMs else atMs

internal fun lastInterruption(snapshot: PlaybackJournal.Snapshot): Event? =
    snapshot.events.asSequence().filter {
        when (it.kind) {
            Kind.KILLED -> it.detail != ProcessExits.USER && it.detail != ProcessExits.UPDATED
            Kind.PAUSED -> it.cause?.byListener != true
            Kind.STALL, Kind.OUTPUT_STALL, Kind.WAVE_STUCK -> true
            Kind.ERROR -> when (Recovery.entries.getOrNull(it.count)) {
                Recovery.STOP, Recovery.SKIP, null -> true
                Recovery.RESUME_FROM_COPY, Recovery.CONTINUE_OFFLINE, Recovery.RETRY -> false
            }
            else -> false
        }
    }.maxByOrNull { it.observedAt() }

@Composable
internal fun BackgroundDetails(
    policy: Policy,
    snapshot: PlaybackJournal.Snapshot,
    time: SimpleDateFormat,
    onSettings: () -> Unit,
    makerName: String?,
    onMaker: () -> Unit,
    onClose: () -> Unit
) {
    val event = lastInterruption(snapshot)
    val interrupted = event != null
    val palette = HiFi.palette
    val restricted = policy == Policy.RESTRICTED
    val shape = RoundedCornerShape(20.dp)
    ActionWindow(stringResource(R.string.background_work), "background_work", onClose) {
        Column(
            Modifier.fillMaxWidth().hifiGlass(shape).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                stringResource(if (restricted) R.string.background_warning else R.string.background_battery).uppercase(),
                color = if (restricted) palette.warning else palette.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.Bold
            )
            Text(stringResource(policy.titleResource()), color = palette.textPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text(
                stringResource(when (policy) {
                    Policy.RESTRICTED -> R.string.background_limited_hint
                    Policy.OPTIMIZED -> R.string.background_normal_hint
                    Policy.EXEMPT -> R.string.background_unrestricted_hint
                    Policy.UNKNOWN -> R.string.background_unavailable_hint
                }),
                color = palette.textSecondary, fontSize = 15.sp, lineHeight = 21.sp
            )
            GlassPillButton(stringResource(R.string.background_settings), onSettings, Modifier.fillMaxWidth())
            if (makerName != null && event?.kind == Kind.KILLED && ProcessExits.closedByThePhone(event.detail)) {
                GlassPillButton(stringResource(R.string.background_manufacturer, makerName), onMaker, Modifier.fillMaxWidth())
            }
        }
        Text(stringResource(R.string.background_last).uppercase(), color = palette.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        Column(
            Modifier.fillMaxWidth().hifiGlass(shape).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                stringResource(if (interrupted) R.string.background_interrupted else R.string.background_no_stop),
                color = palette.textPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold
            )
            val detail = when {
                event == null -> stringResource(R.string.background_no_stop_hint)
                event.kind == Kind.KILLED && event.detail == null ->
                    stringResource(R.string.background_unknown_time, time.format(Date(event.observedAt())))
                else -> stringResource(
                    R.string.background_event_time, time.format(Date(event.observedAt())), eventText(LocalResources.current, event)
                )
            }
            Text(detail, color = palette.textSecondary, fontSize = 14.sp, lineHeight = 20.sp)
        }
        Text(stringResource(R.string.background_refresh), color = palette.textSecondary, fontSize = 13.sp, lineHeight = 18.sp)
    }
}
