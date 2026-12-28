package com.korenskoy.yandexmusic.presentation.main.components

import android.app.TimePickerDialog
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.Brightness6
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.Refresh
import com.korenskoy.yandexmusic.data.security.AppIntegrity
import com.korenskoy.yandexmusic.domain.model.AppThemeMode
import com.korenskoy.yandexmusic.domain.model.AutoStartMode
import com.korenskoy.yandexmusic.domain.model.ThemePolicy
import com.korenskoy.yandexmusic.domain.model.ThemeScheduleType
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.WindowInsets
import com.korenskoy.yandexmusic.data.player.BackgroundWork
import com.korenskoy.yandexmusic.presentation.voice.LocalVoiceOverlays
import com.korenskoy.yandexmusic.presentation.voice.VoicePage
import com.korenskoy.yandexmusic.presentation.voice.VoiceSectionAnchor
import com.korenskoy.yandexmusic.data.player.SoundQuality
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.Usb
import com.korenskoy.yandexmusic.data.download.RemovableDrives
import com.korenskoy.yandexmusic.presentation.car.carWidePossible
import androidx.compose.material.icons.rounded.ViewColumn
import com.korenskoy.yandexmusic.domain.model.CarLayout
import androidx.compose.material.icons.rounded.Waves
import com.korenskoy.yandexmusic.domain.model.MiniOnWave
import androidx.compose.material.icons.rounded.Timeline
import android.content.ActivityNotFoundException
import android.util.Log
import androidx.activity.result.contract.ActivityResultContracts
import com.korenskoy.yandexmusic.domain.model.CarUnderCover
import com.korenskoy.yandexmusic.data.download.StorageStatus
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager.Place
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.Login
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.Animation
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.DirectionsCar
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Equalizer
import androidx.compose.material.icons.rounded.Explicit
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.SdCard
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.SwipeLeft
import androidx.compose.material.icons.rounded.Update
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.type
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.focusGroup
import com.korenskoy.yandexmusic.presentation.hifi.remoteFocus
import com.korenskoy.yandexmusic.presentation.hifi.remoteLayer
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.korenskoy.yandexmusic.presentation.hifi.AppDialog
import androidx.compose.ui.window.DialogProperties
import com.korenskoy.yandexmusic.BuildConfig
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.domain.model.AnimationMode
import com.korenskoy.yandexmusic.domain.model.StartMusic
import com.korenskoy.yandexmusic.domain.model.StartPage
import com.korenskoy.yandexmusic.presentation.hifi.GlassCircleButton
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.hifi.HiFiMotion
import com.korenskoy.yandexmusic.presentation.hifi.HiFiSegmented
import com.korenskoy.yandexmusic.presentation.hifi.HiFiSwitch
import com.korenskoy.yandexmusic.presentation.hifi.HiFiType
import com.korenskoy.yandexmusic.presentation.hifi.IconPlaque
import kotlin.math.roundToInt

private const val SOURCE_URL = "https://github.com/KorenskoyR/YandexMusicLite"
private const val LICENSE_URL = "https://github.com/KorenskoyR/YandexMusicLite/blob/main/LICENSE"

/**
 * Settings: a short root list (the account card and three sections), and one page per section. On a
 * side (head unit, phone on its side) the sections stay on the left and the open one fills the right.
 */
@Composable
fun SettingsSheet(
    state: SettingsUiState,
    actions: SettingsActions,
    onDismiss: () -> Unit,
    initialPage: SettingsPage? = null
) {
    val isLandscape = com.korenskoy.yandexmusic.utils.isLandscapeWindow()
    // Two panes (the sections beside the page) only where both have room: a lying window of a split screen
    // (480 dp) cut the page's choices and buttons; narrower ones go page by page, as standing
    val twoPanes = isLandscape && com.korenskoy.yandexmusic.utils.currentWindowSizeDp().widthDp >= SETTINGS_TWO_PANES_DP
    val palette = HiFi.palette
    val context = LocalContext.current
    LaunchedEffect(Unit) { AppIntegrity.probeUi(context) }
    val visible = remember { MutableTransitionState(false).apply { targetState = true } }
    LaunchedEffect(visible.currentState, visible.targetState) {
        if (!visible.targetState && visible.isIdle) onDismiss()
    }
    val close = { visible.targetState = false }

    var confirmLogout by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var pageName by rememberSaveable(initialPage, state.profileKey) { mutableStateOf(initialPage?.name) }
    val selectedPage = pageName?.let { SettingsPage.valueOf(it) }
    val overlayPage = selectedPage?.takeIf { it.isDisplayPage }
    val page = if (overlayPage == null) selectedPage else SettingsPage.INTERFACE
    // On a side there is always an open section; in portrait Back first returns to the root list

    val pageActions = actions.copyWith(onLogout = { confirmLogout = true }, onClearDownloads = { confirmClear = true }, close = close)

    AppDialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        // Inside the dialog's window: Back there first steps out of a page to the root list, then closes
        BackHandler(enabled = !twoPanes && page != null) { pageName = page?.parent?.name }
        // Lying, a sub-page steps back to its page in the pane
        BackHandler(enabled = twoPanes && page?.parent != null) { pageName = page?.parent?.name }
        Box(Modifier.fillMaxSize().remoteFocus()) {
            AnimatedVisibility(visibleState = visible, enter = HiFiMotion.scrimEnter(), exit = HiFiMotion.scrimExit()) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.55f))
                        .focusProperties { canFocus = false }
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = close)
                )
            }
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    // Clear of every system bar on any side (a car's own panel on the left, a camera cutout, bottom nav bar);
                    // applied to the full-size container so Alignment.Center stays strictly inside the safe area
                    .windowInsetsPadding(WindowInsets.safeDrawing),
                contentAlignment = Alignment.Center
            ) {
                val veryNarrow = maxWidth < 380.dp
                val narrow = maxWidth < 440.dp
                val maxSafeHeight = (maxHeight * if (veryNarrow) 0.96f else 0.92f).coerceAtLeast(240.dp)
                AnimatedVisibility(
                    visibleState = visible,
                    enter = HiFiMotion.windowEnter(),
                    exit = HiFiMotion.windowExit(),
                    modifier = Modifier.padding(horizontal = if (veryNarrow) 4.dp else if (narrow) 10.dp else 16.dp, vertical = if (veryNarrow) 8.dp else 14.dp)
                ) {
                    val sheetShape = RoundedCornerShape(28.dp)
                    Column(
                        modifier = Modifier
                            .testTag("settings_window")
                            .remoteLayer(visible.targetState)
                            .then(
                                if (twoPanes) Modifier.widthIn(max = 980.dp).fillMaxWidth(0.94f)
                                else if (veryNarrow) Modifier.fillMaxWidth()
                                else Modifier.widthIn(max = 580.dp).fillMaxWidth(if (narrow) 0.96f else 0.92f)
                            )
                            .wrapContentHeight()
                            .heightIn(max = maxSafeHeight)
                            .clip(sheetShape)
                            .background(palette.sheetFill)
                            .border(1.dp, palette.glassBorder, sheetShape)
                            .focusProperties { canFocus = false }
                            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(start = if ((!twoPanes && page != null) || page == SettingsPage.SOUND) 12.dp else 20.dp, end = 16.dp, top = 16.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val sub = page.takeIf { !twoPanes || it == SettingsPage.SOUND }
                            if (sub != null) {
                                GlassCircleButton(onClick = { pageName = sub.parent?.name }, contentDescription = stringResource(R.string.cd_nazad)) {
                                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(20.dp))
                                }
                                Spacer(Modifier.width(12.dp))
                            }
                            // A long title («Поддержать разработчика») gets smaller on a narrow phone, never cut
                            BasicText(
                                text = sub?.let { stringResource(it.titleRes) } ?: stringResource(R.string.settings_title),
                                style = HiFiType.LargeTitle.copy(fontSize = if (sub != null) 24.sp else 28.sp, lineHeight = 34.sp, color = palette.textPrimary),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                autoSize = TextAutoSize.StepBased(minFontSize = 18.sp, maxFontSize = if (sub != null) 24.sp else 28.sp, stepSize = 1.sp),
                                modifier = Modifier.weight(1f)
                            )
                            GlassCircleButton(onClick = close, contentDescription = stringResource(R.string.cd_zakryt)) {
                                Icon(Icons.Rounded.Close, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(18.dp))
                            }
                        }

                        if (twoPanes) {
                            val open = page ?: SettingsPage.PLAYBACK
                            val details = remember { FocusRequester() }
                            val playbackSection = remember { FocusRequester() }
                            Row(Modifier.fillMaxWidth().weight(1f, fill = false).padding(start = 12.dp, end = 16.dp)) {
                                Column(
                                    Modifier
                                        .width(300.dp)
                                        .onPreviewKeyEvent { key ->
                                            key.type == KeyEventType.KeyDown && key.key == Key.DirectionRight && details.requestFocus()
                                        }
                                        .focusGroup()
                                        .wrapContentHeight()
                                        .verticalScroll(rememberScrollState())
                                        .padding(top = 8.dp, bottom = 16.dp)
                                        .selectableGroup()
                                ) {
                                    SectionNavItem(SettingsPage.ACCOUNT, state.accountName.ifEmpty { stringResource(R.string.settings_group_account) }, accountSummary(state), open == SettingsPage.ACCOUNT) { pageName = it.name }
                                    SectionNavItem(
                                        SettingsPage.PLAYBACK,
                                        stringResource(R.string.settings_section_playback),
                                        playbackSummary(state),
                                        open == SettingsPage.PLAYBACK || open.parent == SettingsPage.PLAYBACK,
                                        Modifier.focusRequester(playbackSection)
                                    ) { pageName = it.name }
                                    SectionNavItem(SettingsPage.INTERFACE, stringResource(R.string.settings_section_interface), interfaceSummary(state), open == SettingsPage.INTERFACE) { pageName = it.name }
                                    SectionNavItem(SettingsPage.ABOUT, stringResource(R.string.settings_group_about), aboutSummary(), open == SettingsPage.ABOUT || open.parent == SettingsPage.ABOUT) { pageName = it.name }
                                }
                                Spacer(Modifier.width(16.dp))
                                AnimatedContent(
                                    targetState = open,
                                    transitionSpec = HiFiMotion.windowContentTransition(),
                                    label = "settings_section",
                                    modifier = Modifier.weight(1f).wrapContentHeight().focusRequester(details)
                                ) { shown ->
                                    Column(
                                        Modifier
                                            .settingsPageActive(shown == open)
                                            .fillMaxWidth()
                                            .onPreviewKeyEvent { key ->
                                                shown == SettingsPage.SOUND && key.type == KeyEventType.KeyDown &&
                                                    key.key == Key.DirectionLeft && playbackSection.requestFocus()
                                            }
                                            .verticalScroll(rememberScrollState())
                                            .animateContentSize(HiFiMotion.windowSize())
                                            .padding(bottom = 18.dp)
                                    ) {
                                        // A sub-page in the pane has its own way back
                                        if (shown != SettingsPage.SOUND) {
                                            shown.parent?.let { parent -> SubPageHeader(shown) { pageName = parent.name } }
                                        }
                                        SettingsPageContent(shown, state, pageActions) { pageName = it.name }
                                    }
                                }
                            }
                        } else {
                            AnimatedContent(
                                targetState = page,
                                transitionSpec = HiFiMotion.windowContentTransition(),
                                label = "settings_page",
                                modifier = Modifier.fillMaxWidth().weight(1f, fill = false)
                            ) { shown ->
                                Column(
                                    Modifier
                                        .settingsPageActive(shown == page)
                                        .fillMaxWidth()
                                        .verticalScroll(rememberScrollState())
                                        .animateContentSize(HiFiMotion.windowSize())
                                        .padding(start = 16.dp, end = 16.dp, bottom = 18.dp)
                                ) {
                                    if (shown == null) RootPage(state) { pageName = it.name }
                                    else SettingsPageContent(shown, state, pageActions) { pageName = it.name }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (overlayPage != null) {
        DisplayOptionsWindow(
            page = overlayPage,
            state = state,
            actions = actions,
            onOpen = { pageName = it.name },
            onBack = { pageName = overlayPage.parent?.name },
            onClose = { pageName = SettingsPage.INTERFACE.name }
        )
    }

    if (confirmLogout) {
        ConfirmDialog(
            title = stringResource(R.string.settings_logout_confirm_title),
            text = stringResource(R.string.settings_logout_confirm_text),
            confirm = stringResource(R.string.account_management_vyyti),
            onConfirm = {
                confirmLogout = false
                actions.onLogout()
                close()
            },
            onDismiss = { confirmLogout = false }
        )
    }
    if (confirmClear) {
        ConfirmDialog(
            title = stringResource(R.string.settings_clear_confirm_title),
            text = stringResource(R.string.settings_clear_confirm_text),
            confirm = stringResource(R.string.settings_clear),
            onConfirm = {
                confirmClear = false
                actions.onClearDownloads()
            },
            onDismiss = { confirmClear = false }
        )
    }
}

private val SettingsPage.titleRes: Int
    get() = when (this) {
        SettingsPage.ACCOUNT -> R.string.settings_group_account
        SettingsPage.PLAYBACK -> R.string.settings_section_playback
        SettingsPage.INTERFACE -> R.string.settings_section_interface
        SettingsPage.ABOUT -> R.string.settings_group_about
        SettingsPage.SUPPORT -> R.string.support_title
        SettingsPage.EQUALIZER -> R.string.settings_equalizer
        SettingsPage.TASTES -> R.string.settings_tastes_title
        SettingsPage.SOUND -> R.string.settings_sound_quality
        SettingsPage.SCALE_INSETS -> R.string.interface_scale_insets
        SettingsPage.SAFE_ZONE -> R.string.settings_safe_zone_title
        SettingsPage.UI_SCALE -> R.string.settings_ui_scale_title
    }

private val SettingsPage.icon: ImageVector
    get() = when (this) {
        SettingsPage.ACCOUNT -> Icons.Rounded.Person
        SettingsPage.PLAYBACK -> Icons.Rounded.PlayArrow
        SettingsPage.INTERFACE -> Icons.Rounded.Dashboard
        SettingsPage.ABOUT -> Icons.Rounded.Info
        SettingsPage.SUPPORT -> Icons.Rounded.FavoriteBorder
        SettingsPage.EQUALIZER -> Icons.Rounded.Equalizer
        SettingsPage.TASTES -> Icons.Rounded.AutoAwesome
        SettingsPage.SOUND -> Icons.Rounded.GraphicEq
        SettingsPage.SCALE_INSETS, SettingsPage.UI_SCALE, SettingsPage.SAFE_ZONE -> Icons.Rounded.AspectRatio
    }

/** The actions a page uses, with the ones that need the sheet (confirmations, closing) wired to it. */
private fun SettingsActions.copyWith(onLogout: () -> Unit, onClearDownloads: () -> Unit, close: () -> Unit) = copy(
    onAddAccount = { onAddAccount(); close() },
    onLogout = onLogout,
    onClearDownloads = onClearDownloads
)

// region Summaries: one line under each section

@Composable
private fun accountSummary(state: SettingsUiState): String =
    stringResource(if (state.hasPlus) R.string.settings_account_plus else R.string.settings_account_no_plus)

@Composable
private fun playbackSummary(state: SettingsUiState): String {
    val quality = stringResource(state.soundQuality.titleRes)
    val crossfade = if (state.crossfadeSeconds == 0) stringResource(R.string.settings_summary_off)
    else stringResource(R.string.settings_crossfade_seconds, state.crossfadeSeconds)
    val cache = when {
        state.reserveMb == 0 -> stringResource(R.string.settings_summary_off)
        state.reserveMb >= 1024 -> stringResource(R.string.settings_reserve_gb, state.reserveMb / 1024)
        else -> stringResource(R.string.settings_reserve_mb, state.reserveMb)
    }
    return stringResource(R.string.settings_summary_playback, quality.unbroken(), crossfade.unbroken(), cache.unbroken())
}

@Composable
private fun interfaceSummary(state: SettingsUiState): String {
    val open = stringResource(
        when (if (state.carOnlyMode) StartPage.CAR else state.startPage) {
            StartPage.LAST -> R.string.settings_open_last
            StartPage.WAVE -> R.string.settings_open_wave
            StartPage.CAR -> R.string.settings_open_car
        }
    )
    val wheel = stringResource(if (state.steeringWheelOnLeft) R.string.settings_summary_wheel_left else R.string.settings_summary_wheel_right)
    val scale = if (state.uiScaleAuto) stringResource(R.string.settings_summary_scale_auto)
    else stringResource(R.string.settings_summary_scale_percent, (state.uiScaleManual * 100).roundToInt())
    return stringResource(R.string.settings_summary_interface, open.unbroken(), wheel.unbroken(), scale.unbroken())
}

/** A value such as "100 МБ" never breaks across two lines. */
private fun String.unbroken(): String = replace(' ', ' ')

@Composable
private fun aboutSummary(): String = stringResource(R.string.settings_version, BuildConfig.VERSION_NAME)

// endregion

@Composable
private fun ColumnScope.RootPage(state: SettingsUiState, onOpen: (SettingsPage) -> Unit) {
    val palette = HiFi.palette
    Spacer(Modifier.heightIn(min = 14.dp))
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(palette.cardFill)) {
        AccountCard(state.accountName, state.avatarUrl, state.hasPlus, onSwitch = null, onClick = { onOpen(SettingsPage.ACCOUNT) })
    }
    Spacer(Modifier.heightIn(min = 14.dp))
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(palette.cardFill).selectableGroup()) {
        SectionRow(SettingsPage.PLAYBACK, stringResource(R.string.settings_section_playback), playbackSummary(state), onOpen)
        SectionRow(SettingsPage.INTERFACE, stringResource(R.string.settings_section_interface), interfaceSummary(state), onOpen)
        SectionRow(SettingsPage.ABOUT, stringResource(R.string.settings_group_about), aboutSummary(), onOpen)
    }
    Text(
        "YANDEX MUSIC LITE",
        style = HiFiType.SectionCaps.copy(color = palette.textPrimary.copy(alpha = 0.40f), fontSize = 12.sp),
        modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 28.dp)
    )
}

@Composable
private fun SectionRow(page: SettingsPage, title: String, summary: String, onOpen: (SettingsPage) -> Unit) {
    val palette = HiFi.palette
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .clickable(role = Role.Button) { onOpen(page) }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconPlaque(page.icon, size = 40.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = palette.textPrimary, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(summary, color = palette.textTertiary, fontSize = 13.sp, lineHeight = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = palette.textPrimary.copy(alpha = 0.45f), modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun SectionNavItem(
    page: SettingsPage,
    title: String,
    summary: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onOpen: (SettingsPage) -> Unit
) {
    val palette = HiFi.palette
    val shape = RoundedCornerShape(18.dp)
    Row(
        modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp)
            .clip(shape)
            .then(if (selected) Modifier.background(palette.pillFill).border(1.dp, palette.glassBorder, shape) else Modifier)
            .selectable(selected = selected, role = Role.Tab) { onOpen(page) }
            .heightIn(min = 68.dp)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconPlaque(page.icon, size = 40.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = palette.textPrimary, fontSize = 16.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(summary, color = palette.textTertiary, fontSize = 13.sp, lineHeight = 17.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun ColumnScope.SettingsPageContent(page: SettingsPage, state: SettingsUiState, actions: SettingsActions, onOpen: (SettingsPage) -> Unit) {
    when (page) {
        SettingsPage.ACCOUNT -> AccountPage(state, actions)
        SettingsPage.PLAYBACK -> PlaybackPage(
            state = state,
            actions = actions,
            onSound = { onOpen(SettingsPage.SOUND) },
            onEqualizer = { onOpen(SettingsPage.EQUALIZER) },
            onTastes = {
                actions.onOpenTastes()
                onOpen(SettingsPage.TASTES)
            }
        )
        SettingsPage.INTERFACE, SettingsPage.SCALE_INSETS, SettingsPage.UI_SCALE, SettingsPage.SAFE_ZONE ->
            InterfacePage(state, actions) { onOpen(SettingsPage.SCALE_INSETS) }
        SettingsPage.ABOUT -> AboutPage(state, actions, onSupport = { onOpen(SettingsPage.SUPPORT) })
        SettingsPage.SUPPORT -> SupportPage()
        SettingsPage.EQUALIZER -> EqualizerPage(
            state.appEqualizer.copy(systemAvailable = state.equalizerAvailable, systemName = state.equalizerApp),
            actions.equalizer
        )
        SettingsPage.TASTES -> TastesPage(state.tastes, actions, onSaved = { onOpen(SettingsPage.PLAYBACK) })
        SettingsPage.SOUND -> SoundQualityPage(state, actions)
    }
}

/** Lying, a sub-page's title in the pane with the way back to its page. */
@Composable
private fun SubPageHeader(page: SettingsPage, onBack: () -> Unit) {
    val palette = HiFi.palette
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        GlassCircleButton(onClick = onBack, contentDescription = stringResource(R.string.cd_nazad)) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(20.dp))
        }
        Spacer(Modifier.width(12.dp))
        Text(stringResource(page.titleRes), style = HiFiType.LargeTitle.copy(color = palette.textPrimary, fontSize = 22.sp, lineHeight = 30.sp), maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ColumnScope.AccountPage(state: SettingsUiState, actions: SettingsActions) {
    SettingsGroup(stringResource(R.string.settings_g_profile)) {
        AccountCard(state.accountName, state.avatarUrl, state.hasPlus, onSwitch = actions.onAccountManagement)
        SettingsRow(
            icon = Icons.Rounded.Star,
            title = stringResource(R.string.settings_startup_profile),
            value = state.defaultAccountName ?: stringResource(R.string.settings_startup_ask),
            onClick = actions.onAccountManagement
        )
        SettingsRow(icon = Icons.AutoMirrored.Rounded.Login, title = stringResource(R.string.settings_add_account), onClick = actions.onAddAccount)
    }
    SettingsGroup(null) {
        SettingsRow(icon = Icons.AutoMirrored.Rounded.Logout, title = stringResource(R.string.settings_logout), danger = true, chevron = false, onClick = actions.onLogout)
    }
    SettingsNote(stringResource(R.string.settings_logout_note))
}

@Composable
private fun ColumnScope.PlaybackPage(
    state: SettingsUiState,
    actions: SettingsActions,
    onSound: () -> Unit,
    onEqualizer: () -> Unit = {},
    onTastes: () -> Unit = {}
) {
    SettingsGroup(stringResource(R.string.settings_g_sound)) {
        SoundQualityRow(state.soundQuality, onSound)
        Spacer(Modifier.fillMaxWidth().height(1.dp).background(HiFi.palette.hairline))
        CrossfadeRow(state.crossfadeSeconds, actions.onCrossfadeChange)
        Spacer(Modifier.fillMaxWidth().height(1.dp).background(HiFi.palette.hairline))
        SwitchRow(Icons.AutoMirrored.Rounded.VolumeUp, stringResource(R.string.settings_normalize), stringResource(R.string.settings_normalize_hint), state.normalizeVolume, actions.onNormalizeVolumeChange)
        Spacer(Modifier.fillMaxWidth().height(1.dp).background(HiFi.palette.hairline))
        // Always in its place, so it is never "gone": without an equalizer on the device it says so
        LaunchedEffect(Unit) { actions.onRefreshEqualizer() }
        // The app's own equalizer first, on every device; the device's own (when there is one) inside it, second
        val eq = state.appEqualizer
        SettingsRow(
            icon = Icons.Rounded.Equalizer,
            title = stringResource(R.string.settings_equalizer),
            subtitle = if (eq.settings.enabled) {
                stringResource(R.string.settings_equalizer_on, eq.preset?.name ?: stringResource(R.string.equalizer_own_curve_short))
            } else {
                stringResource(R.string.settings_equalizer_off)
            },
            onClick = onEqualizer
        )
    }
    SettingsGroup(stringResource(R.string.wave_title)) {
        SettingsRow(
            icon = Icons.Rounded.AutoAwesome,
            title = stringResource(R.string.settings_tastes_title),
            subtitle = stringResource(R.string.settings_tastes_subtitle),
            onClick = onTastes
        )
    }
    val activeAutoStartMode = when {
        state.autoStartMode != AutoStartMode.OFF -> state.autoStartMode
        state.autoStart -> AutoStartMode.FOREGROUND
        else -> AutoStartMode.OFF
    }
    val autoStartEnabled = activeAutoStartMode != AutoStartMode.OFF
    VoiceSectionAnchor(VoicePage.LAUNCH)
    SettingsGroup(stringResource(R.string.settings_g_start)) {
        SegmentedRow(Icons.Rounded.PowerSettingsNew, stringResource(R.string.settings_start_music)) {
            HiFiSegmented(
                options = listOf(
                    stringResource(R.string.settings_start_music_off),
                    stringResource(R.string.settings_start_music_continue),
                    stringResource(R.string.settings_start_music_wave)
                ),
                selectedIndex = state.startMusic.ordinal,
                onSelect = { actions.onStartMusicChange(StartMusic.entries[it]) },
                fontSize = 13.sp
            )
            Spacer(Modifier.heightIn(min = 10.dp))
            SettingsHint(stringResource(R.string.settings_start_music_note))
        }
        SwitchRow(Icons.Rounded.Bluetooth, stringResource(R.string.settings_bluetooth), stringResource(R.string.settings_bluetooth_hint), state.bluetoothAutoplay, actions.onBluetoothAutoplayChange)
        SwitchRow(
            Icons.Rounded.RestartAlt,
            stringResource(R.string.settings_autostart),
            stringResource(if (autoStartEnabled) R.string.settings_autostart_hint_on else R.string.settings_autostart_hint),
            autoStartEnabled,
            actions.onAutoStartChange
        )
        if (autoStartEnabled) {
            AutoStartModeSelector(selected = activeAutoStartMode, onSelect = actions.onAutoStartModeChange)
        }
        SwitchRow(Icons.Rounded.PowerSettingsNew, stringResource(R.string.settings_pause_hu_sleep), stringResource(R.string.settings_pause_hu_sleep_desc), state.pauseOnHeadUnitSleep, actions.onPauseOnHeadUnitSleepChange)
    }
    if (autoStartEnabled) SettingsNote(stringResource(R.string.settings_autostart_note))
    VoiceSectionAnchor(VoicePage.CONTENT)
    SettingsGroup(stringResource(R.string.settings_g_content)) {
        SwitchRow(Icons.Rounded.Explicit, stringResource(R.string.settings_explicit), stringResource(R.string.settings_explicit_hint), state.skipExplicit, actions.onSkipExplicitChange)
        SwitchRow(Icons.Rounded.AutoAwesome, stringResource(R.string.settings_skip_ai), stringResource(R.string.settings_skip_ai_hint), state.skipAi, actions.onSkipAiChange)
        SwitchRow(Icons.Rounded.CheckCircle, stringResource(R.string.settings_original_versions), stringResource(R.string.settings_original_versions_desc), state.censorBypassEnabled, actions.onCensorBypassChange)
        if (state.censorBypassEnabled) {
            SettingsRow(
                icon = Icons.Rounded.Refresh,
                title = stringResource(R.string.settings_original_versions_refresh),
                subtitle = when {
                    state.censorBypassRefreshing -> "..."
                    state.censorBypassTrackCount > 0 -> com.korenskoy.yandexmusic.utils.russianQuantityString(
                        state.censorBypassTrackCount,
                        R.string.tracks_count_one,
                        R.string.tracks_count_few,
                        R.string.tracks_count_many
                    )
                    else -> null
                },
                chevron = false,
                onClick = if (state.censorBypassRefreshing) null else actions.onRefreshCensorBypass
            )
        }
    }
    SettingsNote(stringResource(R.string.settings_skip_ai_note))
    SettingsNote(stringResource(R.string.settings_wave_tuning_note))
    VoiceSectionAnchor(VoicePage.RESERVE)
    SettingsGroup(stringResource(R.string.settings_group_reserve)) {
        val palette = HiFi.palette
        SwitchRow(Icons.Rounded.Timeline, stringResource(R.string.settings_smooth), stringResource(R.string.settings_smooth_hint), state.smoothPlayback, actions.onSmoothPlaybackChange)
        RoadReserveRows(state.reserveMb, actions.onReserveChange, state.reserveUsedBytes, actions.onClearReserve, state.reserveCount)
        // Only where a file-based card or direct drive can hold the reserve (SAF-only USB does not support File I/O)
        val hasAnyDrive = state.storage.cardAvailable || state.storage.usbAvailable
        if (shouldShowReserveOnDrive(state.storage, state.reserveMb, state.reserveOnDrive)) {
            ReservePlaceRow(state.reserveOnDrive, state.storage.cardIsUsb || state.storage.place == Place.USB, hasAnyDrive, actions.onReservePlaceChange)
        }
        // Nothing to play from while the link is uneven: said where the choice is made
        if (state.smoothPlayback && state.reserveMb == 0) {
            Text(
                stringResource(R.string.settings_smooth_no_cache),
                color = palette.warning,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                modifier = Modifier
                    .padding(start = 14.dp, end = 14.dp, bottom = 14.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(palette.warning.copy(alpha = 0.12f))
                    .border(1.dp, palette.warning.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            )
        }
    }
    VoiceSectionAnchor(VoicePage.DOWNLOADS, VoicePage.STORAGE)
    SettingsGroup(stringResource(R.string.settings_group_downloads)) {
        val palette = HiFi.palette
        SwitchRow(Icons.Rounded.Download, stringResource(R.string.settings_auto_download), stringResource(R.string.settings_auto_download_hint), state.autoDownload, actions.onAutoDownloadChange)
        SettingsRow(icon = Icons.Rounded.CloudDownload, title = stringResource(R.string.settings_download_all), onClick = actions.onDownloadAll)
        if (state.soundQuality != SoundQuality.ECONOMY) SettingsRow(
            icon = Icons.Rounded.UploadFile,
            title = stringResource(R.string.settings_upgrade_downloads),
            subtitle = stringResource(R.string.settings_upgrade_downloads_hint),
            onClick = actions.onUpgradeDownloads
        )
        StoragePlaceRow(state.storage, actions)
        val storage = state.storage
        // Several drives the app can write to by itself: which one (shown while the downloads are on one)
        if (storage.place == Place.CARD && storage.drives.size > 1 && storage.moving == null) {
            RadioListRow(
                icon = Icons.Rounded.Usb,
                title = stringResource(R.string.settings_storage_drives),
                options = storage.drives.map { drive ->
                    drive.label to stringResource(R.string.settings_storage_drive_sub, RemovableDrives.volumeRoot(drive.path), formatSize(drive.freeBytes))
                },
                selectedIndex = storage.drives.indexOfFirst { it.path == storage.cardPath },
                onSelect = { actions.onDriveChosen(storage.drives[it].path) }
            )
        }
        // Manual drive path entry is always accessible when no move is in progress (some OEM pickers hide USB drives)
        if (storage.moving == null) {
            StoragePathRow(
                check = storage.pathCheck,
                noDrive = shouldShowNoDriveBanner(storage),
                onCheck = actions.onCheckPath,
                candidates = storage.candidatePaths,
                lastError = storage.lastError,
                onClearError = actions.onClearStorageError
            )
        }
        SettingsRow(
            icon = Icons.Rounded.Storage,
            title = stringResource(R.string.settings_storage),
            subtitle = stringResource(R.string.settings_storage_value, formatSize(state.cacheSizeBytes)),
            chevron = false,
            onClick = null,
            trailing = {
                TextButton(onClick = actions.onClearDownloads) {
                    Text(stringResource(R.string.settings_clear), color = palette.danger, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        )
    }
}

@Composable
private fun ColumnScope.InterfacePage(state: SettingsUiState, actions: SettingsActions, onDisplayOptions: () -> Unit) {
    val carOnly = state.carOnlyMode
    val voiceOverlays = LocalVoiceOverlays.current
    var manualUndo by remember(state.profileKey) { mutableStateOf(false) }
    val undoVisible = manualUndo || voiceOverlays?.undoTab == true
    androidx.compose.runtime.DisposableEffect(voiceOverlays) {
        onDispose { voiceOverlays?.undoTab = false }
    }
    SettingsGroup(null) {
        SegmentedRow(Icons.Rounded.Dashboard, stringResource(R.string.interface_mode)) {
            HiFiSegmented(
                options = listOf(stringResource(R.string.interface_classic), stringResource(R.string.settings_group_car)),
                selectedIndex = if (carOnly) 1 else 0,
                onSelect = { actions.onCarOnlyModeChange(it == 1) }
            )
            Spacer(Modifier.height(8.dp))
            SettingsHint(
                stringResource(
                    when {
                        carOnly -> R.string.interface_car_only_desc
                        state.hideCarTab -> R.string.interface_car_hidden
                        undoVisible -> R.string.interface_car_restored
                        else -> R.string.interface_classic_desc
                    }
                )
            )
            if (!carOnly && (state.hideCarTab || undoVisible)) {
                TextButton(onClick = {
                    manualUndo = state.hideCarTab
                    voiceOverlays?.undoTab = false
                    actions.onHideCarTabChange(!state.hideCarTab)
                }) {
                    Text(
                        stringResource(if (state.hideCarTab) R.string.interface_show_car else R.string.interface_undo_show_car),
                        color = HiFi.palette.textPrimary
                    )
                }
            }
        }
    }
    VoiceSectionAnchor(VoicePage.LAYOUT)
    SettingsGroup(stringResource(R.string.settings_group_car)) {
        SwitchRow(
            Icons.Rounded.Dashboard,
            stringResource(R.string.interface_sources),
            stringResource(R.string.interface_sources_hint),
            state.carSourceBar,
            actions.onCarSourceBarChange
        )
        SegmentedRow(Icons.Rounded.DirectionsCar, stringResource(R.string.settings_steering)) {
            HiFiSegmented(
                options = listOf(stringResource(R.string.settings_steering_left_short), stringResource(R.string.settings_steering_right_short)),
                selectedIndex = if (state.steeringWheelOnLeft) 0 else 1,
                onSelect = { actions.onSteeringWheelChange(it == 0) }
            )
            Spacer(Modifier.heightIn(min = 10.dp))
            SettingsHint(stringResource(R.string.settings_steering_hint))
        }
        SwitchRow(Icons.Rounded.Schedule, stringResource(R.string.settings_car_clock), stringResource(R.string.settings_car_clock_hint), state.carClock, actions.onCarClockChange)
        SegmentedRow(Icons.AutoMirrored.Rounded.QueueMusic, stringResource(R.string.settings_car_under)) {
            HiFiSegmented(
                options = listOf(stringResource(R.string.settings_car_under_queue), stringResource(R.string.settings_car_under_next)),
                selectedIndex = if (state.carUnderCover == CarUnderCover.NEXT) 1 else 0,
                onSelect = {
                    actions.onCarUnderCoverChange(
                        if (it == 1) CarUnderCover.NEXT else CarUnderCover.QUEUE
                    )
                },
                fontSize = 13.sp
            )
            Spacer(Modifier.heightIn(min = 10.dp))
            SettingsHint(stringResource(R.string.interface_car_under_hint))
        }
        // Only where three columns can be at all: a flat head unit, not a phone or a tablet
        val window = carAvailableWindowDp()
        if (carWidePossible(window.widthDp.dp, window.heightDp.dp, com.korenskoy.yandexmusic.utils.LocalInterfaceScale.current)) {
            SegmentedRow(Icons.Rounded.ViewColumn, stringResource(R.string.settings_car_layout)) {
                HiFiSegmented(
                    options = listOf(
                        stringResource(R.string.settings_car_layout_auto),
                        stringResource(R.string.settings_car_layout_three),
                        stringResource(R.string.settings_car_layout_two)
                    ),
                    selectedIndex = state.carLayout.ordinal,
                    onSelect = { actions.onCarLayoutChange(CarLayout.entries[it]) },
                    fontSize = 13.sp
                )
                Spacer(Modifier.heightIn(min = 10.dp))
                SettingsHint(stringResource(R.string.settings_car_layout_hint))
            }
        }
    }
    ClassicSettings(state, actions)
    // Beside the car: the microphone of "В авто" is where it is asked for most
    VoiceSectionAnchor(VoicePage.VOICE)
    VoiceSearchGroup()
    VoiceSectionAnchor(VoicePage.THEME)
    SettingsGroup(stringResource(R.string.settings_g_look)) {
        SwitchRow(
            Icons.Rounded.Fullscreen,
            stringResource(R.string.settings_fullscreen_mode),
            stringResource(R.string.settings_fullscreen_mode_hint),
            state.fullscreenMode,
            actions.onFullscreenModeChange
        )
        ThemeAppearanceRow(state, actions)
        SettingsRow(
            icon = Icons.Rounded.AspectRatio,
            title = stringResource(R.string.interface_scale_insets),
            onClick = onDisplayOptions,
            value = displayScaleSummary(state)
        )
        SegmentedRow(Icons.Rounded.Animation, stringResource(R.string.settings_animations)) {
            HiFiSegmented(
                options = listOf(
                    stringResource(R.string.settings_animations_auto),
                    stringResource(R.string.settings_animations_full),
                    stringResource(R.string.settings_animations_min)
                ),
                selectedIndex = state.animationMode.ordinal,
                onSelect = { actions.onAnimationModeChange(AnimationMode.entries[it]) },
                fontSize = 13.sp
            )
            Spacer(Modifier.heightIn(min = 10.dp))
            SettingsHint(stringResource(R.string.settings_animations_note))
        }
    }
}

@Composable
private fun ColumnScope.ClassicSettings(state: SettingsUiState, actions: SettingsActions) {
    val disabled = state.carOnlyMode
    val startPages = listOf(
        stringResource(R.string.settings_open_last) to stringResource(R.string.settings_open_last_hint),
        stringResource(R.string.settings_open_wave) to null,
        stringResource(R.string.settings_open_car) to stringResource(R.string.settings_open_car_hint)
    )
    val miniModes = listOf(
        stringResource(R.string.settings_mini_always),
        stringResource(R.string.settings_mini_portrait),
        stringResource(R.string.settings_mini_landscape)
    )
    SettingsGroup(stringResource(if (disabled) R.string.interface_classic_only else R.string.interface_classic_options)) {
        if (disabled) {
            Column(Modifier.alpha(0.55f).semantics { disabled() }) {
                SettingsRow(Icons.Rounded.Home, stringResource(R.string.settings_open_page), null, chevron = false, inactive = true, value = startPages[state.startPage.ordinal].first)
                SettingsRow(Icons.Rounded.Waves, stringResource(R.string.settings_mini_on_wave), null, chevron = false, inactive = true, value = miniModes[state.miniOnWave.ordinal])
                SettingsRow(Icons.Rounded.MusicNote, stringResource(R.string.settings_expand_player), null, chevron = false, inactive = true, value = switchLabel(state.expandPlayerOnPlay))
                SettingsRow(Icons.Rounded.SwipeLeft, stringResource(R.string.settings_swipe_close), null, chevron = false, inactive = true, value = switchLabel(state.swipeToCloseMiniPlayer))
            }
        } else {
            RadioListRow(
                icon = Icons.Rounded.Home,
                title = stringResource(R.string.settings_open_page),
                options = startPages,
                selectedIndex = state.startPage.ordinal,
                onSelect = { actions.onStartPageChange(StartPage.entries[it]) }
            )
            SegmentedRow(Icons.Rounded.Waves, stringResource(R.string.settings_mini_on_wave)) {
                HiFiSegmented(
                    options = miniModes,
                    selectedIndex = state.miniOnWave.ordinal,
                    onSelect = { actions.onMiniOnWaveChange(MiniOnWave.entries[it]) },
                    fontSize = 13.sp
                )
                Spacer(Modifier.heightIn(min = 10.dp))
                SettingsHint(stringResource(R.string.settings_mini_on_wave_hint))
            }
            SwitchRow(Icons.Rounded.MusicNote, stringResource(R.string.settings_expand_player), stringResource(R.string.settings_expand_player_hint), state.expandPlayerOnPlay, actions.onExpandPlayerChange)
            SwitchRow(Icons.Rounded.SwipeLeft, stringResource(R.string.settings_swipe_close), stringResource(R.string.settings_swipe_close_hint), state.swipeToCloseMiniPlayer, actions.onSwipeToCloseChange)
        }
    }
    if (disabled) SettingsNote(stringResource(R.string.interface_classic_locked))
}

@Composable
private fun switchLabel(value: Boolean): String =
    stringResource(if (value) R.string.interface_player_on else R.string.interface_player_off)

@Composable
private fun ThemeAppearanceRow(state: SettingsUiState, actions: SettingsActions) {
    val palette = HiFi.palette
    val context = LocalContext.current
    SegmentedRow(Icons.Rounded.Brightness6, stringResource(R.string.settings_theme)) {
        HiFiSegmented(
            options = listOf(
                stringResource(R.string.settings_theme_auto),
                stringResource(R.string.settings_theme_light),
                stringResource(R.string.settings_theme_dark),
                stringResource(R.string.settings_theme_schedule)
            ),
            selectedIndex = state.themeMode.ordinal,
            onSelect = { actions.onThemeModeChange(AppThemeMode.entries[it]) },
            fontSize = 12.sp
        )
        if (state.themeMode == AppThemeMode.SCHEDULE) {
            Spacer(Modifier.height(12.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(palette.pillFill)
                    .border(1.dp, palette.glassBorder, RoundedCornerShape(16.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .selectableGroup()
            ) {
                ScheduleOptionRow(
                    title = stringResource(R.string.settings_theme_schedule_sunset),
                    subtitle = stringResource(R.string.settings_theme_schedule_sunset_hint),
                    selected = state.themeScheduleType == ThemeScheduleType.SUNSET_TO_SUNRISE,
                    onClick = { actions.onThemeScheduleTypeChange(ThemeScheduleType.SUNSET_TO_SUNRISE) }
                )
                Spacer(Modifier.fillMaxWidth().height(1.dp).background(palette.hairline))
                ScheduleOptionRow(
                    title = stringResource(R.string.settings_theme_schedule_custom),
                    subtitle = null,
                    selected = state.themeScheduleType == ThemeScheduleType.CUSTOM,
                    onClick = { actions.onThemeScheduleTypeChange(ThemeScheduleType.CUSTOM) }
                )
                if (state.themeScheduleType == ThemeScheduleType.CUSTOM) {
                    Spacer(Modifier.fillMaxWidth().height(1.dp).background(palette.hairline))
                    ScheduleTimeRow(
                        label = stringResource(R.string.settings_theme_light_time),
                        minutes = state.themeLightMinutes,
                        onPick = {
                            val current = state.themeLightMinutes
                            TimePickerDialog(
                                context,
                                { _, h, m -> actions.onThemeLightMinutesChange(h * 60 + m) },
                                current / 60,
                                current % 60,
                                true
                            ).apply { setCanceledOnTouchOutside(true) }.show()
                        }
                    )
                    Spacer(Modifier.fillMaxWidth().height(1.dp).background(palette.hairline))
                    ScheduleTimeRow(
                        label = stringResource(R.string.settings_theme_dark_time),
                        minutes = state.themeDarkMinutes,
                        onPick = {
                            val current = state.themeDarkMinutes
                            TimePickerDialog(
                                context,
                                { _, h, m -> actions.onThemeDarkMinutesChange(h * 60 + m) },
                                current / 60,
                                current % 60,
                                true
                            ).apply { setCanceledOnTouchOutside(true) }.show()
                        }
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            SettingsHint(stringResource(R.string.settings_theme_schedule_note))
        }
    }
}

@Composable
private fun AutoStartModeSelector(selected: AutoStartMode, onSelect: (AutoStartMode) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val startPad = if (maxWidth < 300.dp) 10.dp else 24.dp
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = startPad, end = 10.dp, bottom = 6.dp)
                .selectableGroup()
        ) {
            ScheduleOptionRow(
                title = stringResource(R.string.settings_autostart_mode_foreground),
                subtitle = stringResource(R.string.settings_autostart_mode_foreground_hint),
                selected = selected == AutoStartMode.FOREGROUND,
                onClick = { onSelect(AutoStartMode.FOREGROUND) }
            )
            ScheduleOptionRow(
                title = stringResource(R.string.settings_autostart_mode_bg_idle),
                subtitle = stringResource(R.string.settings_autostart_mode_bg_idle_hint),
                selected = selected == AutoStartMode.BACKGROUND_IDLE,
                onClick = { onSelect(AutoStartMode.BACKGROUND_IDLE) }
            )
            ScheduleOptionRow(
                title = stringResource(R.string.settings_autostart_mode_bg_play),
                subtitle = stringResource(R.string.settings_autostart_mode_bg_play_hint),
                selected = selected == AutoStartMode.BACKGROUND_PLAY,
                onClick = { onSelect(AutoStartMode.BACKGROUND_PLAY) }
            )
        }
    }
}

@Composable
private fun ScheduleOptionRow(
    title: String,
    subtitle: String?,
    selected: Boolean,
    onClick: () -> Unit
) {
    val palette = HiFi.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(12.dp))
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioMark(selected)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                color = palette.textPrimary,
                fontSize = 15.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
            )
            if (subtitle != null) {
                Text(subtitle, color = palette.textTertiary, fontSize = 12.sp, lineHeight = 16.sp)
            }
        }
    }
}

@Composable
private fun ScheduleTimeRow(label: String, minutes: Int, onPick: () -> Unit) {
    val palette = HiFi.palette
    val formatted = ThemePolicy.formatMinutes(minutes)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onPick)
            .padding(vertical = 8.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = palette.textPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f)
        )
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(palette.pillFill)
                .border(1.dp, palette.glassBorder, RoundedCornerShape(10.dp))
                .padding(horizontal = 12.dp, vertical = 6.dp)
        ) {
            Text(
                text = formatted,
                color = palette.textPrimary,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun ColumnScope.AboutPage(state: SettingsUiState, actions: SettingsActions, onSupport: () -> Unit = {}) {
    val uri = LocalUriHandler.current
    SupportEntryRow(onSupport)
    SettingsGroup(stringResource(R.string.settings_g_version)) {
        SettingsRow(
            icon = Icons.Rounded.Info,
            title = stringResource(R.string.settings_version, BuildConfig.VERSION_NAME),
            subtitle = state.updateStatus ?: stringResource(R.string.settings_check_updates),
            onClick = actions.onCheckForUpdates
        )
        SwitchRow(
            icon = Icons.Rounded.Update,
            title = stringResource(R.string.settings_auto_check_updates),
            hint = stringResource(R.string.settings_auto_check_updates_hint),
            checked = state.autoCheckUpdates,
            onChange = actions.onAutoCheckUpdatesChange
        )
    }
    var journalOpen by remember { mutableStateOf(false) }
    SettingsGroup(stringResource(R.string.settings_g_help)) {
        SettingsRow(
            icon = Icons.Rounded.WarningAmber,
            title = stringResource(R.string.crash_log_title),
            value = if (state.crashReports == 0) stringResource(R.string.crash_log_none) else state.crashReports.toString(),
            onClick = actions.onOpenCrashLog
        )
        SettingsRow(
            icon = Icons.Rounded.Timeline,
            title = stringResource(R.string.journal_title),
            value = state.journal.summary.stops.let { if (it == 0) stringResource(R.string.journal_none) else stringResource(R.string.journal_stops_row, it) },
            onClick = { journalOpen = true }
        )
    }
    if (journalOpen) {
        val context = LocalContext.current
        PlaybackJournalDialog(
            state.journal,
            onShare = actions.onShareJournal,
            onClear = actions.onClearJournal,
            onDismiss = { journalOpen = false },
            onAllowBackground = {
                runCatching { context.startActivity(BackgroundWork.settingsIntent(context)) }
                    .recoverCatching { context.startActivity(BackgroundWork.appDetailsIntent(context)) }
                    .onFailure { Log.w("SettingsSheet", "No settings screen for background work", it) }
            },
            makerName = remember { android.os.Build.MANUFACTURER.replaceFirstChar { it.titlecase() }.takeIf { BackgroundWork.makerScreens().isNotEmpty() } },
            onOpenMakerScreen = {
                if (!BackgroundWork.openMakerScreen(context)) runCatching { context.startActivity(BackgroundWork.appDetailsIntent(context)) }
            }
        )
    }
    SettingsGroup(stringResource(R.string.settings_g_project)) {
        SettingsRow(icon = Icons.Rounded.Code, title = stringResource(R.string.settings_source_code), subtitle = "github.com/KorenskoyR/YandexMusicLite", onClick = { runCatching { uri.openUri(SOURCE_URL) } })
        SettingsRow(icon = Icons.Rounded.Description, title = stringResource(R.string.settings_license), value = "GPL-3.0", onClick = { runCatching { uri.openUri(LICENSE_URL) } })
    }
    SupportDisclaimer(Modifier.padding(top = 18.dp))
}

@Composable
private fun SwitchRow(icon: ImageVector, title: String, hint: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    SettingsRow(
        icon = icon,
        title = title,
        subtitle = hint,
        chevron = false,
        onClick = { onChange(!checked) },
        trailing = { HiFiSwitch(checked = checked, onCheckedChange = onChange, modifier = Modifier.focusProperties { canFocus = false }) }
    )
}

/** A choice of a few options with a line of explanation each: segments would cut the longer names. */
@Composable
private fun RadioListRow(icon: ImageVector, title: String, options: List<Pair<String, String?>>, selectedIndex: Int, onSelect: (Int) -> Unit) {
    val palette = HiFi.palette
    Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 14.dp, bottom = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconPlaque(icon, size = 32.dp)
            Spacer(Modifier.width(12.dp))
            Text(title, color = palette.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.Medium)
        }
        Column(Modifier.padding(start = 44.dp, top = 6.dp).selectableGroup()) {
            options.forEachIndexed { index, (label, hint) ->
                val selected = index == selectedIndex
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .selectable(selected = selected, role = Role.RadioButton) { onSelect(index) }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioMark(selected)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(label, color = palette.textPrimary, fontSize = 15.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium)
                        if (hint != null) Text(hint, color = palette.textTertiary, fontSize = 13.sp, lineHeight = 17.sp)
                    }
                }
            }
        }
    }
}

@Composable
internal fun RadioMark(selected: Boolean) {
    val palette = HiFi.palette
    Box(
        Modifier
            .size(22.dp)
            .clip(CircleShape)
            .then(
                if (selected) Modifier.background(palette.textPrimary).padding(6.dp).clip(CircleShape).background(palette.ground)
                else Modifier.border(2.dp, palette.textPrimary.copy(alpha = 0.35f), CircleShape)
            )
    )
}

@Composable
private fun SettingsHint(text: String) {
    Text(text, color = HiFi.palette.textSecondary, fontSize = 13.sp, lineHeight = 18.sp)
}

@Composable
private fun SettingsNote(text: String) {
    Text(text, color = HiFi.palette.textTertiary, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp))
}

/**
 * "Где хранить": the phone's memory, the SD card (when there is one) or a flash drive. A flash drive needs a
 * folder picked once in the system window; without that window (some head units) it says so.
 */
@Composable
private fun StoragePlaceRow(storage: StorageStatus, actions: SettingsActions) {
    var noPicker by remember { mutableStateOf(false) }
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { tree -> tree?.let(actions.onUsbFolderChosen) }
    val pickFolder = {
        try {
            picker.launch(storage.usbPickerStart)
        } catch (e: ActivityNotFoundException) {
            Log.w("Settings", "No folder picker", e)
            noPicker = true
        }
    }
    val withCard = storage.cardAvailable || storage.onCard
    // A drive the app writes to by itself is named for what it is: a flash drive or an SD card
    val cardName = stringResource(if (storage.cardIsUsb) R.string.settings_storage_flash else R.string.settings_storage_card)
    // The flash drive's picked folder: where the system window is (and no flash drive is offered already), or chosen before
    val withUsb = storage.onUsb || storage.usbChosen || (storage.pickerAvailable && !(withCard && storage.cardIsUsb))
    val places = listOfNotNull(Place.INTERNAL, Place.CARD.takeIf { withCard }, Place.USB.takeIf { withUsb })
    SegmentedRow(Icons.Rounded.SdCard, stringResource(R.string.settings_storage_place)) {
        // Only the phone's memory: nothing to switch between, the line under it says why
        if (places.size > 1) HiFiSegmented(
            options = places.map {
                when (it) {
                    Place.INTERNAL -> stringResource(R.string.settings_storage_internal_short)
                    Place.CARD -> cardName
                    Place.USB -> stringResource(R.string.settings_storage_usb)
                }
            },
            selectedIndex = places.indexOf(storage.place).coerceAtLeast(0),
            onSelect = { index ->
                val place = places[index]
                if (storage.moving == null) {
                    // A drive not there yet (or never picked): the system window asks for the folder first
                    if (place == Place.USB && !storage.usbAvailable) pickFolder() else actions.onStoragePlaceChange(place)
                }
            },
            fontSize = 13.sp
        )
        val moving = storage.moving
        val hint = when (resolveStorageHintKind(storage, noPicker)) {
            StorageHintKind.MOVING -> moving?.let { stringResource(R.string.settings_storage_moving, it.first, it.second) }
            StorageHintKind.NO_PICKER, StorageHintKind.NO_PICKER_HINT -> stringResource(R.string.settings_storage_usb_no_picker)
            StorageHintKind.USB_MISSING -> stringResource(R.string.settings_storage_usb_missing)
            StorageHintKind.USB_READY -> stringResource(
                R.string.settings_storage_usb_note,
                storage.usbLabel ?: stringResource(R.string.settings_storage_usb),
                formatSize(storage.usbFreeBytes)
            )
            StorageHintKind.CARD_MISSING -> stringResource(R.string.settings_storage_card_missing)
            StorageHintKind.CARD_DRIVE_APP -> stringResource(R.string.settings_storage_drive_note_app, cardName, formatSize(storage.cardFreeBytes))
            StorageHintKind.CARD_DRIVE_DIRECT -> stringResource(R.string.settings_storage_drive_note, cardName, formatSize(storage.cardFreeBytes))
            StorageHintKind.CARD_DEFAULT -> stringResource(R.string.settings_storage_card_note, formatSize(storage.cardFreeBytes))
            StorageHintKind.INTERNAL_FREE -> stringResource(R.string.settings_storage_internal_note, formatSize(storage.internalFreeBytes))
            StorageHintKind.INTERNAL_READY -> stringResource(R.string.settings_storage_internal_ready, cardName, formatSize(storage.cardFreeBytes))
            StorageHintKind.USB_HINT -> stringResource(R.string.settings_storage_usb_hint)
            StorageHintKind.NONE -> null
        }
        if (places.size > 1 && hint != null) Spacer(Modifier.heightIn(min = 10.dp))
        hint?.let { SettingsHint(it) }
        if (storage.place == Place.USB && moving == null) {
            TextButton(onClick = { pickFolder() }) {
                Text(stringResource(R.string.settings_storage_usb_other), color = HiFi.palette.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

internal enum class StorageHintKind {
    MOVING,
    NO_PICKER,
    USB_MISSING,
    USB_READY,
    CARD_MISSING,
    CARD_DRIVE_APP,
    CARD_DRIVE_DIRECT,
    CARD_DEFAULT,
    INTERNAL_FREE,
    INTERNAL_READY,
    NO_PICKER_HINT,
    USB_HINT,
    NONE
}

internal fun shouldShowNoDriveBanner(storage: StorageStatus): Boolean =
    !storage.pickerAvailable && storage.drives.isEmpty() && !storage.onCard && storage.candidatePaths.isEmpty()

internal fun shouldShowReserveOnDrive(storage: StorageStatus, reserveMb: Int, reserveOnDrive: Boolean): Boolean =
    reserveMb > 0 && (storage.cardAvailable || reserveOnDrive)

internal fun resolveStorageHintKind(storage: StorageStatus, noPicker: Boolean): StorageHintKind {
    val withCard = storage.cardAvailable || storage.onCard
    return when {
        storage.moving != null -> StorageHintKind.MOVING
        noPicker -> StorageHintKind.NO_PICKER
        storage.place == Place.USB && !storage.usbAvailable -> StorageHintKind.USB_MISSING
        storage.place == Place.USB -> StorageHintKind.USB_READY
        storage.place == Place.CARD && !storage.cardAvailable -> StorageHintKind.CARD_MISSING
        storage.place == Place.CARD && (storage.cardIsUsb || storage.cardPath?.let(RemovableDrives::isAppFolder) == false) ->
            if (storage.cardPath?.let(RemovableDrives::isAppFolder) == true) StorageHintKind.CARD_DRIVE_APP
            else StorageHintKind.CARD_DRIVE_DIRECT
        storage.place == Place.CARD -> StorageHintKind.CARD_DEFAULT
        storage.internalFreeBytes > 0L -> StorageHintKind.INTERNAL_FREE
        withCard -> StorageHintKind.INTERNAL_READY
        !storage.pickerAvailable && storage.drives.isEmpty() && storage.candidatePaths.isEmpty() -> StorageHintKind.NONE
        !storage.pickerAvailable -> StorageHintKind.NO_PICKER_HINT
        else -> StorageHintKind.USB_HINT
    }
}

/** The narrowest window that shows the sections of the settings beside the page. */
private const val SETTINGS_TWO_PANES_DP = 700
