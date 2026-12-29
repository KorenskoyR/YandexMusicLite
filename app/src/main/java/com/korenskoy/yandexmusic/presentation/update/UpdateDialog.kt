package com.korenskoy.yandexmusic.presentation.update

import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import com.korenskoy.yandexmusic.data.updater.InstallState
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.geometry.Offset
import java.util.Locale
import com.korenskoy.yandexmusic.presentation.hifi.HiFiType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.semantics.Role
import androidx.compose.material.icons.rounded.SkipNext
import com.korenskoy.yandexmusic.presentation.hifi.HiFiActivityIndicator
import com.korenskoy.yandexmusic.presentation.hifi.HiFiProgressBar
import com.korenskoy.yandexmusic.presentation.hifi.HiFiDialogDefaults
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.korenskoy.yandexmusic.presentation.hifi.AppDialog
import com.korenskoy.yandexmusic.presentation.hifi.HiFiMotion
import androidx.compose.ui.window.DialogProperties
import com.korenskoy.yandexmusic.data.updater.UpdateCheckResult

import androidx.compose.material.icons.filled.Settings

@Composable
fun UpdateDialog(
    updateInfo: UpdateCheckResult.UpdateAvailable,
    downloadProgress: Float, // -1f = idle, 0f..1f = downloading, 2f = ready to install
    statusMessage: String? = null,
    hasInstallPermission: Boolean = true,
    isSignatureMismatch: Boolean = false,
    onRequestPermission: () -> Unit = {},
    onStartDownload: () -> Unit,
    onInstall: () -> Unit,
    onShareOrSave: () -> Unit = {},
    onDismiss: () -> Unit,
    /** "Пропустить эту версию"; offered until a download starts. */
    onSkip: (() -> Unit)? = null,
    /** What Android's installer said; null while nothing is being installed. */
    installState: InstallState? = null,
    /** An earlier try at this version did not finish: the file is offered beside "Установить". */
    failedBefore: Boolean = false,
    onRetry: () -> Unit = {},
    onSaveFile: () -> Unit = {},
    permissionSettingsFailed: Boolean = false,
    onCopyLink: () -> Unit = {},
    checked: Boolean = false,
    manualPending: Boolean = false,
    onOpenApk: () -> Unit = {}
) {
    val installFailed = installState is InstallState.Failed || installState == InstallState.NoAnswer
    val installing = installState == InstallState.Started || installState == InstallState.Confirming
    val manualAvailable = checked && downloadProgress >= 2f && hasInstallPermission && !isSignatureMismatch
    val waiting = manualAvailable && (installing || manualPending)
    val offerFile = !installing && !manualPending && downloadProgress >= 2f &&
        (!hasInstallPermission || installFailed || failedBefore || permissionSettingsFailed)
    val visible = remember { MutableTransitionState(false).apply { targetState = true } }
    AppDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss
                ),
            contentAlignment = Alignment.Center
        ) {
        // The window never hides its buttons: the header stays on top, the buttons at the bottom, and what lies
        // between (the description, the size, the warnings) gives up its height and scrolls. Only on a screen too
        // short even for the header and the buttons does the whole window scroll.
        val roomy = maxHeight >= if (offerFile || (manualAvailable && !waiting)) UpdateWindowMinHeightWithFallback else UpdateWindowMinHeight
        val showSkipHint = maxHeight >= UpdateWindowRoomForHint
        // A narrow window (a third of a phone, a free window) keeps its room for the words, not for the margins
        val margin = if (maxWidth < UpdateNarrowWindow) 10.dp else 24.dp
        AnimatedVisibility(visibleState = visible, enter = HiFiMotion.windowEnter()) {
        Box(
            modifier = Modifier
                .padding(margin)
                .widthIn(max = 480.dp)
                .clip(RoundedCornerShape(28.dp))
                .background(HiFiDialogDefaults.containerColor())
                .border(
                    BorderStroke(
                        1.2.dp,
                        Brush.verticalGradient(
                            listOf(HiFi.palette.glassBorder, HiFi.palette.cardBorder)
                        )
                    ),
                    RoundedCornerShape(28.dp)
                )
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                .padding(if (maxWidth < UpdateNarrowWindow) 16.dp else 22.dp)
        ) {
            val palette = HiFi.palette
            Column(modifier = Modifier.fillMaxWidth().then(if (roomy) Modifier else Modifier.verticalScroll(rememberScrollState()))) {
                // Header Row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(Brush.linearGradient(listOf(palette.steelLight, palette.steelDark))),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.SystemUpdate,
                            contentDescription = null,
                            tint = palette.onMetal,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(if (waiting) R.string.update_manual_title else R.string.update_dostupno_obnovlenie),
                            color = palette.textPrimary,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = stringResource(R.string.cache_menu_yandex_music_lite),
                                color = palette.textSecondary,
                                fontSize = 12.sp
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(palette.pillFill)
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = "v${updateInfo.versionName}",
                                    color = palette.textPrimary,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }

                    // Close button
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(palette.pillFill)
                            .clickable { onDismiss() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.cd_zakryt),
                            tint = palette.textPrimary.copy(alpha = 0.8f),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(18.dp))

                val scroll = remember(waiting) { androidx.compose.foundation.ScrollState(0) }
                Column(if (roomy) Modifier.weight(1f, fill = false).verticalScroll(scroll) else Modifier) {
                if (waiting) CheckedUpdateWaiting() else UpdateChangelog(updateInfo)

                // Download Progress or Status Message
                if (downloadProgress in 0f..1f) {
                    Spacer(modifier = Modifier.height(16.dp))
                    val percent = (downloadProgress * 100).toInt()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = stringResource(R.string.update_zagruzka_paketa),
                            color = palette.textSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "$percent%",
                            color = palette.textPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    HiFiProgressBar(progress = { downloadProgress }, height = 8.dp)
                }

                if (statusMessage != null) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = statusMessage,
                        color = palette.danger,
                        fontSize = 12.sp
                    )
                }

                val previousAttemptFailed = failedBefore && downloadProgress >= 2f
                if (!waiting && (installFailed || previousAttemptFailed)) {
                    Spacer(modifier = Modifier.height(12.dp))
                    InstallFailedNote(installState, failedBefore = !installFailed)
                }

                if (isSignatureMismatch) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(palette.warning.copy(alpha = 0.15f))
                            .border(BorderStroke(1.dp, palette.warning.copy(alpha = 0.45f)), RoundedCornerShape(14.dp))
                            .padding(14.dp)
                    ) {
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Default.SystemUpdate,
                                    contentDescription = null,
                                    tint = palette.warning,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.update_perehod_na_ofitsialnyy_reliz),
                                    color = palette.warning,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = stringResource(R.string.update_etot_reliz_podpisan_ofitsialnym),
                                color = palette.textPrimary.copy(alpha = 0.85f),
                                fontSize = 11.sp,
                                lineHeight = 15.sp
                            )
                        }
                    }
                }

                if (!hasInstallPermission) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(palette.warning.copy(alpha = 0.12f))
                            .border(BorderStroke(1.dp, palette.warning.copy(alpha = 0.35f)), RoundedCornerShape(14.dp))
                            .clickable { onRequestPermission() }
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.Settings,
                                contentDescription = null,
                                tint = palette.warning,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = stringResource(R.string.update_trebuetsya_odin_raz_razreshit),
                                color = palette.warning,
                                fontSize = 11.sp,
                                lineHeight = 15.sp
                            )
                        }
                    }
                }

                }

                Spacer(modifier = Modifier.height(22.dp))

                // Actions
                @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
                androidx.compose.foundation.layout.FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically
                ) {
                    // Later Button
                    Box(
                        modifier = Modifier
                            .heightIn(min = 40.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { onDismiss() }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.update_pozzhe),
                            color = palette.textSecondary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }

                    if (isSignatureMismatch) {
                        Box(
                            modifier = Modifier
                                .heightIn(min = 40.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(palette.pillFill)
                                .border(BorderStroke(1.dp, palette.glassBorder), RoundedCornerShape(14.dp))
                                .clickable { onShareOrSave() }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.update_sohranit_apk),
                                color = palette.textPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2
                            )
                        }
                    }

                    if (offerFile && !isSignatureMismatch) {
                        Box(
                            modifier = Modifier
                                .heightIn(min = 40.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(palette.pillFill)
                                .border(BorderStroke(1.dp, palette.glassBorder), RoundedCornerShape(14.dp))
                                .clickable { onSaveFile() }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.update_save_file),
                                color = palette.textPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2
                            )
                        }
                        Box(
                            modifier = Modifier
                                .heightIn(min = 40.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(palette.pillFill)
                                .border(BorderStroke(1.dp, palette.glassBorder), RoundedCornerShape(14.dp))
                                .clickable { onShareOrSave() }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.update_share_apk),
                                color = palette.textPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2
                            )
                        }
                        Box(
                            modifier = Modifier
                                .heightIn(min = 40.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(palette.pillFill)
                                .border(BorderStroke(1.dp, palette.glassBorder), RoundedCornerShape(14.dp))
                                .clickable { onCopyLink() }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.update_copy_link),
                                color = palette.textPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2
                            )
                        }
                    }

                    if (manualAvailable && !waiting) {
                        Box(
                            modifier = Modifier
                                .heightIn(min = 40.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(palette.pillFill)
                                .border(BorderStroke(1.dp, palette.glassBorder), RoundedCornerShape(14.dp))
                                .clickable(role = Role.Button, onClick = onOpenApk)
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.update_manual_open),
                                color = palette.textPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    // The primary action changes only after the package has passed verification.
                    val isDownloading = downloadProgress in 0f..1f || (installing && !waiting)
                    val isReadyToInstall = downloadProgress >= 2f

                    Box(
                        modifier = Modifier
                            .heightIn(min = 40.dp)
                            .clip(CircleShape)
                            .background(Brush.verticalGradient(palette.metalEdge))
                            .padding(1.5.dp)
                            .clip(CircleShape)
                            .background(Brush.radialGradient(palette.knobFace, center = Offset.Zero, radius = 900f))
                            .clickable(enabled = !isDownloading && !manualPending, role = Role.Button) {
                                if (waiting) {
                                    onOpenApk()
                                } else if (isReadyToInstall) {
                                    if (!hasInstallPermission) {
                                        onRequestPermission()
                                    } else if (installFailed) {
                                        onRetry()
                                    } else {
                                        onInstall()
                                    }
                                } else {
                                    onStartDownload()
                                }
                            }
                            .padding(horizontal = 18.dp, vertical = 11.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (waiting) {
                                if (manualPending) {
                                    HiFiActivityIndicator(size = 16.dp)
                                    Spacer(modifier = Modifier.width(8.dp))
                                }
                                Text(
                                    text = stringResource(R.string.update_manual_open),
                                    color = palette.textPrimary,
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            } else if (isDownloading) {
                                HiFiActivityIndicator(size = 16.dp)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = stringResource(if (installing) R.string.update_installing else R.string.update_zagruzka),
                                    color = palette.textPrimary,
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            } else if (isReadyToInstall && !hasInstallPermission) {
                                Icon(
                                    imageVector = Icons.Default.Settings,
                                    contentDescription = null,
                                    tint = palette.textPrimary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.update_razreshit_v_nastroykah),
                                    color = palette.textPrimary,
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            } else if (isReadyToInstall) {
                                Icon(
                                    imageVector = Icons.Default.SystemUpdate,
                                    contentDescription = null,
                                    tint = palette.textPrimary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = stringResource(
                                        when {
                                            isSignatureMismatch -> R.string.update_open_installer
                                            installFailed -> R.string.update_retry
                                            else -> R.string.update_install
                                        }
                                    ),
                                    color = palette.textPrimary,
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Default.Download,
                                    contentDescription = null,
                                    tint = palette.textPrimary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.update_obnovit_seychas),
                                    color = palette.textPrimary,
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }

                // Not now and not this version: quiet, below the main actions, until a download starts
                if (onSkip != null && downloadProgress < 0f) {
                    Box(Modifier.fillMaxWidth().padding(top = 14.dp).height(1.dp).background(palette.hairline))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .clickable(role = Role.Button, onClick = onSkip)
                            .padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.SkipNext, contentDescription = null, tint = palette.textSecondary, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.update_skip_version), color = palette.textPrimary.copy(alpha = 0.78f), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    }
                    if (showSkipHint) {
                        Text(
                            stringResource(R.string.update_skip_hint),
                            style = HiFiType.Caption.copy(fontSize = 12.sp, lineHeight = 17.sp),
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)
                        )
                    }
                }
            }
        }
        }
        }
    }
}

@Composable
private fun CheckedUpdateWaiting() {
    val palette = HiFi.palette
    Text(stringResource(R.string.update_manual_checked), color = palette.textSecondary, fontSize = 14.sp)
    Spacer(Modifier.height(16.dp))
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.cardFill)
            .border(BorderStroke(1.dp, palette.cardBorder), RoundedCornerShape(16.dp))
            .padding(15.dp)
            .semantics { liveRegion = LiveRegionMode.Polite }
    ) {
        Text(
            stringResource(R.string.update_manual_waiting), color = palette.textPrimary,
            fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 20.sp
        )
        Spacer(Modifier.height(4.dp))
        Text(
            stringResource(R.string.update_manual_explain), color = palette.textSecondary,
            fontSize = 13.sp, lineHeight = 18.sp
        )
    }
}

@Composable
private fun UpdateChangelog(updateInfo: UpdateCheckResult.UpdateAvailable) {
    val palette = HiFi.palette
    // Changelog Card
    Text(
        text = stringResource(R.string.update_chto_novogo_v_etoy),
        color = palette.textPrimary.copy(alpha = 0.85f),
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold
    )
    Spacer(modifier = Modifier.height(8.dp))

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 180.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(palette.cardFill)
            .border(
                BorderStroke(1.dp, palette.cardBorder),
                RoundedCornerShape(16.dp)
            )
            .padding(14.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Text(
            text = updateInfo.changelog,
            color = palette.textPrimary.copy(alpha = 0.78f),
            fontSize = 12.5.sp,
            lineHeight = 18.sp
        )
    }

    if (updateInfo.apkSizeBytes > 0) {
        Spacer(modifier = Modifier.height(8.dp))
        val sizeMb = String.format(Locale.US, "%.2f", updateInfo.apkSizeBytes / (1024f * 1024f))
        Text(
            text = stringResource(R.string.update_file_size, sizeMb),
            color = palette.textTertiary,
            fontSize = 11.sp
        )
    }
}

/** Below this the update window scrolls as a whole; above it only the part between the header and the buttons does. */
private val UpdateWindowMinHeight = 280.dp

/** With 4-5 fallback action buttons shown, short windows scroll as a whole so no button overflows. */
private val UpdateWindowMinHeightWithFallback = 520.dp

/** Narrower than this the window keeps small margins around it. */
private val UpdateNarrowWindow = 400.dp

/** The note under "Пропустить эту версию" only where the screen has room for it. */
private val UpdateWindowRoomForHint = 560.dp

/** «Обновление не установилось», with the system's own words when it gave any (or a note about an earlier try). */
@Composable
private fun InstallFailedNote(state: InstallState?, failedBefore: Boolean) {
    val text = when {
        failedBefore -> stringResource(R.string.update_failed_before)
        state == InstallState.NoAnswer -> stringResource(R.string.update_failed_no_answer)
        state is InstallState.Failed && !state.reason.isNullOrBlank() -> stringResource(R.string.update_failed_reason, state.reason)
        else -> stringResource(R.string.update_failed_unknown)
    }
    val palette = HiFi.palette
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(palette.warning.copy(alpha = 0.12f))
            .border(BorderStroke(1.dp, palette.warning.copy(alpha = 0.4f)), RoundedCornerShape(14.dp))
            .padding(14.dp)
            .semantics { liveRegion = LiveRegionMode.Polite }
    ) {
        if (!failedBefore) {
            Text(stringResource(R.string.update_failed_title), color = palette.warning, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Spacer(modifier = Modifier.height(4.dp))
        }
        Text(text, color = palette.textPrimary.copy(alpha = 0.86f), fontSize = 12.5.sp, lineHeight = 18.sp)
    }
}
