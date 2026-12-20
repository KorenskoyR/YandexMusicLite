package com.korenskoy.yandexmusic.presentation.podcast

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import com.korenskoy.yandexmusic.data.podcast.PodcastArtwork
import com.korenskoy.yandexmusic.presentation.hifi.HiFiMotion
import com.korenskoy.yandexmusic.presentation.hifi.LocalHiFiLite
import java.io.IOException

/** Caller supplies square bounds and clip; the artwork is decorative alongside its title. */
@Composable
fun PodcastCover(
    artworkUrl: String?,
    title: String,
    modifier: Modifier = Modifier,
    fallbackArtworkUrl: String? = null,
) {
    val context = LocalContext.current.applicationContext
    val urls = remember(artworkUrl, fallbackArtworkUrl) {
        listOfNotNull(artworkUrl, fallbackArtworkUrl).filter(String::isNotBlank).distinct()
    }
    BoxWithConstraints(modifier) {
        val edge = when {
            constraints.maxWidth <= 192 -> 192
            constraints.maxWidth <= 512 -> 512
            else -> 1024
        }
        key(urls, edge) {
            val primary = urls.getOrNull(0)
            val backup = urls.getOrNull(1)
            var art by remember { mutableStateOf(PodcastArtwork.cached(primary, edge) ?: PodcastArtwork.cached(backup, edge)) }
            LaunchedEffect(urls, edge) {
                val wanted = PodcastArtwork.cached(primary, edge)
                if (wanted != null || primary == null) return@LaunchedEffect
                // Don't leave a generic placeholder for the full network timeout when the
                // publisher's series image is already available in the cache or the APK.
                if (art == null && backup != null) {
                    art = try { PodcastArtwork.local(context, backup, edge) }
                        catch (_: IOException) { null } catch (_: IllegalArgumentException) { null }
                }
                val loaded = try { PodcastArtwork.load(context, primary, edge) }
                    catch (_: IOException) { null } catch (_: IllegalArgumentException) { null }
                if (loaded != null) art = loaded
                else if (art == null && backup != null) {
                    art = try { PodcastArtwork.load(context, backup, edge) }
                        catch (_: IOException) { null } catch (_: IllegalArgumentException) { null }
                }
            }
            val opacity by animateFloatAsState(if (art == null) 0f else 1f,
                if (LocalHiFiLite.current) snap() else HiFiMotion.standard(), label = "podcastCover")
            if (opacity < 1f) ArtworkPlaceholder(title)
            art?.let { image ->
                Image(remember(image) { image.asImageBitmap() }, null, Modifier.fillMaxSize().alpha(opacity), contentScale = ContentScale.Crop)
            }
        }
    }
}

private val hues = listOf(202f, 275f, 13f, 153f, 323f, 47f, 229f)
@Composable private fun ArtworkPlaceholder(title: String) {
    val hash = remember(title) { title.hashCode() and Int.MAX_VALUE }
    val hue = hues[hash % hues.size]
    Canvas(Modifier.fillMaxSize()) {
        val s = size.minDimension
        drawRect(Brush.linearGradient(listOf(Color.hsl(hue, .45f, .34f), Color.hsl((hue + 36f) % 360, .48f, .13f))))
        for (i in 0..3) drawCircle(Color.White.copy(alpha=.09f), radius=s*(.38f+i*.105f),
            center=Offset(size.width * .94f, size.height * .08f), style=Stroke(width=s*.007f))
        val levels = listOf(.115f, .26f, .38f, .19f, .31f, .14f)
        for ((i, h) in levels.withIndex()) {
            val x=size.width*.24f+s*.105f*i
            drawLine(Color.White.copy(alpha=.88f), Offset(x,size.height*.52f-s*h/2), Offset(x,size.height*.52f+s*h/2),
                strokeWidth=s*.052f, cap=StrokeCap.Round)
        }
    }
}
