package com.korenskoy.yandexmusic.presentation.hifi

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.onFocusedBoundsChanged
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.unit.dp

/**
 * D-pad fallback and Tab both use Compose's focus search. Stop it at the visible layer, but
 * release the boundary as soon as the exit animation starts so the opener can take focus.
 */
@Composable
internal fun Modifier.remoteLayer(active: Boolean): Modifier {
    val group = remember { FocusRequester() }
    val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    val focused = remember { mutableStateOf(false) }
    LaunchedEffect(active, keyboard) {
        if (active && keyboard) {
            withFrameNanos { }
            if (!focused.value) group.requestFocus()
        }
    }
    return focusRequester(group)
        .onFocusChanged { focused.value = it.hasFocus }
        .focusProperties {
            onExit = { if (active) cancelFocusChange() }
            onEnter = { if (!active) cancelFocusChange() }
        }
        .focusGroup()
}

/** Keep the screen composed for shared transitions, but exclude the covered controls. */
@Composable
internal fun Modifier.behindPlayer(covered: Boolean): Modifier {
    val group = remember { FocusRequester() }
    val input = LocalInputModeManager.current
    val saved = remember { mutableStateOf(false) }
    LaunchedEffect(covered) {
        if (!covered && saved.value) {
            withFrameNanos { }
            saved.value = false
            if (input.inputMode == InputMode.Keyboard) group.restoreFocusedChild()
        }
    }
    return focusRequester(group)
        .focusProperties {
            onExit = { if (covered) saved.value = group.saveFocusedChild() }
            onEnter = { if (covered) cancelFocusChange() }
        }
        .focusGroup()
        .then(if (covered) Modifier.clearAndSetSemantics { } else Modifier)
}

/** The queue has two openers. Restore only the one that held keyboard focus before it opened. */
@Composable
internal fun Modifier.remoteOpener(covered: Boolean): Modifier {
    val requester = remember { FocusRequester() }
    val input = LocalInputModeManager.current
    val focused = remember { mutableStateOf(false) }
    val restore = remember { mutableStateOf(false) }
    if (covered) SideEffect { if (focused.value) restore.value = true }
    LaunchedEffect(covered) {
        if (!covered && restore.value) {
            restore.value = false
            if (input.inputMode == InputMode.Keyboard) requester.requestFocus()
        }
    }
    return focusRequester(requester).onFocusChanged { focused.value = it.isFocused }
}

/** One outline per window, including buttons that intentionally suppress the touch ripple. */
@Composable
internal fun Modifier.remoteFocus(): Modifier {
    val input = LocalInputModeManager.current
    val manager = LocalFocusManager.current
    var root by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var target by remember { mutableStateOf<Rect?>(null) }
    return this
        .onGloballyPositioned { root = it }
        .onFocusedBoundsChanged { child ->
            val owner = root
            target = if (owner?.isAttached == true && child?.isAttached == true) {
                owner.localBoundingBoxOf(child)
            } else null
        }
        .onKeyEvent { event ->
            // The child has first refusal, e.g. a slider or the search field.
            if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
            val direction = when (event.key) {
                Key.DirectionDown -> FocusDirection.Down
                Key.DirectionUp -> FocusDirection.Up
                Key.DirectionRight -> FocusDirection.Right
                Key.DirectionLeft -> FocusDirection.Left
                else -> return@onKeyEvent false
            }
            manager.moveFocus(direction) || manager.moveFocus(
                if (direction == FocusDirection.Down || direction == FocusDirection.Right) FocusDirection.Next
                else FocusDirection.Previous
            )
        }
        .drawWithContent {
            drawContent()
            if (input.inputMode != InputMode.Keyboard) return@drawWithContent
            val box = target?.deflate(2.dp.toPx()) ?: return@drawWithContent
            if (box.isEmpty) return@drawWithContent
            val radius = CornerRadius(minOf(box.height / 2, 14.dp.toPx()))
            drawRoundRect(Color.Black, box.topLeft, box.size, radius, style = Stroke(4.dp.toPx()))
            drawRoundRect(Color.White, box.topLeft, box.size, radius, style = Stroke(2.dp.toPx()))
        }
}
