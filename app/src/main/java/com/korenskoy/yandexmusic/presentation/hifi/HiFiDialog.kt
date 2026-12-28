package com.korenskoy.yandexmusic.presentation.hifi

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.ui.graphics.Brush
import com.korenskoy.yandexmusic.utils.LocalExtraSafeInsets
import com.korenskoy.yandexmusic.utils.LocalInterfaceScale
import com.korenskoy.yandexmusic.utils.extraSafeInsetsPadding
import androidx.compose.material3.LocalContentColor
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.unit.Density
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Dialog
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** The Hi-Fi dialog surface: the same dark sheet as Settings, a thin light rim, no tonal tint. */
object HiFiDialogDefaults {
    @Deprecated("Use containerColor() for theme support")
    val Container = Color(0xFF15171F)
    val Shape = RoundedCornerShape(28.dp)
    @Deprecated("Use rimColor() for theme support")
    val Rim = Color.White.copy(alpha = 0.10f)

    /** Text fields inside dialogs: recessed well matching current theme, steel focus rim. */
    @Composable
    fun textFieldColors(): TextFieldColors {
        val p = HiFi.palette
        val fieldBg = if (p.isDark) Color.Black.copy(alpha = 0.30f) else Color(0xFF11141C).copy(alpha = 0.05f)
        return OutlinedTextFieldDefaults.colors(
            focusedTextColor = p.textPrimary,
            unfocusedTextColor = p.textPrimary,
            focusedContainerColor = fieldBg,
            unfocusedContainerColor = fieldBg,
            focusedBorderColor = p.textPrimary.copy(alpha = 0.45f),
            unfocusedBorderColor = p.glassBorder,
            cursorColor = p.textPrimary,
            focusedPlaceholderColor = p.textTertiary,
            unfocusedPlaceholderColor = p.textTertiary
        )
    }

    @Composable
    fun containerColor(): Color = HiFi.palette.dialogContainer

    @Composable
    fun rimColor(): Color = HiFi.palette.hairline
}

enum class HiFiDialogActionKind { Primary, Danger, Quiet }

internal val LocalDialogGroup = staticCompositionLocalOf<DialogGroup?> { null }
internal val LocalReplacingDialog = compositionLocalOf { false }

/** Mark a same-frame dialog swap, independently of the order in which effects are disposed.
 * Each theme owns its markers. No Android windows or contexts are retained. */
internal class DialogGroup {
    private val open = linkedSetOf<Any>()

    @Composable
    fun replacement(): State<Boolean?> {
        val prior = remember(this) { open.lastOrNull() }
        val replaces = remember(this) { mutableStateOf<Boolean?>(if (prior == null) false else null) }
        DisposableEffect(this) {
            val marker = Any()
            open.add(marker)
            onDispose { open.remove(marker) }
        }
        // At commit all additions and removals are complete. A nested window leaves its parent
        // registered and keeps its normal entrance, even if the parent closes at a later time.
        if (prior != null) SideEffect {
            if (replaces.value == null) replaces.value = prior !in open
        }
        return replaces
    }
}

/**
 * A window over the app that keeps the app's own scale. A dialog is a separate window: Compose gives it the
 * system's density, so "Масштаб интерфейса" (the app's density) did not reach it — on a head unit that
 * reports a wrong density the update window, Settings and the questions were drawn at the system's size
 * (and cut off where the screen is short). The density the dialog is opened from is handed inside.
 */
@Composable
fun AppDialog(
    onDismissRequest: () -> Unit,
    properties: DialogProperties = DialogProperties(),
    content: @Composable () -> Unit
) {
    val appDensity = LocalDensity.current
    val appScale = LocalInterfaceScale.current
    val extraInsets = LocalExtraSafeInsets.current
    val replacement = LocalDialogGroup.current?.replacement()
    Dialog(onDismissRequest = onDismissRequest, properties = properties) {
        SyncDialogWindowSystemBars()
        CompositionLocalProvider(
            LocalReplacingDialog provides (replacement?.value == true),
            LocalDensity provides appDensity,
            LocalInterfaceScale provides appScale,
            LocalExtraSafeInsets provides extraInsets
        ) {
            if (extraInsets.isZero) {
                content()
            } else {
                val backdropModifier = if (properties.dismissOnClickOutside) {
                    Modifier.clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismissRequest
                    )
                } else {
                    Modifier
                }
                Box(
                    Modifier
                        .then(if (!properties.usePlatformDefaultWidth) Modifier.fillMaxSize() else Modifier)
                        .extraSafeInsetsPadding()
                        .then(backdropModifier),
                    contentAlignment = Alignment.Center
                ) {
                    content()
                }
            }
        }
    }
}

/** Popups and sheets (menus, the track's sheet) are windows too: their content gets the app's scale back. */
@Composable
fun AppScale(density: Density, content: @Composable () -> Unit) =
    CompositionLocalProvider(LocalDensity provides density, content = content)

/**
 * A dialog in the Hi-Fi language. [confirm] and [dismiss] are usually [HiFiDialogAction]s: the main
 * action is a metal capsule (a red glass one when it destroys something), the way out a quiet text.
 * Drawn at the app's scale; a long text scrolls, so the actions are never pushed out of the screen.
 */
@Composable
fun HiFiAlertDialog(
    onDismissRequest: () -> Unit,
    title: String,
    confirm: @Composable () -> Unit,
    dismiss: (@Composable () -> Unit)? = null,
    content: (@Composable () -> Unit)? = null
) {
    val palette = HiFi.palette
    val visible = remember { MutableTransitionState(false).apply { targetState = true } }
    AppDialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismissRequest
                ),
            contentAlignment = Alignment.Center
        ) {
            AnimatedVisibility(visibleState = visible, enter = HiFiMotion.windowEnter()) {
            Column(
                Modifier
                    .padding(horizontal = 16.dp, vertical = 16.dp)
                    .widthIn(min = 240.dp, max = 560.dp)
                    .clip(HiFiDialogDefaults.Shape)
                    .background(palette.dialogContainer)
                    .border(1.dp, palette.hairline, HiFiDialogDefaults.Shape)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                    .padding(20.dp)
            ) {
                Text(title, color = palette.textPrimary, fontWeight = FontWeight.ExtraBold, fontSize = 20.sp)
                if (content != null) {
                    Spacer(Modifier.height(16.dp))
                    val scroll = rememberScrollState()
                    Box(Modifier.weight(1f, fill = false)) {
                        Box(Modifier.verticalScroll(scroll)) {
                            CompositionLocalProvider(LocalContentColor provides palette.textSecondary) { content() }
                        }
                        if (scroll.canScrollBackward) {
                            Box(
                                Modifier
                                    .align(Alignment.TopCenter)
                                    .fillMaxWidth()
                                    .height(20.dp)
                                    .background(Brush.verticalGradient(listOf(palette.dialogContainer, Color.Transparent)))
                            )
                        }
                        if (scroll.canScrollForward) {
                            Box(
                                Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .height(20.dp)
                                    .background(Brush.verticalGradient(listOf(Color.Transparent, palette.dialogContainer)))
                            )
                        }
                    }
                }
                Spacer(Modifier.height(18.dp))
                FlowRow(
                    Modifier.align(Alignment.End),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically
                ) {
                    dismiss?.invoke()
                    confirm()
                }
            }
            }
        }
    }
}

@Composable
fun HiFiDialogAction(
    text: String,
    onClick: () -> Unit,
    kind: HiFiDialogActionKind = HiFiDialogActionKind.Primary,
    enabled: Boolean = true
) {
    val palette = HiFi.palette
    when (kind) {
        HiFiDialogActionKind.Primary ->
            MetalPillButton(text, onClick, Modifier.widthIn(min = 112.dp), height = 44.dp, enabled = enabled)
        HiFiDialogActionKind.Danger -> Box(
            modifier = Modifier
                .height(44.dp)
                .widthIn(min = 112.dp)
                .graphicsLayer { alpha = if (enabled) 1f else 0.45f }
                .hifiGlass(CircleShape, fill = palette.danger.copy(alpha = 0.14f), border = palette.danger.copy(alpha = 0.40f))
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(horizontal = 20.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(text, color = palette.danger, fontWeight = FontWeight.Bold, fontSize = 15.sp)
        }
        HiFiDialogActionKind.Quiet -> HiFiTextAction(text, onClick)
    }
}
