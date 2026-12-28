package com.korenskoy.yandexmusic.presentation.main.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.DirectionsCar
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.domain.repository.SafeInsets
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import com.korenskoy.yandexmusic.presentation.hifi.ActionWindowPage
import com.korenskoy.yandexmusic.presentation.hifi.ActionWindowSurface
import com.korenskoy.yandexmusic.presentation.hifi.GlassPillButton
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.hifi.HiFiMotion
import com.korenskoy.yandexmusic.presentation.hifi.MetalPillButton
import com.korenskoy.yandexmusic.utils.ExtraSafeInsetsPx
import com.korenskoy.yandexmusic.utils.LocalExtraSafeInsets
import com.korenskoy.yandexmusic.utils.LocalInterfaceScale
import com.korenskoy.yandexmusic.utils.WindowSizeDp
import com.korenskoy.yandexmusic.utils.clampExtraSafeInsetsPx
import com.korenskoy.yandexmusic.utils.currentWindowSizePx
import kotlin.math.roundToInt

internal val SettingsPage.isDisplayPage: Boolean
    get() = this == SettingsPage.SCALE_INSETS || this == SettingsPage.SAFE_ZONE || this == SettingsPage.UI_SCALE

@Composable
internal fun displayScaleSummary(state: SettingsUiState): String =
    if (state.uiScaleAuto) stringResource(R.string.settings_ui_scale_auto)
    else stringResource(R.string.settings_summary_scale_percent, (state.uiScaleManual * 100).roundToInt())

/** The root already subtracted the configured edges. Recover the unscaled bounds before previewing a draft. */
@Composable
private fun rawWindow(): IntSize {
    val size = currentWindowSizePx()
    val extra = LocalExtraSafeInsets.current
    return IntSize(size.width + extra.left + extra.right, size.height + extra.top + extra.bottom)
}

@Composable
private fun systemInsets(): ExtraSafeInsetsPx {
    val bars = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    val density = LocalDensity.current
    return ExtraSafeInsetsPx(
        left = bars.getLeft(density, LayoutDirection.Ltr),
        top = bars.getTop(density),
        right = bars.getRight(density, LayoutDirection.Ltr),
        bottom = bars.getBottom(density)
    )
}

internal fun ExtraSafeInsetsPx.withSystem(bars: ExtraSafeInsetsPx) = ExtraSafeInsetsPx(
    maxOf(left, bars.left), maxOf(top, bars.top), maxOf(right, bars.right), maxOf(bottom, bars.bottom)
)

@Composable
internal fun carAvailableWindowDp(): WindowSizeDp {
    val pixels = rawWindow()
    val insets = LocalExtraSafeInsets.current.withSystem(systemInsets())
    val density = LocalDensity.current.density
    return WindowSizeDp(
        ((pixels.width - insets.left - insets.right) / density).toInt().coerceAtLeast(0),
        ((pixels.height - insets.top - insets.bottom) / density).toInt().coerceAtLeast(0)
    )
}

// A second visit while AnimatedContent is reversing must not revive an abandoned editor.
private class DisplayVisit(val page: SettingsPage)

@Composable
internal fun DisplayOptionsWindow(
    page: SettingsPage,
    state: SettingsUiState,
    actions: SettingsActions,
    onOpen: (SettingsPage) -> Unit,
    onBack: () -> Unit,
    onClose: () -> Unit
) {
    val saved = SafeInsets(state.safeInsetLeftDp, state.safeInsetRightDp, state.safeInsetTopDp, state.safeInsetBottomDp)
    val tag = when (page) {
        SettingsPage.SCALE_INSETS -> "scale_insets_window"
        SettingsPage.UI_SCALE -> "ui_scale_window"
        SettingsPage.SAFE_ZONE -> "safe_zone_window"
        else -> return
    }

    // One dialog owns the entire visit. Replacing it per page used to reveal the Interface
    // window between dismissing the previous dialog and the first visible frame of its successor.
    ActionWindowSurface(tag, onClose) { tiny ->
        var visit by remember { mutableStateOf(DisplayVisit(page)) }
        AnimatedContent(
            targetState = page,
            transitionSpec = HiFiMotion.windowContentTransition(),
            contentAlignment = Alignment.Center,
            label = "settings_display_page"
        ) { shown ->
            val active = page == shown
            val focus = remember { FocusRequester() }
            val input = LocalInputModeManager.current
            LaunchedEffect(active) {
                if (active && input.inputMode == InputMode.Keyboard) {
                    withFrameNanos { }
                    focus.requestFocus()
                }
            }
            Box(Modifier.settingsPageActive(active)) {
                when (shown) {
                    SettingsPage.SCALE_INSETS -> DisplayOptionsList(
                        state, saved, tiny, onClose, focus, visit.page,
                        onOpen = { next ->
                            visit = DisplayVisit(next)
                            onOpen(next)
                        }
                    )
                    SettingsPage.UI_SCALE -> ActionWindowPage(
                        stringResource(R.string.settings_ui_scale_title), onClose, tiny
                    ) {
                        BackHandler(enabled = active, onBack = onBack)
                        Box(Modifier.focusRequester(focus)) {
                            UiScaleRow(state.uiScaleAuto, actions.onUiScaleAutoChange, state.uiScaleManual, actions.onUiScaleManualChange)
                        }
                    }
                    SettingsPage.SAFE_ZONE -> key(visit) {
                        SafeZoneEditor(saved, state.profileKey, actions, onBack, onClose, tiny, active, focus)
                    }
                    else -> Unit
                }
            }
        }
    }
}

/** During the short overlap only the destination accepts taps, focus and accessibility actions. */
internal fun Modifier.settingsPageActive(active: Boolean): Modifier =
    if (active) this else clearAndSetSemantics { }
        .focusProperties { onEnter = { cancelFocusChange() } }
        .focusGroup()
        .pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
            }
        }

@Composable
private fun DisplayOptionsList(
    state: SettingsUiState,
    saved: SafeInsets,
    tiny: Boolean,
    onClose: () -> Unit,
    focus: FocusRequester,
    opener: SettingsPage,
    onOpen: (SettingsPage) -> Unit
) {
    val palette = HiFi.palette
    ActionWindowPage(stringResource(R.string.interface_scale_insets), onClose, tiny) {
        Column(Modifier.fillMaxWidth().background(palette.cardFill, RoundedCornerShape(18.dp))) {
            Box(if (opener != SettingsPage.SAFE_ZONE) Modifier.focusRequester(focus) else Modifier) {
                SettingsRow(
                    Icons.Rounded.AspectRatio,
                    stringResource(R.string.settings_ui_scale_title),
                    { onOpen(SettingsPage.UI_SCALE) },
                    value = displayScaleSummary(state)
                )
            }
            Box(if (opener == SettingsPage.SAFE_ZONE) Modifier.focusRequester(focus) else Modifier) {
                SettingsRow(
                    Icons.Rounded.Fullscreen,
                    stringResource(R.string.settings_safe_zone_title),
                    { onOpen(SettingsPage.SAFE_ZONE) },
                    value = stringResource(
                        when (saved) {
                            SafeInsets() -> R.string.interface_zone_auto
                            SafeInsets.LiAuto -> R.string.interface_zone_li
                            else -> R.string.settings_ui_scale_manual
                        }
                    )
                )
            }
        }
    }
}

@Composable
private fun SafeZoneEditor(
    saved: SafeInsets,
    profile: String,
    actions: SettingsActions,
    onBack: () -> Unit,
    onClose: () -> Unit,
    tiny: Boolean,
    active: Boolean,
    focus: FocusRequester
) {
    // A profile change or a concurrent settings update discards the old draft.
    var draft by remember(profile, saved) { mutableStateOf(saved) }
    var editing by remember(profile, saved) { mutableStateOf(false) }
    val palette = HiFi.palette
    ActionWindowPage(
        title = stringResource(R.string.settings_safe_zone_title),
        onClose = onClose,
        tiny = tiny,
        footer = {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                GlassPillButton(stringResource(R.string.wave_tune_reset), onClick = {
                    draft = SafeInsets()
                    editing = false
                }, height = 44.dp)
                MetalPillButton(stringResource(R.string.interface_zone_apply), onClick = {
                    if (draft != saved) actions.onSafeInsetsChange(draft.left, draft.right, draft.top, draft.bottom)
                    onClose()
                }, height = 44.dp)
            }
        }
    ) {
        BackHandler(enabled = active) { if (editing) editing = false else onBack() }
        Text(stringResource(R.string.settings_safe_zone_desc), color = palette.textSecondary, fontSize = 14.sp)
        Column(Modifier.focusRequester(focus).fillMaxWidth().background(palette.cardFill, RoundedCornerShape(18.dp))) {
            SettingsRow(
                Icons.Rounded.Dashboard, stringResource(R.string.interface_zone_auto),
                onClick = { draft = SafeInsets(); editing = false },
                value = stringResource(R.string.interface_zone_system),
                chevron = false,
                trailing = { RadioMark(draft == SafeInsets() && !editing) }
            )
            SettingsRow(
                Icons.Rounded.DirectionsCar, stringResource(R.string.interface_zone_li),
                onClick = { draft = SafeInsets.LiAuto; editing = false },
                value = stringResource(R.string.interface_zone_li_desc),
                chevron = false,
                trailing = { RadioMark(draft == SafeInsets.LiAuto && !editing) }
            )
            SettingsRow(
                Icons.Rounded.Tune, stringResource(R.string.settings_ui_scale_manual),
                onClick = { editing = !editing },
                chevron = !editing,
                trailing = { RadioMark(editing || (draft != SafeInsets() && draft != SafeInsets.LiAuto)) }
            )
        }
        SafeZonePreview(draft)
        if (editing) {
            SafeInsetStepper("left", stringResource(R.string.settings_safe_zone_left, draft.left), draft.left) { draft = draft.copy(left = it) }
            SafeInsetStepper("right", stringResource(R.string.settings_safe_zone_right, draft.right), draft.right) { draft = draft.copy(right = it) }
            SafeInsetStepper("top", stringResource(R.string.settings_safe_zone_top, draft.top), draft.top) { draft = draft.copy(top = it) }
            SafeInsetStepper("bottom", stringResource(R.string.settings_safe_zone_bottom, draft.bottom), draft.bottom) { draft = draft.copy(bottom = it) }
        }
    }
}

@Composable
private fun SafeZonePreview(draft: SafeInsets) {
    val raw = rawWindow()
    if (raw.width <= 0 || raw.height <= 0) return
    val density = LocalDensity.current.density / LocalInterfaceScale.current
    val requested = ExtraSafeInsetsPx(
        (draft.left * density).roundToInt(),
        (draft.top * density).roundToInt(),
        (draft.right * density).roundToInt(),
        (draft.bottom * density).roundToInt()
    )
    val bounded = clampExtraSafeInsetsPx(
        raw.width, raw.height, requested.left, requested.top, requested.right, requested.bottom, (240 * density).toInt()
    )
    val insets = bounded.withSystem(systemInsets())
    val w = (raw.width - insets.left - insets.right).coerceAtLeast(0)
    val h = (raw.height - insets.top - insets.bottom).coerceAtLeast(0)
    val palette = HiFi.palette
    Text(stringResource(R.string.interface_zone_preview), color = palette.textSecondary, fontSize = 13.sp)
    Canvas(Modifier.fillMaxWidth().height(100.dp).testTag("safe_zone_preview")) {
        val scale = minOf(size.width / raw.width, size.height / raw.height)
        val frame = Size(raw.width * scale, raw.height * scale)
        val origin = Offset((size.width - frame.width) / 2f, (size.height - frame.height) / 2f)
        val room = Size(w * scale, h * scale)
        val content = origin + Offset(insets.left * scale, insets.top * scale)
        drawRoundRect(palette.textSecondary.copy(alpha = 0.18f), origin, frame, CornerRadius(8.dp.toPx()))
        drawRoundRect(palette.cardFill, content, room, CornerRadius(8.dp.toPx()))
        drawRoundRect(palette.textSecondary, content, room, CornerRadius(8.dp.toPx()), style = Stroke(1.dp.toPx()))
        val radius = minOf(room.width, room.height) / 6f
        val center = content + Offset(room.width * 0.5f, room.height * 0.46f)
        drawCircle(palette.textPrimary.copy(alpha = 0.2f), radius, center)
        for (x in listOf(-0.2f, 0.2f)) {
            drawLine(palette.textPrimary, center + Offset(x * radius, -0.35f * radius), center + Offset(x * radius, 0.35f * radius), radius * 0.2f)
        }
        drawLine(
            palette.textPrimary, content + Offset(room.width * 0.12f, room.height * 0.8f),
            content + Offset(room.width * 0.88f, room.height * 0.8f), 1.5.dp.toPx()
        )
    }
    Text(stringResource(R.string.interface_zone_viewport, w, h), color = palette.textSecondary, fontSize = 13.sp)
    if (bounded != requested) Text(stringResource(R.string.interface_zone_limited), color = palette.textTertiary, fontSize = 13.sp)
}

@Composable
private fun SafeInsetStepper(edge: String, label: String, value: Int, onChange: (Int) -> Unit) {
    val max = SettingsRepository.MAX_SAFE_INSET_DP
    Text(label, color = HiFi.palette.textSecondary, fontSize = 14.sp)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        for (delta in listOf(-16, -1, 1, 16)) {
            val text = if (delta > 0) "+$delta" else "−${-delta}"
            GlassPillButton(
                text,
                onClick = { onChange((value + delta).coerceIn(0, max)) },
                modifier = Modifier.weight(1f)
                    .testTag("zone_${edge}_$delta")
                    .semantics { contentDescription = "$label, $text" },
                height = 44.dp,
                enabled = if (delta < 0) value > 0 else value < max
            )
        }
    }
}
