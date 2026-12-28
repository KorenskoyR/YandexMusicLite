package com.korenskoy.yandexmusic.presentation.main.components

import com.korenskoy.yandexmusic.presentation.hifi.showsExplicit
import com.korenskoy.yandexmusic.presentation.hifi.ExplicitMark
import com.korenskoy.yandexmusic.presentation.hifi.rememberAiMark
import com.korenskoy.yandexmusic.presentation.hifi.AiChip
import com.korenskoy.yandexmusic.presentation.hifi.HiFiActivityIndicator
import com.korenskoy.yandexmusic.utils.cover
import com.korenskoy.yandexmusic.utils.CoverSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.dto.AlbumKind
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.hifi.HiFiType
import com.korenskoy.yandexmusic.presentation.hifi.LocalHiFiLite
import com.korenskoy.yandexmusic.presentation.hifi.hifiGlass
import com.korenskoy.yandexmusic.presentation.hifi.hifiPress
import kotlin.math.sin

/**
 * A track row of every list: cover, title and artist, the downloaded mark, a glass heart and "⋮".
 * The playing track is marked like in the player's queue — a white bold title and a small equalizer
 * over its cover — not with a colour. A long press opens the track menu.
 */
@Composable
fun TrackItem(
    track: TrackDetailsDto,
    isPlaying: Boolean,
    isLiked: Boolean = false,
    isDownloaded: Boolean = false,
    isDownloading: Boolean = false,
    onClick: () -> Unit,
    onToggleLike: () -> Unit = {},
    onLongClick: () -> Unit = {},
    playedTime: String? = null
) {
    val menu = LocalTrackMenu.current
    val menuPlaylist = LocalTrackMenuPlaylist.current
    val openMenu: (() -> Unit)? = menu?.let { { it.open(track, menuPlaylist) } }
    val context = LocalContext.current
    val palette = HiFi.palette

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .hifiPress(
                onClick = onClick,
                role = null,
                onLongClick = {
                    onLongClick()
                    openMenu?.invoke()
                }
            )
            // The menu button carries its own touch padding
            .padding(start = 16.dp, end = if (openMenu != null) 4.dp else 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(50.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(palette.placeholder),
            contentAlignment = Alignment.Center
        ) {
            AsyncImage(
                // Asked for at the size it is shown: a list never decodes full-size covers
                model = ImageRequest.Builder(context).cover(track.coverUri, CoverSize.Small).build(),
                contentDescription = stringResource(R.string.cd_oblozhka),
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
            if (isPlaying) {
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)), contentAlignment = Alignment.Center) {
                    PlayingBars(size = 18.dp)
                }
            }
        }

        Spacer(modifier = Modifier.width(16.dp))

        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = track.title ?: stringResource(R.string.bez_nazvaniya),
                    style = HiFiType.Body.copy(color = palette.textPrimary, fontSize = HiFiType.RowTitle.fontSize, lineHeight = HiFiType.RowTitle.lineHeight),
                    fontWeight = if (isPlaying) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (track.showsExplicit) {
                    ExplicitMark(HiFiType.RowTitle.fontSize, Modifier.padding(start = 6.dp))
                }
            }
            Spacer(modifier = Modifier.height(2.dp))
            val aiMark = rememberAiMark(track)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = track.albums.firstOrNull()?.title?.takeIf { track.isSpoken && it.isNotBlank() }
                        ?: track.artists.joinToString { it.name ?: "" }.ifEmpty { stringResource(R.string.player_unknown_artist) },
                    style = HiFiType.Caption.copy(color = palette.textSecondary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (aiMark != null) AiChip(Modifier.padding(start = 7.dp))
            }
        }

        if (isDownloaded) {
            Icon(
                imageVector = Icons.Rounded.DownloadDone,
                tint = palette.textSecondary,
                contentDescription = stringResource(R.string.cd_skachan),
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
        } else if (isDownloading) {
            val downloading = stringResource(R.string.cd_skachivaetsya)
            HiFiActivityIndicator(
                size = 16.dp,
                color = palette.textPrimary.copy(alpha = 0.8f),
                modifier = Modifier.semantics { contentDescription = downloading }
            )
            Spacer(modifier = Modifier.width(12.dp))
        }

        if (playedTime != null) {
            Text(playedTime, color = palette.textSecondary, fontSize = 13.sp)
        } else {
        val likeDescription = stringResource(track.heartLabel(isLiked))
        Box(
            modifier = Modifier
                .size(44.dp)
                .hifiPress(onToggleLike, pressedScale = 0.9f)
                .semantics { contentDescription = likeDescription },
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier.size(34.dp).hifiGlass(
                    CircleShape,
                    fill = palette.pillFill,
                    border = if (palette.isDark) Color.White.copy(alpha = 0.14f) else palette.glassBorder
                ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isLiked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                    tint = if (isLiked) palette.love else palette.textSecondary,
                    contentDescription = null,
                    modifier = Modifier.size(17.dp)
                )
            }
        }

        }
        if (openMenu != null) {
            val menuDescription = stringResource(R.string.cd_track_menu)
            Box(
                Modifier
                    .size(40.dp)
                    .hifiPress(openMenu, pressedScale = 0.9f)
                    .semantics { contentDescription = menuDescription },
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Rounded.MoreVert, contentDescription = null, tint = palette.textTertiary, modifier = Modifier.size(20.dp))
            }
        }
    }
}

internal fun TrackDetailsDto.heartLabel(liked: Boolean): Int = when (spokenKind) {
    AlbumKind.BOOK -> if (liked) R.string.unlike_chapter else R.string.like_chapter
    AlbumKind.PODCAST -> if (liked) R.string.unlike_episode else R.string.like_episode
    AlbumKind.MUSIC -> R.string.cd_nravitsya
}

/**
 * Three white bars bouncing like a level meter — the mark of the playing track. Drawn and animated in the
 * draw phase (nothing recomposes per frame); still in lite mode.
 */
@Composable
fun PlayingBars(size: Dp, modifier: Modifier = Modifier, color: Color = Color.White) {
    val phase: State<Float>? = if (!LocalHiFiLite.current) {
        rememberInfiniteTransition(label = "bars").animateFloat(
            initialValue = 0f,
            targetValue = (2 * Math.PI).toFloat(),
            animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing), RepeatMode.Restart),
            label = "bars_phase"
        )
    } else null
    Spacer(
        modifier
            .size(size)
            .drawBehind {
                val bar = this.size.width / 5f
                val p = phase?.value ?: 0f
                for (i in 0 until 3) {
                    val level = if (phase == null) 0.5f + 0.2f * (i % 2) else 0.25f + 0.75f * ((sin(p * (1f + i * 0.35f) + i * 1.7f) + 1f) / 2f)
                    val h = this.size.height * level
                    drawRoundRect(
                        color,
                        topLeft = Offset(i * bar * 2f, this.size.height - h),
                        size = Size(bar, h),
                        cornerRadius = CornerRadius(bar / 2f)
                    )
                }
            }
    )
}
