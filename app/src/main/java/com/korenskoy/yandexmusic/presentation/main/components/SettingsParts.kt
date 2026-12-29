package com.korenskoy.yandexmusic.presentation.main.components

import androidx.compose.material.icons.rounded.SdCard
import com.korenskoy.yandexmusic.utils.AutoScaleReason
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalResources
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import com.korenskoy.yandexmusic.data.player.SoundQuality
import com.korenskoy.yandexmusic.presentation.hifi.HiFiSwitch
import com.korenskoy.yandexmusic.utils.russianQuantityString
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import androidx.compose.material3.TextButton
import androidx.compose.material.icons.rounded.Route
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Search
import androidx.compose.ui.graphics.SolidColor
import com.korenskoy.yandexmusic.presentation.catalog.Cover
import com.korenskoy.yandexmusic.presentation.hifi.HiFiActivityIndicator
import com.korenskoy.yandexmusic.presentation.hifi.HiFiErrorState
import com.korenskoy.yandexmusic.presentation.hifi.MetalPillButton
import com.korenskoy.yandexmusic.presentation.hifi.hifiAnodized
import com.korenskoy.yandexmusic.presentation.hifi.hifiGlass
import com.korenskoy.yandexmusic.presentation.hifi.hifiRecessed
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.korenskoy.yandexmusic.presentation.hifi.HiFiDialogActionKind
import com.korenskoy.yandexmusic.presentation.hifi.HiFiDialogAction
import com.korenskoy.yandexmusic.presentation.hifi.HiFiAlertDialog
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.hifi.HiFiSegmented
import com.korenskoy.yandexmusic.presentation.hifi.HiFiSlider
import com.korenskoy.yandexmusic.presentation.hifi.HiFiType
import com.korenskoy.yandexmusic.presentation.hifi.IconPlaque
import com.korenskoy.yandexmusic.utils.DisplayScale
import java.util.Locale
import kotlin.math.roundToInt

// The rows, cards and controls of the settings sheet.

internal fun formatSize(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024) String.format(Locale.forLanguageTag("ru"), "%.1f ГБ", mb / 1024) else String.format(Locale.forLanguageTag("ru"), "%.0f МБ", mb)
}

@Composable
internal fun ConfirmDialog(title: String, text: String, confirm: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    HiFiAlertDialog(
        onDismissRequest = onDismiss,
        title = title,
        content = { Text(text, color = HiFi.palette.textSecondary, fontSize = 15.sp) },
        confirm = { HiFiDialogAction(confirm, onConfirm, HiFiDialogActionKind.Danger) },
        dismiss = { HiFiDialogAction(stringResource(R.string.settings_cancel), onDismiss, HiFiDialogActionKind.Quiet) }
    )
}

@Composable
internal fun ColumnScope.SettingsGroup(title: String?, content: @Composable ColumnScope.() -> Unit) {
    val palette = HiFi.palette
    if (title != null) {
        Text(
            title.uppercase(),
            style = HiFiType.SectionCaps.copy(color = palette.textTertiary, fontSize = 12.sp),
            modifier = Modifier.padding(start = 16.dp, top = 22.dp, bottom = 8.dp)
        )
    } else {
        Spacer(Modifier.height(18.dp))
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(palette.cardFill)
            .background(
                Brush.verticalGradient(
                    listOf(
                        if (palette.isDark) Color.White.copy(alpha = 0.03f) else Color.White.copy(alpha = 0.25f),
                        Color.Transparent
                    )
                )
            ),
        content = content
    )
}

@Composable
internal fun SettingsRow(
    icon: ImageVector,
    title: String,
    onClick: (() -> Unit)?,
    subtitle: String? = null,
    value: String? = null,
    danger: Boolean = false,
    chevron: Boolean = true,
    inactive: Boolean = false,
    trailing: (@Composable () -> Unit)? = null
) {
    val palette = HiFi.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .then(when {
                inactive -> Modifier.semantics(mergeDescendants = true) { disabled() }
                onClick != null -> Modifier.clickable(role = Role.Button, onClick = onClick)
                else -> Modifier
            })
            .padding(start = 14.dp, end = if (trailing != null) 8.dp else 14.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconPlaque(icon, size = 32.dp, danger = danger)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            BasicText(
                text = title,
                style = TextStyle(
                    color = if (danger) palette.danger else palette.textPrimary,
                    fontSize = 16.sp,
                    fontWeight = if (danger) FontWeight.SemiBold else FontWeight.Medium
                ),
                maxLines = if (value != null) 2 else 3,
                overflow = TextOverflow.Ellipsis,
                autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = 16.sp, stepSize = 0.5.sp)
            )
            if (subtitle != null) Text(subtitle, color = palette.textTertiary, fontSize = 13.sp, lineHeight = 17.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        if (value != null) {
            Spacer(Modifier.width(8.dp))
            // Never wider than this: a long name beside it keeps its words whole («Журнал воспроизведения»),
            // a short value leaves the name all the room it needs
            Text(
                value, color = palette.textTertiary, fontSize = 15.sp, lineHeight = 19.sp, maxLines = 2, textAlign = TextAlign.End,
                modifier = Modifier.widthIn(max = 150.dp)
            )
        }
        if (trailing != null) {
            Spacer(Modifier.width(8.dp))
            trailing()
        }
        if (chevron) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = palette.textPrimary.copy(alpha = 0.45f), modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
internal fun AccountCard(name: String, avatarUrl: String?, hasPlus: Boolean, onSwitch: (() -> Unit)?, onClick: (() -> Unit)? = null) {
    val palette = HiFi.palette
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(60.dp)
                .clip(CircleShape)
                .background(Brush.verticalGradient(palette.metalEdge))
                .padding(2.dp)
                .clip(CircleShape)
                .background(Brush.linearGradient(listOf(palette.steelLight, palette.steelDark))),
            contentAlignment = Alignment.Center
        ) {
            Text((name.firstOrNull() ?: 'Я').uppercaseChar().toString(), color = palette.textPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            if (!avatarUrl.isNullOrBlank()) {
                val avatarPx = with(androidx.compose.ui.platform.LocalDensity.current) { 60.dp.roundToPx() }
                AsyncImage(
                    model = coil3.request.ImageRequest.Builder(androidx.compose.ui.platform.LocalContext.current).data(avatarUrl).size(avatarPx).build(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().clip(CircleShape)
                )
            }
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(name.ifEmpty { "—" }, color = palette.textPrimary, fontSize = 19.sp, lineHeight = 23.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                stringResource(if (hasPlus) R.string.settings_account_plus else R.string.settings_account_no_plus),
                color = palette.textSecondary,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (onSwitch != null) {
            Box(
                Modifier
                    .height(36.dp)
                    .clip(CircleShape)
                    .background(palette.pillFill)
                    .clickable(role = Role.Button, onClick = onSwitch)
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.SwapHoriz, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.settings_switch_account), color = palette.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                }
            }
        } else if (onClick != null) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = palette.textPrimary.copy(alpha = 0.45f), modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
internal fun CrossfadeRow(seconds: Int, onChange: (Int) -> Unit) {
    val palette = HiFi.palette
    var value by remember(seconds) { mutableFloatStateOf(seconds.toFloat()) }
    Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconPlaque(Icons.Rounded.SwapHoriz, size = 32.dp)
            Spacer(Modifier.width(12.dp))
            Text(stringResource(R.string.settings_crossfade), color = palette.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            val shown = value.roundToInt()
            Text(
                if (shown == 0) stringResource(R.string.settings_crossfade_off) else stringResource(R.string.settings_crossfade_seconds, shown),
                color = palette.textPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold
            )
        }
        HiFiSlider(
            value = value,
            onValueChange = { value = it },
            onValueChangeFinished = { onChange(value.roundToInt()) },
            valueRange = 0f..12f,
            steps = 11
        )
        if (value.roundToInt() > 0) {
            Text(stringResource(R.string.settings_crossfade_hint), color = palette.textTertiary, fontSize = 13.sp, lineHeight = 17.sp)
        }
    }
}

@Composable
internal fun SoundQualityRow(quality: SoundQuality, onOpen: () -> Unit) {
    val focus = remember { FocusRequester() }
    val input = LocalInputModeManager.current
    BoxWithConstraints(Modifier.fillMaxWidth().focusRequester(focus)) {
        val compact = maxWidth < 420.dp
        val value = stringResource(quality.titleRes)
        SettingsRow(
            icon = Icons.Rounded.GraphicEq,
            title = stringResource(R.string.settings_sound_quality),
            value = value.takeUnless { compact },
            subtitle = value.takeIf { compact },
            onClick = onOpen
        )
        LaunchedEffect(Unit) { if (input.inputMode == InputMode.Keyboard) focus.requestFocus() }
    }
}

@Composable
internal fun ColumnScope.SoundQualityPage(state: SettingsUiState, actions: SettingsActions) {
    val palette = HiFi.palette
    val focus = remember { FocusRequester() }
    val input = LocalInputModeManager.current
    SettingsGroup(stringResource(R.string.settings_music_quality)) {
        Column(Modifier.fillMaxWidth().selectableGroup()) {
            SoundQuality.entries.forEachIndexed { index, quality ->
                val selected = state.soundQuality == quality
                val hint = when (quality) {
                    SoundQuality.AUTO -> R.string.settings_sound_auto_note
                    SoundQuality.EXCELLENT -> R.string.settings_sound_excellent_note
                    SoundQuality.OPTIMAL -> R.string.settings_sound_optimal_note
                    SoundQuality.ECONOMY -> R.string.settings_sound_economy_note
                }
                if (index > 0) Spacer(Modifier.fillMaxWidth().height(1.dp).background(palette.hairline))
                Row(
                    Modifier.fillMaxWidth()
                        .then(if (selected) Modifier.focusRequester(focus) else Modifier)
                        .selectable(selected, role = Role.RadioButton) { actions.onSoundQualityChange(quality) }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SoundOptionLabel(stringResource(quality.titleRes), stringResource(hint), Modifier.weight(1f))
                    Spacer(Modifier.width(10.dp))
                    Box(Modifier.size(22.dp)) {
                        if (selected) Icon(Icons.Rounded.Check, null, tint = palette.textPrimary)
                    }
                }
            }
        }
    }
    SettingsGroup(stringResource(R.string.settings_sound_compatibility)) {
        CodecSwitch(
            stringResource(R.string.settings_exclude_flac), stringResource(R.string.settings_exclude_flac_note),
            state.compatibleSound, actions.onCompatibleSoundChange
        )
        Spacer(Modifier.fillMaxWidth().height(1.dp).background(palette.hairline))
        CodecSwitch(
            stringResource(R.string.settings_exclude_aac), stringResource(R.string.settings_exclude_aac_note),
            state.excludeAac, actions.onExcludeAacChange
        )
    }
    Text(
        stringResource(R.string.settings_sound_allowed_formats, state.allowedSoundFormats),
        color = palette.textSecondary, fontSize = 13.sp, lineHeight = 17.sp,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
    )
    LaunchedEffect(Unit) { if (input.inputMode == InputMode.Keyboard) focus.requestFocus() }
}

@Composable
private fun CodecSwitch(title: String, hint: String, excluded: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .toggleable(excluded, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SoundOptionLabel(title, hint, Modifier.weight(1f))
        Spacer(Modifier.width(12.dp))
        HiFiSwitch(excluded, onChange, Modifier.focusProperties { canFocus = false }.clearAndSetSemantics {})
    }
}

@Composable
private fun SoundOptionLabel(title: String, hint: String, modifier: Modifier) {
    Column(modifier) {
        Text(title, color = HiFi.palette.textPrimary, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(2.dp))
        Text(hint, color = HiFi.palette.textSecondary, fontSize = 13.sp, lineHeight = 17.sp)
    }
}

@Composable
internal fun SegmentedRow(icon: ImageVector, title: String, control: @Composable () -> Unit) {
    val palette = HiFi.palette
    Column(Modifier.fillMaxWidth().padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconPlaque(icon, size = 32.dp)
            Spacer(Modifier.width(12.dp))
            Text(title, color = palette.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.Medium)
        }
        Spacer(Modifier.height(12.dp))
        control()
    }
}

/** Where the road reserve lives: the phone's memory or, encrypted, the downloads' card or flash drive. */
@Composable
internal fun ReservePlaceRow(onDrive: Boolean, driveIsUsb: Boolean, driveThere: Boolean, onChange: (Boolean) -> Unit) {
    val palette = HiFi.palette
    SegmentedRow(Icons.Rounded.SdCard, stringResource(R.string.settings_reserve_place)) {
        HiFiSegmented(
            options = listOf(
                stringResource(R.string.settings_reserve_place_memory),
                stringResource(if (driveIsUsb) R.string.settings_reserve_place_usb else R.string.settings_reserve_place_card)
            ),
            selectedIndex = if (onDrive) 1 else 0,
            onSelect = { onChange(it == 1) },
            fontSize = 13.sp
        )
        Spacer(Modifier.height(10.dp))
        Text(
            stringResource(if (onDrive && !driveThere) R.string.settings_reserve_place_gone else R.string.settings_reserve_place_hint),
            color = palette.textSecondary,
            fontSize = 13.sp,
            lineHeight = 18.sp
        )
    }
}

/** The road reserve shows the actual indexed files. Their formats and sizes can differ. */
@Composable
internal fun RoadReserveRows(
    sizeMb: Int,
    onSizeChange: (Int) -> Unit,
    usedBytes: Long,
    onClear: () -> Unit,
    entryCount: Int
) {
    val palette = HiFi.palette
    val sizes = SettingsRepository.ROAD_RESERVE_SIZES_MB
    val enabled = sizeMb > 0
    val labels = sizes.map { mb ->
        when {
            mb == 0 -> stringResource(R.string.settings_reserve_off)
            mb >= 1024 -> stringResource(R.string.settings_reserve_gb, mb / 1024)
            else -> stringResource(R.string.settings_reserve_mb, mb)
        }
    }
    SegmentedRow(Icons.Rounded.Route, stringResource(R.string.settings_reserve_size)) {
        Text(stringResource(R.string.settings_reserve_hint), color = palette.textSecondary, fontSize = 13.sp, lineHeight = 18.sp)
        Spacer(Modifier.height(12.dp))
        val selectedIdx = sizes.indexOf(sizeMb).coerceAtLeast(0)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth < 440.dp && sizes.size == 6) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HiFiSegmented(
                        options = labels.take(3),
                        selectedIndex = if (selectedIdx in 0..2) selectedIdx else -1,
                        onSelect = { onSizeChange(sizes[it]) },
                        fontSize = 13.sp
                    )
                    HiFiSegmented(
                        options = labels.drop(3),
                        selectedIndex = if (selectedIdx in 3..5) selectedIdx - 3 else -1,
                        onSelect = { onSizeChange(sizes[it + 3]) },
                        fontSize = 13.sp
                    )
                }
            } else {
                HiFiSegmented(
                    options = labels,
                    selectedIndex = selectedIdx,
                    onSelect = { onSizeChange(sizes[it]) },
                    fontSize = 13.sp
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        val usageText = if (!enabled) {
            stringResource(R.string.settings_reserve_estimate_off)
        } else {
            val count = russianQuantityString(entryCount, R.string.reserve_count_one, R.string.reserve_count_few, R.string.reserve_count_many)
            val limit = labels.getOrNull(sizes.indexOf(sizeMb)) ?: stringResource(R.string.settings_reserve_mb, sizeMb)
            val used = formatSize(usedBytes).removeSuffix(" " + limit.substringAfterLast(' '))
            stringResource(R.string.settings_reserve_used, used, limit, count)
        }
        Text(
            usageText,
            color = palette.textPrimary.copy(alpha = 0.86f),
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            lineHeight = 20.sp
        )
        if (enabled) {
            val limitBytes = sizeMb * 1024L * 1024L
            val fraction = (usedBytes.toFloat() / limitBytes).coerceIn(0f, 1f)
            Spacer(Modifier.height(10.dp))
            Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(if (palette.isDark) Color.Black.copy(alpha = 0.45f) else palette.wellMid)) {
                Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().clip(RoundedCornerShape(3.dp)).background(Brush.verticalGradient(listOf(if (palette.isDark) palette.paper else palette.textPrimary, palette.steelEdge))))
            }
        }
    }
    if (enabled) {
        SettingsRow(
            icon = Icons.Rounded.DeleteOutline,
            title = stringResource(R.string.settings_reserve_clear_title),
            chevron = false,
            onClick = null,
            trailing = {
                TextButton(onClick = onClear) {
                    Text(stringResource(R.string.settings_clear), color = palette.danger, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        )
    }
    Text(
        stringResource(R.string.settings_reserve_note),
        color = palette.textTertiary,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 2.dp, bottom = 12.dp)
    )
}

/** UI scale for screens whose reported density is wrong (dense car head units); applied in MainActivity. */
@Composable
internal fun UiScaleRow(auto: Boolean, onAutoChange: (Boolean) -> Unit, manualScale: Float, onManualChange: (Float) -> Unit) {
    val palette = HiFi.palette
    val resources = LocalResources.current
    val context = androidx.compose.ui.platform.LocalContext.current
    val window = com.korenskoy.yandexmusic.utils.currentWindowSizePx()
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    val info = com.korenskoy.yandexmusic.utils.LocalDisplayScaleInfo.current ?: remember(resources, configuration, window, context) {
        val (screenW, screenH) = DisplayScale.realDisplaySizePx(context)
        DisplayScale.analyze(resources.displayMetrics, screenW, screenH, window.width, window.height)
    }
    val ceiling = DisplayScale.manualCeiling(info.windowWidthPx, info.windowHeightPx, info.reportedDpi)
    // Kept above the header so the top-right percentage tracks live slider drags.
    var value by remember(manualScale, ceiling) { mutableFloatStateOf(manualScale.coerceAtMost(ceiling)) }
    val windowMode = if (info.isSubWindow) {
        stringResource(R.string.settings_ui_scale_mode_window, info.windowWidthPx, info.windowHeightPx)
    } else {
        stringResource(R.string.settings_ui_scale_mode_full)
    }
    Column(Modifier.fillMaxWidth().padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconPlaque(Icons.Rounded.Fullscreen, size = 32.dp)
            Spacer(Modifier.width(12.dp))
            Text(stringResource(R.string.settings_ui_scale_title), color = palette.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            val percent = ((if (auto) info.autoScale else value) * 100).roundToInt()
            Text("$percent%", color = palette.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(12.dp))
        HiFiSegmented(
            options = listOf(stringResource(R.string.settings_ui_scale_auto), stringResource(R.string.settings_ui_scale_manual)),
            selectedIndex = if (auto) 0 else 1,
            onSelect = { onAutoChange(it == 0) }
        )
        Spacer(Modifier.height(10.dp))
        if (auto) {
            val physical = if (info.physicalDpi > 0) info.physicalDpi.toString() else "—"
            Text(
                stringResource(R.string.settings_ui_scale_auto_info, info.widthPx, info.heightPx, windowMode, info.reportedDpi, physical, (info.autoScale * 100).roundToInt()),
                color = palette.textTertiary,
                fontSize = 13.sp,
                lineHeight = 18.sp
            )
            // Why not what the screen says: a density that cannot be true, or a limit so that everything fits
            when (info.reason) {
                AutoScaleReason.IMPLAUSIBLE -> stringResource(R.string.settings_ui_scale_implausible, String.format(java.util.Locale.US, "%.1f", info.impliedDiagonalIn))
                AutoScaleReason.LIMITED -> stringResource(R.string.settings_ui_scale_limited)
                else -> null
            }?.let { Text(it, color = palette.textTertiary, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 4.dp)) }
        } else {
            // No further than this screen holds every page (a short side of 290 dp at the least)
            Text(
                stringResource(R.string.settings_ui_scale_manual_value, (value * 100).roundToInt(), (info.reportedDpi * value).roundToInt(), windowMode),
                color = palette.textTertiary,
                fontSize = 13.sp
            )
            HiFiSlider(
                value = value, onValueChange = { value = it }, onValueChangeFinished = { onManualChange(value) },
                valueRange = 0.5f..ceiling, steps = ((ceiling - 0.5f) / 0.05f).roundToInt().coerceAtLeast(1) - 1
            )
            if (ceiling < SettingsRepository.MAX_UI_SCALE) {
                Text(
                    stringResource(R.string.settings_ui_scale_ceiling, (ceiling * 100).roundToInt()),
                    color = palette.textTertiary, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 4.dp)
                )
            }
        }
        // The car screen fits itself to the screen whatever the scale: said here, where the scale is looked for
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.settings_ui_scale_car_note), color = palette.textTertiary, fontSize = 13.sp, lineHeight = 18.sp)
    }
}

/** Musical preferences: favorite genres and artists synced with the account to tune My Wave (#14). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ColumnScope.TastesPage(
    tastes: TastesUiState,
    actions: SettingsActions,
    onSaved: () -> Unit
) {
    val palette = HiFi.palette
    androidx.compose.runtime.LaunchedEffect(Unit) {
        if (!tastes.loaded && !tastes.loading) actions.onOpenTastes()
    }
    when {
        tastes.loading || (!tastes.loaded && !tastes.error) -> {
            Box(Modifier.fillMaxWidth().padding(vertical = 32.dp), contentAlignment = Alignment.Center) {
                HiFiActivityIndicator()
            }
            return
        }
        tastes.error && tastes.genres.isEmpty() && tastes.artists.isEmpty() -> {
            HiFiErrorState(
                onRetry = actions.onOpenTastes,
                message = stringResource(R.string.catalog_load_failed)
            )
            return
        }
    }

    Text(
        text = stringResource(R.string.tastes_intro),
        color = palette.textSecondary,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        modifier = Modifier.padding(top = 6.dp, bottom = 12.dp)
    )

    if (tastes.genres.isNotEmpty()) {
        Text(
            text = stringResource(R.string.tastes_genres_title),
            color = palette.textPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(bottom = 10.dp)
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            tastes.genres.forEach { genre ->
                val selected = genre.id in tastes.selectedGenres
                Box(
                    modifier = Modifier
                        .heightIn(min = 38.dp)
                        .then(
                            if (selected) Modifier.hifiAnodized(CircleShape)
                            else Modifier.hifiGlass(CircleShape, fill = palette.pillFill, border = palette.glassBorder)
                        )
                        .clickable(role = Role.Checkbox) { actions.onToggleTasteGenre(genre.id) }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = genre.title,
                        color = palette.textPrimary,
                        fontSize = 13.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        Spacer(Modifier.height(18.dp))
    }

    Text(
        text = stringResource(R.string.tastes_artists_title),
        color = palette.textPrimary,
        fontSize = 15.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(bottom = 10.dp)
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .hifiRecessed(16.dp)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Rounded.Search, contentDescription = null, tint = palette.textTertiary, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (tastes.artistQuery.isEmpty()) {
                Text(stringResource(R.string.tastes_artist_search_hint), color = palette.textTertiary, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            BasicTextField(
                value = tastes.artistQuery,
                onValueChange = actions.onTasteArtistQueryChange,
                singleLine = true,
                textStyle = TextStyle(color = palette.textPrimary, fontSize = 14.sp),
                cursorBrush = SolidColor(palette.textPrimary),
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (tastes.artistQuery.isNotEmpty()) {
            Icon(
                Icons.Rounded.Close,
                contentDescription = stringResource(R.string.cd_zakryt),
                tint = palette.textSecondary,
                modifier = Modifier
                    .size(20.dp)
                    .clickable(role = Role.Button) { actions.onTasteArtistQueryChange("") }
            )
        }
    }
    Spacer(Modifier.height(12.dp))

    val shownArtists = if (tastes.artistQuery.trim().length >= 2) tastes.artistSearchResults else tastes.artists
    if (tastes.searchingArtists) {
        Box(Modifier.fillMaxWidth().padding(vertical = 16.dp), contentAlignment = Alignment.Center) {
            HiFiActivityIndicator()
        }
    } else if (shownArtists.isNotEmpty()) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            shownArtists.forEach { artist ->
                val id = artist.idString ?: return@forEach
                val selected = id in tastes.selectedArtistIds
                Row(
                    modifier = Modifier
                        .heightIn(min = 42.dp)
                        .then(
                            if (selected) Modifier.hifiAnodized(CircleShape)
                            else Modifier.hifiGlass(CircleShape, fill = palette.pillFill, border = palette.glassBorder)
                        )
                        .clickable(role = Role.Checkbox) { actions.onToggleTasteArtist(artist) }
                        .padding(start = 6.dp, end = 12.dp, top = 5.dp, bottom = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Cover(artist.coverUri, Icons.Rounded.Person, CircleShape, 28.dp)
                    Text(
                        text = artist.name.orEmpty(),
                        color = palette.textPrimary,
                        fontSize = 13.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 170.dp)
                    )
                    if (selected) {
                        Icon(Icons.Rounded.Check, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
    }

    if (tastes.error) {
        Text(
            text = stringResource(R.string.catalog_load_failed),
            color = palette.danger,
            fontSize = 13.sp,
            modifier = Modifier.padding(top = 12.dp)
        )
    }
    Spacer(Modifier.height(18.dp))
    MetalPillButton(
        text = if (tastes.saving) "..." else stringResource(R.string.tastes_save_and_refresh),
        onClick = { actions.onSaveTastes(onSaved) },
        enabled = tastes.loaded && !tastes.saving,
        modifier = Modifier.fillMaxWidth(),
        height = 48.dp
    )
    Spacer(Modifier.height(8.dp))
}
