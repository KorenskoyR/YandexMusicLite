package com.korenskoy.yandexmusic.presentation.voice

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.presentation.hifi.AppDialog
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.hifi.HiFiKnob
import kotlin.math.abs
import kotlin.math.sin

internal data class VoicePrompt(
    val title: String,
    val body: String,
    val choices: List<String>,
    val consent: Boolean = false
) {
    companion object {
        fun confirmation(action: SensitiveAction) =
            VoicePrompt(action.title, action.effect, listOf(action.response, "Отмена"), true)
    }
}

@Composable
private fun VoiceCard(title: String, onClose: () -> Unit, content: @Composable (wide: Boolean) -> Unit) {
    val palette = HiFi.palette
    AppDialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        BoxWithConstraints(
            Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClose)
                .windowInsetsPadding(WindowInsets.safeDrawing).padding(14.dp),
            contentAlignment = Alignment.Center
        ) {
            val wide = maxWidth >= 630.dp
            val radius = RoundedCornerShape(28.dp)
            Column(
                Modifier.widthIn(max = if (wide) 790.dp else 440.dp).fillMaxWidth()
                    .clip(radius).background(palette.sheetFill).border(1.dp, palette.glassBorder, radius)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }
                    .padding(horizontal = if (wide) 26.dp else 18.dp, vertical = 14.dp)
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        title.uppercase(), Modifier.weight(1f), color = palette.textSecondary,
                        fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp
                    )
                    IconButton(onClick = onClose, modifier = Modifier.background(palette.hairline, CircleShape)) {
                        Icon(Icons.Rounded.Close, stringResource(R.string.voice_cancel), tint = palette.textPrimary)
                    }
                }
                content(wide)
            }
        }
    }
}

@Composable
internal fun VoiceCommandGuide(onClose: () -> Unit) {
    VoiceCard(stringResource(R.string.voice_control_examples), onClose) {
        val palette = HiFi.palette
        val groups = remember { VoiceCommands.examples.groupBy { it.section } }
        LazyColumn(Modifier.heightIn(max = 510.dp).fillMaxWidth()) {
            item { Text(stringResource(R.string.voice_control_help), color = palette.textSecondary, fontSize = 15.sp) }
            groups.forEach { (section, examples) ->
                item {
                    Text(section, Modifier.padding(top = 20.dp, bottom = 8.dp), color = palette.textPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                }
                items(examples) { example ->
                    Text("«${example.phrase}»", Modifier.padding(vertical = 6.dp), color = palette.textPrimary, fontSize = 16.sp)
                }
            }
        }
    }
}

@Composable
internal fun VoiceCommandWindow(
    hearing: Listening.Hearing,
    prompt: VoicePrompt?,
    car: Boolean,
    bar: Boolean,
    onPhrase: (String) -> Unit,
    onClose: () -> Unit
) {
    val palette = HiFi.palette
    VoiceCard(stringResource(R.string.voice_control_heading), onClose) { wide ->
        Column(
            Modifier.verticalScroll(rememberScrollState()).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (wide) {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.weight(0.9f)) { HearingStatus(hearing, prompt, true, onClose) }
                    Box(Modifier.weight(1.1f)) { CommandExamples(prompt, true, car, bar, onPhrase) }
                }
            } else {
                HearingStatus(hearing, prompt, false, onClose)
                Spacer(Modifier.height(15.dp))
                CommandExamples(prompt, false, car, bar, onPhrase)
            }
            Text(
                stringResource(if (prompt?.consent == true) R.string.voice_control_timeout else R.string.voice_by_service),
                Modifier.padding(top = 16.dp, bottom = 5.dp),
                color = palette.textTertiary, fontSize = 13.sp, textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun HearingStatus(hearing: Listening.Hearing, prompt: VoicePrompt?, wide: Boolean, onClose: () -> Unit) {
    val palette = HiFi.palette
    val isRemoval = prompt?.consent == true && prompt.title.startsWith("Очистить")
    Column(
        Modifier.fillMaxWidth().padding(top = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(13.dp)
    ) {
        HiFiKnob(onClick = onClose, contentDescription = stringResource(R.string.voice_cancel), size = if (wide) 100.dp else 86.dp) {
            Icon(
                if (isRemoval) Icons.Rounded.Delete else Icons.Rounded.Mic,
                contentDescription = null, tint = palette.onMetal, modifier = Modifier.size(36.dp).align(Alignment.Center)
            )
        }
        Text(
            prompt?.title ?: stringResource(R.string.voice_speak), color = palette.textPrimary,
            fontWeight = FontWeight.ExtraBold, fontSize = if (wide) 26.sp else 22.sp, textAlign = TextAlign.Center,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
        )
        Text(
            hearing.partial.ifBlank { prompt?.body ?: stringResource(R.string.voice_control_prompt) },
            color = palette.textSecondary, textAlign = TextAlign.Center, fontSize = if (wide) 17.sp else 15.sp, maxLines = 4
        )
        if (prompt?.consent != true) {
            Canvas(Modifier.size(176.dp, 34.dp)) {
                repeat(35) { index ->
                    val x = size.width * (index + 0.5f) / 35f
                    val envelope = sin(index / 34f * Math.PI).toFloat()
                    val level = (0.25f + 0.75f * hearing.level) * abs(sin(index * 2.71f + hearing.level))
                    val height = 0.8.dp.toPx() + size.height * 0.43f * envelope * level
                    drawLine(
                        palette.textSecondary, Offset(x, center.y - height), Offset(x, center.y + height),
                        strokeWidth = 2.8.dp.toPx(), cap = StrokeCap.Round
                    )
                }
            }
        }
    }
}

@Composable
private fun CommandExamples(prompt: VoicePrompt?, wide: Boolean, car: Boolean, bar: Boolean, onPhrase: (String) -> Unit) {
    val palette = HiFi.palette
    var more by remember(prompt) { mutableStateOf(false) }
    val lines = prompt?.choices ?: if (more) {
        val last = when {
            !car -> "Настрой волну"
            bar -> "Скрой панель источников"
            else -> "Покажи панель источников"
        }
        listOf("Открой историю", "Встряхни мою волну", "Открой настройки интерфейса", last)
    } else {
        listOf("Открой настройки звука", "Кроссфейд пять секунд", "Покажи очередь", "Очисти кэш")
    }
    Column(Modifier.fillMaxWidth()) {
        val heading = when {
            prompt?.consent == true -> R.string.voice_control_reply
            more || prompt != null -> R.string.voice_control_commands
            else -> R.string.voice_control_example
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 45.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(heading).uppercase(), Modifier.weight(1f), color = palette.textSecondary,
                fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp
            )
            if (prompt == null) {
                Text(
                    stringResource(if (more) R.string.voice_control_back else R.string.voice_control_more),
                    Modifier.clickable { more = !more }.padding(vertical = 12.dp, horizontal = 4.dp),
                    color = palette.textPrimary, fontSize = if (wide) 16.sp else 14.sp, fontWeight = FontWeight.Bold
                )
            }
        }
        for (phrase in lines) {
            Spacer(Modifier.fillMaxWidth().height(1.dp).background(palette.hairline))
            Row(
                Modifier.fillMaxWidth().clickable { onPhrase(phrase) }.heightIn(min = if (wide) 58.dp else 50.dp)
                    .padding(vertical = 8.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(phrase, Modifier.weight(1f), color = palette.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = if (wide) 18.sp else 16.sp)
                Text("›", color = palette.textSecondary, fontSize = 23.sp)
            }
        }
    }
}
