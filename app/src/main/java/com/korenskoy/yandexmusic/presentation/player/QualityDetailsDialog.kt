package com.korenskoy.yandexmusic.presentation.player

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.korenskoy.yandexmusic.presentation.hifi.HiFiDialogAction
import com.korenskoy.yandexmusic.presentation.hifi.HiFiAlertDialog
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.player.PlaybackController

/** What the player streams and every variant the server offered for the track. */
@Composable
fun QualityDetailsDialog(details: PlaybackController.QualityDetails, onDismiss: () -> Unit) {
    val palette = HiFi.palette
    HiFiAlertDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.quality_details_title),
        content = {
            Column {
                Text(
                    stringResource(R.string.quality_details_playing, details.playing ?: stringResource(R.string.quality_undetected)),
                    color = palette.textPrimary, fontSize = 15.sp
                )
                details.source?.let {
                    Text(stringResource(R.string.quality_source, it), color = palette.textSecondary, fontSize = 14.sp)
                }
                details.offered?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.quality_details_offered, it), color = palette.textSecondary, fontSize = 14.sp)
                }
                details.hasPlus?.let { hasPlus ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(if (hasPlus) R.string.quality_details_plus_active else R.string.quality_details_plus_inactive),
                        color = if (hasPlus) palette.success else palette.warning,
                        fontSize = 14.sp
                    )
                }
            }
        },
        confirm = { HiFiDialogAction(stringResource(R.string.quality_details_ok), onDismiss) }
    )
}
