package com.korenskoy.yandexmusic.presentation.main

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.presentation.hifi.GlassPillButton
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.hifi.HiFiLargeTitle
import com.korenskoy.yandexmusic.presentation.hifi.MetalPillButton

@Composable
internal fun LimitedAccess(vm: MainViewModel, bottom: Dp, onRadio: () -> Unit, onLibrary: (String) -> Unit) {
    val account by vm.activeAccount.collectAsStateWithLifecycle()
    val checking by vm.plusChecking.collectAsStateWithLifecycle()
    val downloads by vm.downloadAccess.collectAsStateWithLifecycle()
    val expired = account?.plusMissing == true
    Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 540.dp).verticalScroll(rememberScrollState()).padding(20.dp)
            .padding(bottom = bottom), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            HiFiLargeTitle(stringResource(if (expired) R.string.access_inactive else R.string.access_unverified))
            Text(stringResource(R.string.access_explain), color = HiFi.palette.textSecondary)
            MetalPillButton(stringResource(if (checking) R.string.plus_checking else R.string.access_check),
                { vm.recheckPlus() }, Modifier.fillMaxWidth(), enabled = !checking)
            GlassPillButton(stringResource(R.string.car_source_radio), onRadio, Modifier.fillMaxWidth(), Icons.Rounded.Radio)
            GlassPillButton(stringResource(R.string.access_own), { onLibrary("LOCAL") }, Modifier.fillMaxWidth(), Icons.Rounded.Folder)
            GlassPillButton(stringResource(R.string.access_saved), { onLibrary("DOWNLOADED") }, Modifier.fillMaxWidth(), Icons.Rounded.DownloadDone)
            val hint = when {
                expired -> R.string.access_kept
                downloads -> R.string.access_downloads_available
                else -> R.string.access_verify_online
            }
            Text(stringResource(hint), color = HiFi.palette.textSecondary)
        }
    }
}
