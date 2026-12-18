package com.korenskoy.yandexmusic.presentation.player

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import com.korenskoy.yandexmusic.utils.cover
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.presentation.hifi.AppDialog
import com.korenskoy.yandexmusic.presentation.hifi.GlassCircleButton
import com.korenskoy.yandexmusic.presentation.hifi.GlassPillButton
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.hifi.HiFiDialogDefaults
import com.korenskoy.yandexmusic.presentation.hifi.HiFiMotion
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import com.korenskoy.yandexmusic.presentation.hifi.HiFiQrCode
import com.korenskoy.yandexmusic.presentation.hifi.MetalPillButton
import com.korenskoy.yandexmusic.utils.CoverSize
import com.korenskoy.yandexmusic.utils.toCoverUrl
import kotlinx.serialization.json.JsonPrimitive

/** Canonical Yandex Music web URL for sharing a track (with album when known). Pure; unit-tested. */
fun shareTrackUrl(track: TrackDetailsDto): String {
    val trackId = track.idString.substringBefore(':').trim()
    val albumId = track.albums
        .firstNotNullOfOrNull { album -> (album.id as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() } }
    return if (albumId != null) {
        "https://music.yandex.ru/album/$albumId/track/$trackId"
    } else {
        "https://music.yandex.ru/track/$trackId"
    }
}

private fun copyLinkToClipboard(context: Context, label: String, url: String) {
    runCatching {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, url))
    }
}

/** Dialog with a scannable QR code, clickable copyable link, and system Share sheet with fallback. */
@Composable
fun ShareTrackDialog(
    track: TrackDetailsDto,
    onDismiss: () -> Unit
) {
    val palette = HiFi.palette
    val context = LocalContext.current
    val url = remember(track.idString, track.albums) { shareTrackUrl(track) }
    val title = track.title.orEmpty().ifBlank { stringResource(R.string.bez_nazvaniya) }
    val artist = track.artists.joinToString(", ") { it.name.orEmpty() }
    val shareText = if (artist.isNotBlank()) "$artist — $title\n$url" else "$title\n$url"
    val copyLabel = stringResource(R.string.share_track_title)
    var copied by remember(url) { mutableStateOf(false) }

    val copyAction = {
        copyLinkToClipboard(context, copyLabel, url)
        copied = true
    }

    val sendAction: () -> Unit = {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TEXT, shareText)
        }
        val chooser = Intent.createChooser(send, copyLabel).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching {
            context.startActivity(chooser)
        }.onFailure {
            copyLinkToClipboard(context, copyLabel, url)
            copied = true
        }
    }

    val visible = remember { MutableTransitionState(false).apply { targetState = true } }
    AppDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss
                ),
            contentAlignment = Alignment.Center
        ) {
            val compactWidth = maxWidth < 340.dp
            val wrapUrl = maxWidth < 360.dp
            val compactHeight = maxHeight < 460.dp
            val qrSize = minOf(if (compactHeight) 144.dp else 184.dp, (maxWidth - 60.dp).coerceAtLeast(100.dp))
            val coverUrl = track.coverUri.toCoverUrl(CoverSize.Small)

            AnimatedVisibility(visibleState = visible, enter = HiFiMotion.windowEnter()) {
            Column(
                Modifier
                    .padding(horizontal = if (compactWidth) 10.dp else 16.dp, vertical = 14.dp)
                    .widthIn(min = 240.dp, max = 440.dp)
                    .fillMaxWidth()
                    .clip(HiFiDialogDefaults.Shape)
                    .background(HiFiDialogDefaults.containerColor())
                    .border(1.dp, HiFiDialogDefaults.rimColor(), HiFiDialogDefaults.Shape)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                    .verticalScroll(rememberScrollState())
                    .padding(if (compactHeight) 16.dp else 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.share_track_title),
                        color = palette.textPrimary,
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 19.sp,
                        modifier = Modifier.weight(1f)
                    )
                    GlassCircleButton(
                        onClick = onDismiss,
                        contentDescription = stringResource(R.string.cd_zakryt),
                        size = 44.dp
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(18.dp))
                    }
                }

                Spacer(Modifier.height(if (compactHeight) 10.dp else 14.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(palette.pillFill)
                        .border(1.dp, palette.glassBorder, RoundedCornerShape(16.dp))
                        .padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.placeholder),
                        contentAlignment = Alignment.Center
                    ) {
                        if (coverUrl != null) {
                            AsyncImage(
                                model = coil3.request.ImageRequest.Builder(androidx.compose.ui.platform.LocalContext.current)
                                    .cover(track.coverUri, CoverSize.Small)
                                    .build(),
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            Icon(Icons.Rounded.MusicNote, contentDescription = null, tint = palette.textSecondary, modifier = Modifier.size(22.dp))
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = title,
                            color = palette.textPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (artist.isNotBlank()) {
                            Text(
                                text = artist,
                                color = palette.textSecondary,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                Spacer(Modifier.height(if (compactHeight) 12.dp else 18.dp))

                HiFiQrCode(
                    content = url,
                    size = qrSize,
                    description = stringResource(R.string.share_track_qr_hint)
                )

                Spacer(Modifier.height(8.dp))

                Text(
                    text = stringResource(R.string.share_track_qr_hint),
                    color = palette.textSecondary,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center
                )

                Spacer(Modifier.height(if (compactHeight) 10.dp else 14.dp))

                val linkShape = if (wrapUrl) RoundedCornerShape(20.dp) else CircleShape
                val copyButtonLabel = stringResource(R.string.share_track_copy)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .clip(linkShape)
                        .background(palette.pillFill)
                        .border(1.dp, palette.glassBorder, linkShape)
                        .clickable(role = Role.Button, onClickLabel = copyButtonLabel, onClick = copyAction)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = url,
                        color = palette.textSecondary,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        maxLines = if (wrapUrl) Int.MAX_VALUE else 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = copyButtonLabel,
                        tint = palette.textPrimary,
                        modifier = Modifier.size(16.dp)
                    )
                }

                Spacer(Modifier.height(if (compactHeight) 12.dp else 18.dp))

                if (compactWidth) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        GlassPillButton(
                            text = stringResource(if (copied) R.string.share_track_copied else R.string.share_track_copy),
                            onClick = copyAction,
                            modifier = Modifier.fillMaxWidth(),
                            height = 44.dp
                        )
                        MetalPillButton(
                            text = stringResource(R.string.share_track_send),
                            onClick = sendAction,
                            modifier = Modifier.fillMaxWidth(),
                            height = 44.dp
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        GlassPillButton(
                            text = stringResource(if (copied) R.string.share_track_copied else R.string.share_track_copy),
                            onClick = copyAction,
                            modifier = Modifier.weight(1f),
                            height = 44.dp
                        )
                        MetalPillButton(
                            text = stringResource(R.string.share_track_send),
                            onClick = sendAction,
                            modifier = Modifier.weight(1f),
                            height = 44.dp
                        )
                    }
                }
            }
            }
        }
    }
}
