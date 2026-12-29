package com.korenskoy.yandexmusic.presentation.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.player.DeliverySnapshot
import com.korenskoy.yandexmusic.data.player.DeliverySource
import com.korenskoy.yandexmusic.data.player.DeliveryTransport
import com.korenskoy.yandexmusic.data.player.DeliveryWarning
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.hifi.HiFiAlertDialog
import com.korenskoy.yandexmusic.presentation.hifi.HiFiDialogAction
import com.korenskoy.yandexmusic.presentation.hifi.LocalLinkState
import com.korenskoy.yandexmusic.presentation.hifi.SignalMark
import com.korenskoy.yandexmusic.presentation.hifi.hifiRecessed
import com.korenskoy.yandexmusic.presentation.hifi.labelRes
import com.korenskoy.yandexmusic.presentation.main.components.titleRes
import java.util.Locale
import kotlinx.coroutines.delay

@Composable
internal fun PlayerDeliveryButton(onClick: () -> Unit) {
    val level = LocalLinkState.current
    val label = stringResource(level.labelRes)
    Box(
        Modifier.size(44.dp).clip(CircleShape)
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.delivery_title), onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center
    ) {
        Box(Modifier.size(38.dp, 28.dp).hifiRecessed(14.dp), contentAlignment = Alignment.Center) {
            SignalMark(level.bars, 16.dp, HiFi.palette.textPrimary)
        }
    }
}

/** Read the player's existing measurements only while the dialog is on screen. */
@Composable
internal fun DeliveryDetailsDialog(readSnapshot: () -> DeliverySnapshot, onDismiss: () -> Unit) {
    val owner = LocalLifecycleOwner.current
    val read by rememberUpdatedState(readSnapshot)
    var snapshot by remember { mutableStateOf<DeliverySnapshot?>(null) }
    LaunchedEffect(owner) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                snapshot = read()
                delay(1_500)
            }
        }
    }
    val details = snapshot ?: return
    HiFiAlertDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.delivery_title),
        content = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                DeliveryRow(R.string.delivery_level, stringResource(details.level.labelRes))
                details.warning?.let { DeliveryRow(R.string.delivery_reason, stringResource(it.labelRes)) }
                DeliveryRow(R.string.delivery_transport, stringResource(details.transport.labelRes))
                val current = details.source == DeliverySource.STREAM && details.warning == null &&
                    details.speedAgeMs?.let { it < 5_000L } == true
                DeliveryRow(
                    if (current) R.string.delivery_speed else R.string.delivery_last_sample,
                    measuredSpeed(details.speedKbps, if (current) null else details.speedAgeMs)
                )
                DeliveryRow(R.string.delivery_quality, stringResource(details.quality.titleRes))
                DeliveryRow(R.string.delivery_format, details.format?.takeIf(String::isNotBlank) ?: stringResource(R.string.delivery_unknown))
                DeliveryRow(R.string.delivery_source, stringResource(details.source.labelRes))
                DeliveryRow(R.string.delivery_ready, details.readyTracks.toString())
            }
        },
        confirm = { HiFiDialogAction(stringResource(R.string.quality_details_ok), onDismiss) }
    )
}

@Composable
private fun DeliveryRow(label: Int, value: String) {
    val palette = HiFi.palette
    BoxWithConstraints(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
        if (maxWidth < 255.dp) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(stringResource(label), color = palette.textSecondary, fontSize = 14.sp, lineHeight = 19.sp)
                Text(value, color = palette.textPrimary, fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold)
            }
        } else {
            Row(
                Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    stringResource(label), Modifier.weight(0.47f),
                    color = palette.textSecondary, fontSize = 14.sp, lineHeight = 19.sp
                )
                Text(
                    value, Modifier.weight(0.53f), color = palette.textPrimary, textAlign = TextAlign.End,
                    fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
    HorizontalDivider(color = palette.hairline)
}

@Composable
private fun measuredSpeed(kbps: Long?, ageMs: Long?): String {
    val speed = speedLabel(kbps)
    if (kbps == null || ageMs == null) return speed
    return when {
        ageMs < 5_000 -> stringResource(R.string.delivery_just_now, speed)
        ageMs < 60_000 -> stringResource(R.string.delivery_seconds_ago, speed, ageMs / 1_000)
        else -> stringResource(R.string.delivery_minutes_ago, speed, ageMs / 60_000)
    }
}

private val DeliveryWarning.labelRes: Int
    get() = when (this) {
        DeliveryWarning.NETWORK_ERROR -> R.string.delivery_network_error
        DeliveryWarning.SLOW -> R.string.delivery_slow
        DeliveryWarning.BUFFER -> R.string.delivery_buffer
        DeliveryWarning.RECOVERING -> R.string.delivery_recovering
    }

@Composable
private fun speedLabel(kbps: Long?): String = when {
    kbps == null || kbps <= 0 -> stringResource(R.string.delivery_no_measurement)
    kbps < 1_000 -> stringResource(R.string.delivery_kbps, kbps)
    else -> stringResource(R.string.delivery_mbps, String.format(Locale.forLanguageTag("ru"), "%.1f", kbps / 1_000.0))
}

private val DeliveryTransport.labelRes: Int
    get() = when (this) {
        DeliveryTransport.WIFI -> R.string.delivery_wifi
        DeliveryTransport.CELLULAR -> R.string.delivery_mobile
        DeliveryTransport.ETHERNET -> R.string.delivery_ethernet
        DeliveryTransport.OTHER -> R.string.delivery_other
        DeliveryTransport.NONE -> R.string.delivery_none
    }

private val DeliverySource.labelRes: Int
    get() = when (this) {
        DeliverySource.CACHE -> R.string.delivery_cache
        DeliverySource.DOWNLOAD -> R.string.settings_group_downloads
        DeliverySource.STREAM -> R.string.delivery_stream
        DeliverySource.LOCAL -> R.string.quality_local
        DeliverySource.RADIO -> R.string.radio_title
        DeliverySource.UNKNOWN -> R.string.delivery_unknown
    }
