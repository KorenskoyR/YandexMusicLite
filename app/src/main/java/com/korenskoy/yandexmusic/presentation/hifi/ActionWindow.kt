package com.korenskoy.yandexmusic.presentation.hifi

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.korenskoy.yandexmusic.R

/** The same window for playback actions and compact settings on the phone and head unit. */
@Composable
internal fun ActionWindow(
    title: String,
    tag: String,
    onClose: () -> Unit,
    maxWidth: Dp = 500.dp,
    footer: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    ActionWindowSurface(tag, onClose, maxWidth) { tiny ->
        ActionWindowPage(title, onClose, tiny, footer, content)
    }
}

/** Keep the Android window, scrim and card in place while navigating between related pages. */
@Composable
internal fun ActionWindowSurface(
    tag: String,
    onClose: () -> Unit,
    maxWidth: Dp = 500.dp,
    body: @Composable (tiny: Boolean) -> Unit
) {
    val palette = HiFi.palette
    val dismiss by rememberUpdatedState(onClose)
    val showing = remember { MutableTransitionState(false).apply { targetState = true } }
    AppDialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(
            Modifier.fillMaxSize().remoteFocus().background(palette.scrim)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .pointerInput(Unit) { detectTapGestures { dismiss() } }
                .padding(horizontal = 12.dp, vertical = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            AnimatedVisibility(visibleState = showing, enter = HiFiMotion.windowEnter()) {
                BoxWithConstraints(
                    Modifier.widthIn(max = maxWidth).fillMaxWidth().testTag(tag)
                        .clip(HiFiDialogDefaults.Shape).background(palette.sheetFill)
                        .border(1.dp, palette.glassBorder, HiFiDialogDefaults.Shape)
                        // Keep the backdrop from receiving blank-area taps without merging the dialog semantics.
                        .pointerInput(Unit) { detectTapGestures { } }
                ) {
                    body(maxHeight < 250.dp)
                }
            }
        }
    }
}

/** The scroll belongs to the page. A short launcher strip scrolls the header and footer with it. */
@Composable
internal fun ActionWindowPage(
    title: String,
    onClose: () -> Unit,
    tiny: Boolean,
    footer: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val palette = HiFi.palette
    val scroll = rememberScrollState()
    Column(
        Modifier.fillMaxWidth().padding(if (tiny) 10.dp else 16.dp)
            .then(if (tiny) Modifier.verticalScroll(scroll) else Modifier),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                title,
                color = palette.textPrimary,
                fontSize = 21.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            GlassCircleButton(onClick = onClose, contentDescription = stringResource(R.string.cd_zakryt), size = 44.dp) {
                Icon(Icons.Rounded.Close, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(20.dp))
            }
        }
        Column(
            modifier = Modifier.fillMaxWidth().then(if (tiny) Modifier else Modifier.weight(1f, fill = false).verticalScroll(scroll)),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content
        )
        footer?.invoke()
    }
}
