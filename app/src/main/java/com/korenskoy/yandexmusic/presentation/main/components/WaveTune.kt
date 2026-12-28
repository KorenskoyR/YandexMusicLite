package com.korenskoy.yandexmusic.presentation.main.components

import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Waves
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.korenskoy.yandexmusic.presentation.hifi.AppDialog
import androidx.compose.ui.window.DialogProperties
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.presentation.hifi.HiFiSwitch
import com.korenskoy.yandexmusic.presentation.hifi.MetalPillButton
import com.korenskoy.yandexmusic.domain.model.WaveDiversity
import com.korenskoy.yandexmusic.domain.model.WaveLanguage
import com.korenskoy.yandexmusic.domain.model.WaveMood
import com.korenskoy.yandexmusic.domain.model.WaveStyle
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import com.korenskoy.yandexmusic.presentation.hifi.GlassCircleButton
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.hifi.HiFiMotion
import com.korenskoy.yandexmusic.presentation.hifi.HiFiType

// My Wave's character, mood and language: chips under the wave's title, a sheet on a phone, a panel
// on a side and in the car. A wave by a track gets "Back to My Wave" next to them.

@Composable
private fun WaveDiversity.label(): String = stringResource(
    when (this) {
        WaveDiversity.FAVORITE -> R.string.wave_diversity_favorite
        WaveDiversity.DISCOVER -> R.string.wave_diversity_discover
        WaveDiversity.POPULAR -> R.string.wave_diversity_popular
        WaveDiversity.KIDS -> R.string.wave_diversity_kids
        WaveDiversity.ANY -> R.string.wave_any_neuter
    }
)

@Composable
private fun WaveMood.label(): String = stringResource(
    when (this) {
        WaveMood.ACTIVE -> R.string.wave_mood_active
        WaveMood.FUN -> R.string.wave_mood_fun
        WaveMood.CALM -> R.string.wave_mood_calm
        WaveMood.SAD -> R.string.wave_mood_sad
        WaveMood.ANY -> R.string.wave_any_neuter
    }
)

@Composable
private fun WaveLanguage.label(): String = stringResource(
    when (this) {
        WaveLanguage.RUSSIAN -> R.string.wave_language_russian
        WaveLanguage.FOREIGN -> R.string.wave_language_foreign
        WaveLanguage.NO_WORDS -> R.string.wave_language_no_words
        WaveLanguage.ANY -> R.string.wave_any_masculine
    }
)

@Composable
private fun WaveStyle.label(): String = stringResource(
    when (this) {
        WaveStyle.ANY -> R.string.wave_any_masculine
        WaveStyle.ROCK -> R.string.wave_style_rock
        WaveStyle.RAP -> R.string.wave_style_rap
        WaveStyle.POP -> R.string.wave_style_pop
        WaveStyle.ELECTRONIC -> R.string.wave_style_electronic
        WaveStyle.RUS_ROCK -> R.string.wave_style_rus_rock
        WaveStyle.JAZZ -> R.string.wave_style_jazz
        WaveStyle.CLASSICAL -> R.string.wave_style_classical
        WaveStyle.METAL -> R.string.wave_style_metal
        WaveStyle.INDIE -> R.string.wave_style_indie
        WaveStyle.CHANSON -> R.string.wave_style_chanson
    }
)

/** "Незнакомое · Бодрое · Русский · Рок": only what differs from "any"; null when nothing does. */
@Composable
fun waveTuningSummary(tuning: WaveTuning): String? {
    if (tuning.favoriteArtistsOnly) return stringResource(R.string.wave_favorite_artists_only)
    val parts = buildList {
        if (tuning.diversity != WaveDiversity.ANY) add(tuning.diversity.label())
        if (tuning.mood != WaveMood.ANY) add(tuning.mood.label())
        if (tuning.language != WaveLanguage.ANY) add(tuning.language.label())
        if (tuning.style != WaveStyle.ANY) add(tuning.style.label())
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

/** Chip options for My Wave tuning without "ANY" placeholders (#11, #15). */
object WaveTuneOptions {
    val diversities: List<WaveDiversity> = WaveDiversity.entries.filter { it != WaveDiversity.ANY }
    val moods: List<WaveMood> = WaveMood.entries.filter { it != WaveMood.ANY }
    val languages: List<WaveLanguage> = WaveLanguage.entries.filter { it != WaveLanguage.ANY }
    val styles: List<WaveStyle> = WaveStyle.entries.filter { it != WaveStyle.ANY }
}

/** Tapping an already selected option resets that field back to [default]. */
fun <T> toggleWaveField(current: T, clicked: T, default: T): T =
    if (current == clicked) default else clicked

/**
 * The line under the wave's title. My Wave: one chip with the current choice (or "Настроить волну").
 * A wave by a track: "К моей волне" and "Настроить".
 */
@Composable
fun WaveTuneChips(
    tuning: WaveTuning,
    trackWave: Boolean,
    onTune: () -> Unit,
    onBackToMyWave: () -> Unit,
    modifier: Modifier = Modifier,
    height: Dp = 36.dp,
    fontSize: TextUnit = 14.sp,
    onReset: (() -> Unit)? = null
) {
    val palette = HiFi.palette
    BoxWithConstraints(modifier) {
        val compact = maxWidth < 170.dp
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (trackWave) {
                WavePill(Icons.Rounded.Waves, stringResource(R.string.wave_back_to_mine), active = false, height = height, fontSize = fontSize, onClick = onBackToMyWave)
                WavePill(Icons.Rounded.Tune, stringResource(R.string.wave_tune_short), active = !tuning.isDefault, height = height, fontSize = fontSize, onClick = onTune,
                    description = stringResource(R.string.wave_tune_title))
            } else {
                val summary = waveTuningSummary(tuning)
                WavePill(
                    icon = Icons.Rounded.Tune,
                    text = summary ?: stringResource(if (compact) R.string.wave_tune_short else R.string.wave_tune_title),
                    active = summary != null,
                    height = height,
                    fontSize = fontSize,
                    onClick = onTune,
                    description = summary?.let { stringResource(R.string.wave_tune_cd, it) } ?: stringResource(R.string.wave_tune_title),
                    modifier = Modifier.weight(1f, fill = false)
                )
            }
            if (!tuning.isDefault && onReset != null) {
                GlassCircleButton(
                    onClick = onReset,
                    contentDescription = stringResource(R.string.wave_tune_reset),
                    size = height
                ) {
                    Icon(Icons.Rounded.RestartAlt, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(height * 0.52f))
                }
            }
        }
    }
}

@Composable
fun WavePill(
    icon: ImageVector,
    text: String,
    active: Boolean,
    height: Dp,
    fontSize: TextUnit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    description: String? = null,
    /** False on a crowded row: the word alone, so every pill says its whole name. */
    showIcon: Boolean = true,
    enabled: Boolean = true
) {
    val palette = HiFi.palette
    val shape = RoundedCornerShape(height / 2)
    val contentColor = if (active) {
        if (palette.isDark) Color.White else palette.ground
    } else {
        palette.textPrimary
    }
    Row(
        modifier
            .heightIn(min = height)
            .graphicsLayer { alpha = if (enabled) 1f else 0.4f }
            .clip(shape)
            .then(
                if (active) {
                    if (palette.isDark) {
                        Modifier.background(Brush.radialGradient(listOf(Color(0xFF2F333E), Color(0xFF16181E)))).border(1.dp, Color(0x8CC9CED8), shape)
                    } else {
                        Modifier.background(palette.textPrimary.copy(alpha = 0.90f)).border(1.dp, palette.textPrimary, shape)
                    }
                } else {
                    Modifier.background(palette.pillFill).border(1.dp, palette.glassBorder, shape)
                }
            )
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = description, onClick = onClick)
            .padding(start = if (showIcon) height * 0.3f else height * 0.42f, end = height * 0.42f),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (showIcon) {
            Icon(icon, contentDescription = null, tint = contentColor, modifier = Modifier.size(height * 0.5f))
            Spacer(Modifier.width(height * 0.2f))
        }
        BasicText(
            text,
            style = TextStyle(color = contentColor, fontSize = fontSize, fontWeight = FontWeight.Bold),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            autoSize = TextAutoSize.StepBased(minFontSize = fontSize * 0.8f, maxFontSize = fontSize, stepSize = 0.5.sp),
            modifier = Modifier.weight(1f, fill = false)
        )
    }
}

private data class TuneGroupSpec(
    val title: String,
    val options: List<String>,
    val selected: Int,
    val allowStrip: Boolean,
    val onSelect: (Int) -> Unit
)

/** Four choices, each a row/flow of options: [segments] lays short rows as one strip (side panels, the car); style always wraps in FlowRow. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WaveTuneChoices(
    tuning: WaveTuning,
    onChange: (WaveTuning) -> Unit,
    segments: Boolean,
    optionHeight: Dp = 44.dp,
    fontSize: TextUnit = 15.sp,
    captionSize: TextUnit = 12.sp,
    gap: Dp = 18.dp,
    onShake: () -> Unit = {},
    refreshing: Boolean = false,
    preview: List<TrackDetailsDto> = emptyList(),
    waveActive: Boolean = true
) {
    WaveRefreshActions(tuning, onChange, onShake, refreshing, preview, waveActive, optionHeight, fontSize, gap)
    if (tuning.favoriteArtistsOnly) return
    val groups = listOf(
        TuneGroupSpec(
            title = stringResource(R.string.wave_group_diversity),
            options = WaveTuneOptions.diversities.map { it.label() },
            selected = WaveTuneOptions.diversities.indexOf(tuning.diversity),
            allowStrip = true,
            onSelect = { i ->
                val clicked = WaveTuneOptions.diversities[i]
                onChange(tuning.copy(diversity = toggleWaveField(tuning.diversity, clicked, WaveDiversity.ANY)))
            }
        ),
        TuneGroupSpec(
            title = stringResource(R.string.wave_group_mood),
            options = WaveTuneOptions.moods.map { it.label() },
            selected = WaveTuneOptions.moods.indexOf(tuning.mood),
            allowStrip = true,
            onSelect = { i ->
                val clicked = WaveTuneOptions.moods[i]
                onChange(tuning.copy(mood = toggleWaveField(tuning.mood, clicked, WaveMood.ANY)))
            }
        ),
        TuneGroupSpec(
            title = stringResource(R.string.wave_group_language),
            options = WaveTuneOptions.languages.map { it.label() },
            selected = WaveTuneOptions.languages.indexOf(tuning.language),
            allowStrip = true,
            onSelect = { i ->
                val clicked = WaveTuneOptions.languages[i]
                onChange(tuning.copy(language = toggleWaveField(tuning.language, clicked, WaveLanguage.ANY)))
            }
        ),
        TuneGroupSpec(
            title = stringResource(R.string.wave_group_style),
            options = WaveTuneOptions.styles.map { it.label() },
            selected = WaveTuneOptions.styles.indexOf(tuning.style),
            allowStrip = false,
            onSelect = { i ->
                val clicked = WaveTuneOptions.styles[i]
                onChange(tuning.copy(style = toggleWaveField(tuning.style, clicked, WaveStyle.ANY)))
            }
        )
    )
    groups.forEach { group ->
        val selected = group.selected
        val select = group.onSelect
        val options = group.options
        val chipHeight = if (group.allowStrip) optionHeight else optionHeight.coerceAtMost(38.dp)
        Text(group.title.uppercase(), style = HiFiType.SectionCaps.copy(fontSize = captionSize), modifier = Modifier.padding(top = gap, bottom = 10.dp))
        val measurer = rememberTextMeasurer()
        val density = LocalDensity.current
        val words = remember(options, fontSize, density) {
            options.map { option ->
                val text = measurer.measure(option, TextStyle(fontSize = fontSize, fontWeight = FontWeight.ExtraBold), maxLines = 1).size.width
                with(density) { text.toDp() + TUNE_OPTION_PADDING * 2 }
            }
        }
        val tick = with(density) { fontSize.toDp() } + 2.dp + 4.dp
        val needed = words.mapIndexed { i, w -> if (i == selected) w + tick else w }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val fitsStrip = needed.fold(8.dp) { sum, w -> sum + w + 2.dp } <= maxWidth
            if (segments && group.allowStrip && fitsStrip) {
                TuneStrip(options, selected, select, optionHeight, fontSize, group.title, needed)
            } else {
                FlowRow(
                    Modifier.fillMaxWidth().selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    options.forEachIndexed { index, option -> TuneChip(option, index == selected, chipHeight, fontSize) { select(index) } }
                }
            }
        }
    }
}

@Composable
private fun WaveRefreshActions(
    tuning: WaveTuning,
    onChange: (WaveTuning) -> Unit,
    onShake: () -> Unit,
    refreshing: Boolean,
    preview: List<TrackDetailsDto>,
    waveActive: Boolean,
    height: Dp,
    fontSize: TextUnit,
    gap: Dp
) {
    val palette = HiFi.palette
    val favorites = tuning.favoriteArtistsOnly
    val toggle: (Boolean) -> Unit = { onChange(tuning.copy(favoriteArtistsOnly = it)) }
    Spacer(Modifier.height(gap))
    MetalPillButton(
        text = stringResource(if (refreshing) R.string.wave_shake_pending else R.string.wave_shake_action),
        onClick = onShake, icon = Icons.Rounded.Waves, height = height, enabled = !refreshing,
        modifier = Modifier.fillMaxWidth().testTag("wave_shake")
    )
    Text(
        stringResource(when {
            !waveActive -> R.string.wave_shake_inactive_hint
            favorites -> R.string.wave_favorite_artists_hint
            else -> R.string.wave_shake_hint
        }),
        color = palette.textSecondary, fontSize = 13.sp, lineHeight = 17.sp,
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(vertical = gap)
    )
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
            .background(palette.glassBorder).clickable { toggle(!favorites) }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(stringResource(R.string.wave_favorite_artists_only), color = palette.textPrimary, fontSize = fontSize, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.wave_favorite_artists_note), color = palette.textSecondary, fontSize = 13.sp)
        }
        HiFiSwitch(favorites, toggle, Modifier.testTag("wave_favorites"))
    }
    if (favorites) {
        Text(stringResource(R.string.wave_next_songs).uppercase(), style = HiFiType.SectionCaps, modifier = Modifier.padding(vertical = gap))
        if (!refreshing) preview.take(3).forEach { track ->
            Column(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                Text(track.title.orEmpty(), color = palette.textPrimary, fontWeight = FontWeight.Bold, fontSize = fontSize, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(track.artists.mapNotNull { it.name }.joinToString(", "), color = palette.textSecondary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Text(
            stringResource(R.string.wave_favorite_artists_back), color = palette.textSecondary, fontSize = 13.sp,
            modifier = Modifier.padding(top = gap)
        )
    }
}

@Composable
private fun TuneChip(text: String, selected: Boolean, height: Dp, fontSize: TextUnit, onClick: () -> Unit) {
    val palette = HiFi.palette
    val shape = RoundedCornerShape(height / 2)
    val pickedBrush = remember(palette) {
        if (palette.isDark) Brush.verticalGradient(listOf(palette.onMetal, palette.steelEdge))
        else Brush.verticalGradient(listOf(Color(0xFF1D2230), Color(0xFF11141C)))
    }
    val pickedBorder = if (palette.isDark) palette.onMetal else palette.accent
    Box(
        Modifier
            .heightIn(min = height)
            .clip(shape)
            .then(
                if (selected) Modifier.background(pickedBrush).border(1.dp, pickedBorder, shape)
                else Modifier.background(palette.pillFill).border(1.dp, palette.glassBorder, shape)
            )
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = height * 0.38f),
        contentAlignment = Alignment.Center
    ) {
        TuneLabel(text, selected, fontSize, palette.textPrimary.copy(alpha = 0.86f))
    }
}

/** One strip; each option takes room by the width of its word (bold and ticked, as when picked): none is cut. */
@Composable
private fun TuneStrip(options: List<String>, selected: Int, onSelect: (Int) -> Unit, height: Dp, fontSize: TextUnit, label: String, widths: List<Dp>) {
    val palette = HiFi.palette
    val inner = height - 8.dp
    val troughFill = if (palette.isDark) Color.Black.copy(alpha = 0.42f) else palette.hairline.copy(alpha = 0.14f)
    val pickedBrush = remember(palette) {
        if (palette.isDark) Brush.verticalGradient(listOf(palette.onMetal, palette.steelEdge))
        else Brush.verticalGradient(listOf(Color(0xFF1D2230), Color(0xFF11141C)))
    }
    val pickedBorder = if (palette.isDark) palette.onMetal else palette.accent
    Row(
        Modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(height / 2))
            .background(troughFill)
            .border(1.dp, palette.glassBorder, RoundedCornerShape(height / 2))
            .padding(4.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        options.forEachIndexed { index, option ->
            val on = index == selected
            val shape = RoundedCornerShape(inner / 2)
            Box(
                Modifier
                    // Room for the tick, so a picked word is not cut
                    .weight(widths.getOrElse(index) { option.length.dp }.value)
                    .fillMaxHeight()
                    .clip(shape)
                    .then(if (on) Modifier.background(pickedBrush).border(1.dp, pickedBorder, shape) else Modifier)
                    .selectable(selected = on, role = Role.RadioButton) { onSelect(index) },
                contentAlignment = Alignment.Center
            ) {
                TuneLabel(option, on, fontSize, palette.textPrimary.copy(alpha = 0.78f))
            }
        }
    }
}

@Composable
private fun TuneLabel(text: String, picked: Boolean, fontSize: TextUnit, color: Color) {
    val pickedTextColor = if (HiFi.palette.isDark) Color(0xFF0B0D12) else Color.White
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (picked) {
            val tick = with(LocalDensity.current) { fontSize.toDp() }
            Icon(Icons.Rounded.Check, contentDescription = null, tint = pickedTextColor, modifier = Modifier.size(tick + 2.dp))
            Spacer(Modifier.width(4.dp))
        }
        Text(
            text,
            color = if (picked) pickedTextColor else color,
            fontSize = fontSize,
            fontWeight = if (picked) FontWeight.ExtraBold else FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** Room around a word of an option, each side: the words of a strip fit whole with it. */
private val TUNE_OPTION_PADDING = 8.dp

/** The side panel's width on a screen [screenWidth] wide: 45% of it, at least 360 and at most 520 dp. Pure; unit-tested. */
fun sidePanelWidth(screenWidth: Dp): Dp = (screenWidth * 0.45f).coerceIn(360.dp, 520.dp).coerceAtMost(screenWidth)

/**
 * "Настроить волну": a sheet from the bottom on a phone; on a side (head unit, phone on its side) a panel
 * on the right, so the wave stays in view.
 */
@Composable
fun WaveTuneSheet(
    tuning: WaveTuning,
    onChange: (WaveTuning) -> Unit,
    onDismiss: () -> Unit,
    onShake: () -> Unit = {},
    refreshing: Boolean = false,
    preview: List<TrackDetailsDto> = emptyList(),
    waveActive: Boolean = true
) {
    val visible = remember { MutableTransitionState(false).apply { targetState = true } }
    LaunchedEffect(visible.currentState, visible.targetState) {
        if (!visible.targetState && visible.isIdle) onDismiss()
    }
    val close = { visible.targetState = false }
    AppDialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize()) {
            AnimatedVisibility(visibleState = visible, enter = HiFiMotion.scrimEnter(), exit = HiFiMotion.scrimExit()) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.55f))
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = close)
                )
            }
            BoxWithConstraints(
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing),
                contentAlignment = Alignment.Center
            ) {
                val veryNarrow = maxWidth < 380.dp
                val narrow = maxWidth < 440.dp
                val heightFraction = when {
                    veryNarrow -> 0.95f
                    maxWidth >= 600.dp && maxHeight > maxWidth -> 0.68f
                    else -> 0.88f
                }
                val maxSafeHeight = (maxHeight * heightFraction).coerceAtLeast(200.dp)
                AnimatedVisibility(
                    visibleState = visible,
                    enter = HiFiMotion.windowEnter(),
                    exit = HiFiMotion.windowExit(),
                    modifier = Modifier.padding(horizontal = if (veryNarrow) 4.dp else if (narrow) 10.dp else 16.dp, vertical = if (veryNarrow) 8.dp else 14.dp)
                ) {
                    val palette = HiFi.palette
                    val shape = RoundedCornerShape(28.dp)
                    Column(
                        Modifier
                            .testTag("wave_tune_window")
                            .then(
                                if (veryNarrow) Modifier.fillMaxWidth()
                                else Modifier.widthIn(max = 540.dp).fillMaxWidth(if (narrow) 0.96f else 0.92f)
                            )
                            .wrapContentHeight()
                            .heightIn(max = maxSafeHeight)
                            .animateContentSize(HiFiMotion.windowSize())
                            .clip(shape)
                            .background(palette.sheetFill)
                            .border(1.dp, palette.glassBorder, shape)
                            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }
                            .padding(start = 20.dp, end = 16.dp, top = 18.dp, bottom = 18.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            BasicText(
                                text = stringResource(R.string.wave_tune_title),
                                style = HiFiType.LargeTitle.copy(fontSize = 24.sp, lineHeight = 30.sp, color = palette.textPrimary),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                autoSize = TextAutoSize.StepBased(minFontSize = 17.sp, maxFontSize = 24.sp, stepSize = 1.sp),
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(8.dp))
                            val reset = { onChange(if (tuning.favoriteArtistsOnly) tuning.copy(favoriteArtistsOnly = false) else WaveTuning()) }
                            if (narrow) {
                                GlassCircleButton(onClick = reset, contentDescription = stringResource(R.string.wave_tune_reset)) {
                                    Icon(Icons.Rounded.RestartAlt, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(18.dp))
                                }
                            } else {
                                WavePill(Icons.Rounded.RestartAlt, stringResource(R.string.wave_tune_reset), active = false, height = 36.dp, fontSize = 14.sp, onClick = reset)
                            }
                            Spacer(Modifier.width(8.dp))
                            GlassCircleButton(onClick = close, contentDescription = stringResource(R.string.cd_zakryt)) {
                                Icon(Icons.Rounded.Close, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(18.dp))
                            }
                        }
                        // Only the choices scroll. Keep reset and close reachable at every scale.
                        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                            WaveTuneChoices(
                                tuning, onChange, segments = false, optionHeight = 44.dp, fontSize = 15.sp, gap = 12.dp,
                                onShake = onShake, refreshing = refreshing, preview = preview, waveActive = waveActive
                            )
                            if (!tuning.favoriteArtistsOnly) Text(
                                stringResource(R.string.wave_tune_note),
                                color = palette.textTertiary,
                                fontSize = 13.sp,
                                lineHeight = 18.sp,
                                modifier = Modifier.padding(top = 12.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
