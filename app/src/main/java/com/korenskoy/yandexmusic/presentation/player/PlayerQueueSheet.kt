package com.korenskoy.yandexmusic.presentation.player

import androidx.compose.ui.focus.focusProperties
import com.korenskoy.yandexmusic.presentation.hifi.remoteLayer
import com.korenskoy.yandexmusic.presentation.hifi.showsExplicit
import com.korenskoy.yandexmusic.presentation.hifi.TrackTitleLine
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import com.korenskoy.yandexmusic.utils.cover
import com.korenskoy.yandexmusic.utils.CoverSize
import androidx.compose.runtime.getValue
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material.icons.filled.Close
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.korenskoy.yandexmusic.presentation.hifi.hifiAnodized
import com.korenskoy.yandexmusic.presentation.hifi.hifiGlass
import androidx.compose.foundation.layout.fillMaxSize
import com.korenskoy.yandexmusic.presentation.hifi.hifiPress
import com.korenskoy.yandexmusic.presentation.hifi.reorderHandle
import com.korenskoy.yandexmusic.presentation.hifi.reorderItem
import com.korenskoy.yandexmusic.presentation.hifi.rememberReorderState
import com.korenskoy.yandexmusic.presentation.hifi.rememberPredictiveBack
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.presentation.hifi.GlassCircleButton
import com.korenskoy.yandexmusic.presentation.hifi.HiFiMotion
import com.korenskoy.yandexmusic.presentation.hifi.LocalHiFiLite
import com.korenskoy.yandexmusic.presentation.player.components.AudioVisualizer

// --- Queue sheet ------------------------------------------------------------------------------------

/** The queue as a dark sheet from the bottom: "Сейчас играет" on anodized metal, then what follows. */
@Composable
internal fun QueueSheet(
    visible: Boolean,
    split: QueueSplit,
    isPlaying: Boolean,
    sourceLabel: String,
    isFetchingMore: Boolean,
    fullHeight: Boolean,
    onDismiss: () -> Unit,
    onTrackSelect: (String) -> Unit,
    onRemove: (String) -> Unit,
    onMove: (String, String) -> Unit,
    onLoadMore: () -> Unit
) {
    // Back closes the sheet first; the predictive gesture lowers it under the finger
    val back = rememberPredictiveBack(enabled = visible, onBack = onDismiss)
    val scrimColor = HiFi.palette.scrim
    AnimatedVisibility(visible = visible, enter = HiFiMotion.scrimEnter(), exit = HiFiMotion.scrimExit()) {
        Box(
            Modifier
                .fillMaxSize()
                .background(scrimColor)
                .focusProperties { canFocus = false }
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss)
        )
    }
    AnimatedVisibility(
        visible = visible,
        enter = HiFiMotion.windowEnter(),
        exit = HiFiMotion.windowExit(),
        modifier = Modifier.fillMaxSize().remoteLayer(visible)
    ) {
        val maxHeightFraction = if (fullHeight) 0.92f else 0.86f
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
            contentAlignment = Alignment.Center
        ) {
            val veryNarrow = maxWidth < 380.dp
            val narrow = maxWidth < 440.dp
            val maxSafeHeight = (maxHeight * maxHeightFraction).coerceAtLeast(220.dp)
            QueueSheetContent(
                split = split,
                isPlaying = isPlaying,
                sourceLabel = sourceLabel,
                isFetchingMore = isFetchingMore,
                onDismiss = onDismiss,
                onTrackSelect = onTrackSelect,
                onRemove = onRemove,
                onMove = onMove,
                onLoadMore = onLoadMore,
                modifier = Modifier
                    .padding(horizontal = if (veryNarrow) 4.dp else if (narrow) 10.dp else 16.dp, vertical = if (veryNarrow) 8.dp else 14.dp)
                    .testTag("queue_window")
                    .graphicsLayer { translationY = back.value * 160.dp.toPx() }
                    .then(
                        if (veryNarrow) Modifier.fillMaxWidth()
                        else Modifier.widthIn(max = 560.dp).fillMaxWidth(if (narrow) 0.96f else 0.92f)
                    )
                    .wrapContentHeight()
                    .heightIn(max = maxSafeHeight)
                    .animateContentSize(HiFiMotion.windowSize())
            )
        }
    }
}

@Composable
private fun QueueSheetContent(
    split: QueueSplit,
    isPlaying: Boolean,
    sourceLabel: String,
    isFetchingMore: Boolean,
    onDismiss: () -> Unit,
    onTrackSelect: (String) -> Unit,
    onRemove: (String) -> Unit,
    onMove: (String, String) -> Unit,
    onLoadMore: () -> Unit,
    modifier: Modifier
) {
    val listState = rememberLazyListState()
    val reorder = rememberReorderState(listState)
    val keyToId = remember(split.next) {
        buildMap(split.next.size) {
            split.next.forEachIndexed { idx, t -> put("q_${idx}_${t.idString}", t.idString) }
        }
    }
    val nextKeys = keyToId.keys
    val fetching by rememberUpdatedState(isFetchingMore)
    val loadMore by rememberUpdatedState(onLoadMore)
    // Prefetch as soon as the list is within 12 rows of its end
    LaunchedEffect(listState) {
        snapshotFlow {
            val info = listState.layoutInfo
            (info.visibleItemsInfo.lastOrNull()?.index ?: 0) to info.totalItemsCount
        }.collect { (lastVisible, total) ->
            if (total > 0 && lastVisible >= total - 12 && !fetching) loadMore()
        }
    }

    val total = split.next.size + if (split.current != null) 1 else 0
    val subtitle = listOfNotNull(
        sourceLabel.takeIf { it.isNotEmpty() },
        com.korenskoy.yandexmusic.utils.russianQuantityString(total, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many)
    ).joinToString(" · ")

    val palette = HiFi.palette
    val shape = RoundedCornerShape(28.dp)
    Column(
        modifier
            .clip(shape)
            .background(palette.sheetFill)
            .border(1.dp, palette.glassBorder, shape)
            // Swallow taps so they do not reach the scrim behind the sheet
            .pointerInput(Unit) { detectTapGestures { } }
    ) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 16.dp, top = 16.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            val compact = com.korenskoy.yandexmusic.utils.currentWindowSizeDp().heightDp < 440
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.player_queue_title),
                    color = palette.textPrimary,
                    fontSize = if (compact) 20.sp else 26.sp,
                    lineHeight = if (compact) 26.sp else 32.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = (-0.02).em
                )
                Text(subtitle, color = palette.textSecondary, fontSize = 14.sp, lineHeight = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            GlassCircleButton(onClick = onDismiss, contentDescription = stringResource(R.string.cd_zakryt), size = 44.dp) {
                Icon(Icons.Default.Close, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(18.dp))
            }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            contentPadding = PaddingValues(bottom = 12.dp)
        ) {
            split.current?.let { now ->
                item(key = "now_caption") { QueueCaption(stringResource(R.string.full_player_seychas_igraet), top = 12.dp) }
                item(key = "now_row") { NowPlayingRow(now, isPlaying) }
            }
            if (split.next.isNotEmpty()) {
                item(key = "next_caption") { QueueCaption(stringResource(R.string.full_player_dalee), top = 18.dp) }
            }
            itemsIndexed(split.next, key = { index, t -> "q_${index}_${t.idString}" }) { index, item ->
                val id = item.idString
                val rowKey = "q_${index}_$id"
                val dragged = reorder.draggedKey == rowKey
                QueueRow(
                    item = item,
                    modifier = Modifier
                        // Neighbours glide into their new places; the dragged row follows the finger instead
                        .animateItem(placementSpec = if (dragged) null else HiFiMotion.spring())
                        .reorderItem(reorder, rowKey)
                        .reorderHandle(reorder, rowKey, canMoveTo = { it in nextKeys }, afterLongPress = true) { from, to ->
                            val fromId = keyToId[from as? String] ?: return@reorderHandle
                            val toId = keyToId[to as? String] ?: return@reorderHandle
                            if (fromId != toId) onMove(fromId, toId)
                        },
                    moveUp = split.next.getOrNull(index - 1)?.let { prev -> { onMove(id, prev.idString) } },
                    moveDown = split.next.getOrNull(index + 1)?.let { nxt -> { onMove(id, nxt.idString) } },
                    onClick = {
                        onTrackSelect(id)
                        onDismiss()
                    },
                    onRemove = { onRemove(id) }
                )
            }
            if (isFetchingMore) {
                items(2, key = { "skeleton_$it" }) { QueueSkeletonRow() }
            }
        }
    }
}

@Composable
private fun QueueCaption(text: String, top: Dp) {
    Text(
        text = text.uppercase(),
        color = HiFi.palette.textSecondary,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.ExtraBold,
        letterSpacing = 0.10.em,
        modifier = Modifier.padding(start = 22.dp, end = 22.dp, top = top, bottom = 8.dp)
    )
}

@Composable
private fun QueueCover(track: TrackDetailsDto) {
    val context = LocalContext.current
    val palette = HiFi.palette
    AsyncImage(
        model = ImageRequest.Builder(context).cover(track.coverUri, CoverSize.Small).build(),
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier
            .size(46.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(palette.placeholder)
            .border(1.dp, palette.glassBorder, RoundedCornerShape(10.dp))
    )
}

@Composable
private fun QueueTexts(track: TrackDetailsDto, bold: Boolean, modifier: Modifier) {
    Column(modifier) {
        TrackTitleLine(
            title = track.title ?: stringResource(R.string.bez_nazvaniya),
            explicit = track.showsExplicit,
            fontSize = 15.sp,
            lineHeight = 20.sp,
            fontWeight = if (bold) FontWeight.Bold else FontWeight.SemiBold
        )
        Text(
            track.artists.joinToString(", ") { it.name ?: "" },
            color = HiFi.palette.textSecondary,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun NowPlayingRow(track: TrackDetailsDto, isPlaying: Boolean) {
    Row(
        Modifier
            .padding(horizontal = 12.dp)
            .fillMaxWidth()
            .height(66.dp)
            .hifiAnodized(RoundedCornerShape(18.dp))
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        QueueCover(track)
        QueueTexts(track, bold = true, modifier = Modifier.weight(1f))
        AudioVisualizer(isPlaying = isPlaying, isCompact = true, modifier = Modifier.padding(end = 8.dp))
    }
}

@Composable
private fun QueueRow(
    item: TrackDetailsDto,
    modifier: Modifier,
    moveUp: (() -> Unit)?,
    moveDown: (() -> Unit)?,
    onClick: () -> Unit,
    onRemove: () -> Unit
) {
    // Swipe left to remove: a red "Убрать" plate shows under the row
    val swipe = rememberSwipeToDismissBoxState()
    val remove by rememberUpdatedState(onRemove)
    LaunchedEffect(swipe.currentValue, item.idString) {
        if (swipe.currentValue == SwipeToDismissBoxValue.EndToStart) {
            remove()
            kotlinx.coroutines.delay(250L)
            if (swipe.currentValue != SwipeToDismissBoxValue.Settled) {
                swipe.snapTo(SwipeToDismissBoxValue.Settled)
            }
        }
    }
    val upLabel = stringResource(R.string.action_move_up)
    val downLabel = stringResource(R.string.action_move_down)
    val palette = HiFi.palette
    SwipeToDismissBox(
        state = swipe,
        enableDismissFromStartToEnd = false,
        modifier = modifier.padding(start = 12.dp, end = 4.dp),
        backgroundContent = {
            Row(
                Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(14.dp))
                    .background(palette.danger.copy(alpha = 0.22f))
                    .padding(end = 20.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(stringResource(R.string.queue_remove), color = palette.danger, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
        }
    ) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(62.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(palette.sheetFill)
            .hifiPress(onClick, role = null)
            .semantics {
                customActions = listOfNotNull(
                    moveUp?.let { CustomAccessibilityAction(upLabel) { it(); true } },
                    moveDown?.let { CustomAccessibilityAction(downLabel) { it(); true } }
                )
            }
            .padding(start = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        QueueCover(item)
        QueueTexts(item, bold = false, modifier = Modifier.weight(1f))
        val removeDescription = stringResource(R.string.cd_udalit_iz_ocheredi)
        Box(
            Modifier
                .size(44.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onRemove)
                .semantics { contentDescription = removeDescription },
            contentAlignment = Alignment.Center
        ) {
            Box(
                Modifier.size(30.dp).hifiGlass(CircleShape, fill = palette.pillFill, border = palette.glassBorder),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.Close, contentDescription = null, tint = palette.textTertiary, modifier = Modifier.size(14.dp))
            }
        }
    }
    }
}

/** A row-shaped placeholder while more of the queue loads; the shimmer is read in the draw phase. */
@Composable
private fun QueueSkeletonRow() {
    val shimmerColor = HiFi.palette.textPrimary
    val lite = LocalHiFiLite.current
    val pulse: State<Float>? = if (!lite) {
        rememberInfiniteTransition(label = "queue_skeleton").animateFloat(
            initialValue = 0.06f,
            targetValue = 0.14f,
            animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
            label = "queue_skeleton_alpha"
        )
    } else null
    val loading = stringResource(R.string.player_queue_loading)
    Row(
        Modifier
            .padding(start = 22.dp, end = 16.dp)
            .fillMaxWidth()
            .height(62.dp)
            .semantics { contentDescription = loading },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        val block = Modifier.drawBehind {
            drawRoundRect(shimmerColor.copy(alpha = pulse?.value ?: 0.08f), cornerRadius = CornerRadius(size.height / 2f))
        }
        Box(
            Modifier.size(46.dp).drawBehind {
                drawRoundRect(shimmerColor.copy(alpha = pulse?.value ?: 0.08f), cornerRadius = CornerRadius(10.dp.toPx()))
            }
        )
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(width = 150.dp, height = 12.dp).then(block))
            Box(Modifier.size(width = 90.dp, height = 10.dp).then(block))
        }
    }
}
