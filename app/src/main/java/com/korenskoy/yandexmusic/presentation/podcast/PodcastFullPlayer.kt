package com.korenskoy.yandexmusic.presentation.podcast

import com.korenskoy.yandexmusic.data.player.PodcastTransportQueue

import androidx.compose.animation.*
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.korenskoy.yandexmusic.data.podcast.PodcastPublishedDate
import com.korenskoy.yandexmusic.presentation.hifi.*
import com.korenskoy.yandexmusic.presentation.player.*
import java.util.Locale

private enum class Panel { SPEED, QUALITY, CHAPTERS, CAPTIONS }

@Composable
internal fun PodcastFullPlayer(now: PodcastNow, onAction: (PodcastAction) -> Unit, onClose: () -> Unit) {
    val ink = HiFi.palette
    val lite = LocalHiFiLite.current
    var panel by rememberSaveable(now.episode.audioUrl) { mutableStateOf<Panel?>(null) }
    val shown = remember { MutableTransitionState(false).apply { targetState = true } }
    val close = { shown.targetState = false }
    val latestClose by rememberUpdatedState(onClose)
    LaunchedEffect(shown.isIdle, shown.targetState) {
        if (shown.isIdle && !shown.targetState) latestClose()
    }
    val offlineEntry = now.entry?.takeIf { now.download?.ready == true && !now.offline }
    val actionableStatus = now.canRetry || (now.recovering && offlineEntry != null)
    val source = now.feedTitle.ifBlank { "Подкасты" }
    val currentChapter = now.chapters.lastOrNull { it.startMs <= now.positionMs }
    val uriHandler = LocalUriHandler.current

    AppDialog(onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        AnimatedVisibility(visibleState = shown,
            enter = if (lite) EnterTransition.None else fadeIn(HiFiMotion.large()) + slideInVertically(HiFiMotion.large()) { it / 6 },
            exit = if (lite) ExitTransition.None else fadeOut(HiFiMotion.standard()) + slideOutVertically(HiFiMotion.standard()) { it / 6 }
        ) {
            val hasChapters = now.chapters.isNotEmpty() || now.episode.chaptersUrl != null
            val showInfo = hasChapters || now.episode.publisherPageUrl != null
            val hasCaptions = now.episode.transcriptUrl != null || !now.caption.isNullOrBlank()
            val previous: (() -> Unit)? = if (now.hasPrevious) {{ onAction(PodcastAction.Previous) }} else null
            val next: (() -> Unit)? = if (now.hasNext) {{ onAction(PodcastAction.Next) }} else null
            val header = @Composable {
                PlayerHeaderFrame(sourceLabel = source, onCollapse = close) {
                    if (hasCaptions) GlassCircleButton({ panel = Panel.CAPTIONS }, "Субтитры", size = 44.dp) {
                        Icon(Icons.Rounded.ClosedCaption, null, tint = ink.textPrimary)
                    }
                    if (showInfo) GlassCircleButton({ panel = Panel.CHAPTERS }, "Темы выпуска", size = 44.dp) {
                        Icon(Icons.AutoMirrored.Rounded.FormatListBulleted, null, tint = ink.textPrimary)
                    }
                }
            }
            val cover = @Composable { mod: Modifier ->
                PlayerArtwork(mod, now.playing && now.playerStatus == null, previous, next) { breath ->
                    Box(Modifier.fillMaxSize().hifiSoftShadow(CoverShape, 30.dp).clip(CoverShape)
                        .border(1.dp, ink.glassBorder, CoverShape).testTag("podcast-episode-cover")) {
                        AnimatedContent(
                            targetState = Triple(now.artworkUrl, source, now.seriesArtworkUrl),
                            transitionSpec = { trackChange(1, lite) },
                            label = "episode_cover"
                        ) { (art, title, fallback) ->
                            PodcastCover(art, title, Modifier.fillMaxSize().graphicsLayer {
                                val scale = breath?.value ?: 1f
                                scaleX = scale
                                scaleY = scale
                            }, fallbackArtworkUrl = fallback)
                        }
                        // Transient buffering must not insert/remove rows in StandingPlayerColumn:
                        // its artwork is weighted and would jump on every seek.
                        if (!actionableStatus) now.playerStatus?.let { status ->
                            Text(status, Modifier.align(Alignment.BottomCenter).padding(10.dp)
                                .background(ink.ground.copy(alpha = .85f), RoundedCornerShape(12.dp))
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                                color = ink.textPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 13.sp)
                        }
                    }
                }
            }
            val details = @Composable { compact: Boolean ->
                AnimatedContent(now.episode, transitionSpec = { trackChange(1, lite) }, label = "episode_title") { ep ->
                    Column(Modifier.fillMaxWidth()) {
                        Text(ep.title, color = ink.textPrimary, fontSize = if (compact) 22.sp else 26.sp,
                            lineHeight = if (compact) 26.sp else 32.sp, fontWeight = FontWeight.ExtraBold,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        val byline = listOfNotNull(source, PodcastPublishedDate.label(ep.publishedDate)).joinToString(" · ")
                        Text(byline, color = ink.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            fontSize = if (compact) 15.sp else 17.sp)
                    }
                }
                Spacer(Modifier.height(if(compact) 4.dp else 10.dp))
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Box(Modifier.align(Alignment.CenterVertically)) {
                        QualityChip(false, { panel = Panel.QUALITY }, overrideText = now.quality ?: "Качество",
                            modifier = Modifier.semantics {
                                contentDescription = "Качество звука"
                                now.quality?.let { stateDescription = it }
                            })
                    }
                    QualityChip(false, { panel = Panel.SPEED }, overrideText = podcastSpeedLabel(now.speed),
                        modifier = Modifier.align(Alignment.CenterVertically).semantics { contentDescription = "Скорость воспроизведения" })
                    if (previous != null) GlassCircleButton(previous, "Предыдущий выпуск", size = 40.dp) {
                        Icon(Icons.Rounded.SkipPrevious, null, tint = ink.textPrimary)
                    }
                    if (next != null) GlassCircleButton(next, "Следующий выпуск", size = 40.dp) {
                        Icon(Icons.Rounded.SkipNext, null, tint = ink.textPrimary)
                    }
                }
                (downloadCaption(now.download, now.sizeBytes) ?: "Офлайн · скачано".takeIf { now.offline })?.let {
                    Text(it, color = ink.textSecondary, fontSize = 13.sp)
                }
                now.favoriteError?.let { status ->
                    Text(status, color = ink.danger, fontSize = 13.sp)
                    TextButton(onClick = { onAction(PodcastAction.ClearFavoriteError) }) { Text("Понятно") }
                }
                now.downloadError?.let { status ->
                    PodcastDownloadIssueRow(status, now.entry.takeIf { now.download == null }, onAction, showEpisodeTitle = false)
                }
                now.playerStatus?.takeIf { actionableStatus }?.let { status ->
                    Text(status, Modifier.padding(top=4.dp), maxLines=2, overflow=TextOverflow.Ellipsis,
                        color = if(now.canRetry) ink.danger else ink.textSecondary, fontSize=13.sp,lineHeight=16.sp)
                    if (offlineEntry != null) {
                        TextButton(onClick = { onAction(PodcastAction.Resume(offlineEntry)) }) { Text("Слушать офлайн") }
                    } else if (now.canRetry) {
                        TextButton(onClick = { onAction(PodcastAction.Toggle) }) { Text("Повторить воспроизведение") }
                    }
                }
                Spacer(Modifier.height(if(compact) 4.dp else 12.dp))
                if(now.durationMs > 0) PlayerTimeline({now.positionMs},now.durationMs,now.playing,{onAction(PodcastAction.Seek(it))})
                else {
                    Text("Прошло ${podcastTime(now.positionMs)} · длительность пока неизвестна",color=ink.textSecondary,fontSize=13.sp)
                }
                Spacer(Modifier.height(if(compact) 6.dp else 14.dp))
                PodcastTransport(now,compact,onAction)
            }
            val footer = @Composable {
                if (showInfo) {
                    Spacer(Modifier.height(20.dp))
                    Row(Modifier.fillMaxWidth().height(64.dp).hifiGlass(RoundedCornerShape(20.dp))
                        .clickable(role=Role.Button) { panel = Panel.CHAPTERS }.padding(horizontal=16.dp),
                        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                        Icon(Icons.AutoMirrored.Rounded.Segment,null,tint=ink.textSecondary)
                        Column(Modifier.weight(1f)) {
                            Text(if(currentChapter==null) "О выпуске" else "Сейчас в выпуске",color=ink.textSecondary,fontSize=12.sp,fontWeight=FontWeight.Bold)
                            Text(currentChapter?.title ?: if (hasChapters) "Главы и таймкоды" else "Страница выпуска",color=ink.textPrimary,fontSize=16.sp,fontWeight=FontWeight.SemiBold,maxLines=1,overflow=TextOverflow.Ellipsis)
                        }
                        Icon(Icons.Rounded.ExpandMore,null,tint=ink.textSecondary)
                    }
                }
            }
            PlayerSurface(
                coverUrl = now.artworkUrl ?: now.seriesArtworkUrl,
                coverOnRight = true,
                backEnabled = panel == null && shown.targetState,
                pullEnabled = panel == null && shown.targetState,
                onCollapse = close,
                header = header,
                cover = cover,
                details = { compact, _ -> details(compact) },
                footer = footer,
                scrollDetails = true
            )
        }
        panel?.let { open ->
            val dismiss={panel=null}
            HiFiAlertDialog(onDismissRequest=dismiss,title=when(open) {
                Panel.SPEED -> "Скорость воспроизведения"
                Panel.QUALITY -> "Качество звука"
                Panel.CHAPTERS -> "Темы выпуска"
                Panel.CAPTIONS -> "Субтитры"
            }, confirm={HiFiDialogAction("Готово",dismiss)}, content={
                Column(Modifier.fillMaxWidth()) {
                when(open) {
                    Panel.QUALITY -> {
                        val parts = now.quality.orEmpty().split(" · ")
                        val frequency = parts.firstOrNull { it.endsWith("Гц") }
                        val bitrate = parts.firstOrNull { "бит/с" in it }
                        val codec = parts.firstOrNull { it.isNotBlank() && it != frequency && it != bitrate }
                        Text("Кодек: " + (codec ?: "неизвестен"), color=ink.textPrimary)
                        Text("Частота дискретизации: " + (frequency ?: "неизвестна"), color=ink.textPrimary)
                        Text("Битрейт: " + (bitrate ?: "неизвестен"), color=ink.textPrimary)
                        if (bitrate?.startsWith("≈") == true) {
                            Text("Это оценка среднего битрейта по размеру и длительности файла.", color=ink.textSecondary)
                        }
                        Spacer(Modifier.height(8.dp))
                        Text("Качество задаёт издатель подкаста. Для этого потока выбор битрейта недоступен.",color=ink.textSecondary)
                        if (offlineEntry != null) {
                            Spacer(Modifier.height(8.dp))
                            TextButton(onClick = { dismiss(); onAction(PodcastAction.Resume(offlineEntry)) }) {
                                Text("Слушать офлайн")
                            }
                        }
                    }
                    Panel.SPEED -> listOf(.5f,.75f,1f,1.25f,1.5f,1.75f,2f).forEach { speed ->
                        Row(Modifier.fillMaxWidth().clickable(role=Role.RadioButton) {
                            onAction(PodcastAction.Speed(speed));dismiss()
                        }.heightIn(min=44.dp),verticalAlignment=Alignment.CenterVertically) {
                            Text(podcastSpeedLabel(speed),Modifier.weight(1f),color=ink.textPrimary)
                            if(now.speed==speed) Icon(Icons.Rounded.Check,"Выбрано",tint=ink.live)
                        }
                    }
                    Panel.CAPTIONS -> Text(now.caption?.takeIf{it.isNotBlank()} ?: now.captionStatus ?:
                        if(now.episode.transcriptUrl==null) "Издатель не добавил синхронизированные субтитры." else "Сейчас нет текста.",color=ink.textPrimary)
                    Panel.CHAPTERS -> Column {
                        if (now.chapters.isEmpty()) Text(now.chapterStatus ?: "Издатель не добавил главы.", color = ink.textSecondary)
                        else Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                            now.chapters.forEach { chapter ->
                                val canSeek = now.durationMs > 0 && chapter.startMs < now.durationMs
                                Row(Modifier.fillMaxWidth().clickable(enabled = canSeek, role = Role.Button) {
                                    onAction(PodcastAction.Seek(chapter.startMs)); dismiss()
                                }.heightIn(min = 48.dp).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(podcastTime(chapter.startMs), Modifier.padding(end = 12.dp),
                                        color = ink.textSecondary, fontSize = 13.sp)
                                    Text(chapter.title, color = ink.textPrimary,
                                        fontWeight = if (currentChapter?.startMs == chapter.startMs) FontWeight.Bold else FontWeight.Normal)
                                }
                            }
                        }
                        now.episode.publisherPageUrl?.let { source ->
                            TextButton(onClick = { runCatching { uriHandler.openUri(source) } }) { Text("Страница выпуска у издателя") }
                        }
                    }
                }
                }
            })
        }
    }
}

@Composable
private fun PodcastTransport(now:PodcastNow, compact:Boolean, action:(PodcastAction)->Unit) {
    val episode = now.entry
    val seekable = now.durationMs > 0L && !now.canRetry
    TransportRow(
        compact, now.playing, { action(PodcastAction.Toggle) }, if (now.playing) "Пауза" else "Воспроизвести",
        before = { scale ->
            if (episode != null) PodcastDownloadControl(episode, now.download, action, size = 52.dp * scale,
                expectedBytes = now.sizeBytes ?: episode.episode.enclosureBytes, isSizeLoading = now.sizeLoading)
            else Spacer(Modifier.size(52.dp * scale))
            if (seekable) {
                HiFiKnob({ action(PodcastAction.Seek((now.positionMs - PodcastTransportQueue.BACK_MS).coerceAtLeast(0))) },
                    "Назад на 15 секунд", 68.dp * scale) { JumpGlyph("15", false) }
            } else Spacer(Modifier.size(68.dp * scale))
        },
        after = { scale ->
            if (seekable) {
                HiFiKnob({ action(PodcastAction.Seek((now.positionMs + PodcastTransportQueue.FORWARD_MS).coerceAtMost(now.durationMs))) },
                    "Вперёд на 30 секунд", 68.dp * scale) { JumpGlyph("30", true) }
            } else Spacer(Modifier.size(68.dp * scale))
            if (episode != null) {
                PodcastFavoriteButton(now.favorite, { action(PodcastAction.ToggleFavorite(episode)) }, 52.dp * scale)
            } else Spacer(Modifier.size(52.dp * scale))
        }
    )
}

@Composable
internal fun PodcastFavoriteButton(favorite: Boolean, onToggle: () -> Unit, size: androidx.compose.ui.unit.Dp = 52.dp) {
    LikeHeartButton(
        isLiked = favorite, onToggleLike = onToggle, size = size,
        contentDescription = if (favorite) "Убрать выпуск из избранного" else "Добавить выпуск в избранное"
    )
}

@Composable private fun JumpGlyph(seconds:String,forward:Boolean) {
    Box(contentAlignment=Alignment.Center) {
        Icon(if(forward) Icons.AutoMirrored.Rounded.Redo else Icons.AutoMirrored.Rounded.Undo,null,Modifier.size(27.dp).offset(y=(-5).dp),tint=HiFi.palette.onMetal)
        Text(seconds,Modifier.offset(y=9.dp),color=HiFi.palette.onMetal,fontSize=12.sp,lineHeight=14.sp,fontWeight=FontWeight.Bold)
    }
}
private fun podcastSpeedLabel(speed:Float) = speed.toString().removeSuffix(".0").replace('.',',')+"×"
private fun podcastTime(ms:Long):String {
    val sec=ms.coerceAtLeast(0)/1000
    return if(sec>=3600) String.format(Locale.ROOT,"%d:%02d:%02d",sec/3600,sec%3600/60,sec%60)
    else String.format(Locale.ROOT,"%d:%02d",sec/60,sec%60)
}
