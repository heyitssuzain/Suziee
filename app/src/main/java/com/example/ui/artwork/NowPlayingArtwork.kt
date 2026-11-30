package com.example.ui.artwork

import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.palette.graphics.Palette
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.example.data.artwork.ArtworkUrlResolver
import com.example.domain.model.Track
import com.example.ui.theme.SuzieeTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.min

/** A single decoded cover plus its cheap, cached ambient derivative. */
data class LoadedNowPlayingArtwork(
    val image: ImageBitmap,
    val blurred: ImageBitmap,
    val dominantColor: Color,
    val width: Int,
    val height: Int
)

/**
 * Loads the current track once at high resolution, then derives:
 *
 * - the sharp foreground bitmap;
 * - a 96x96 centre-cropped box-blurred backdrop (scaled up by the GPU, so no full-screen
 *   RenderEffect runs every frame and Android 11 and older still get a real blur);
 * - a Palette dominant colour from the same source.
 *
 * The state is keyed by the track and source. When the queue advances, the old artwork is
 * removed immediately; there is no window in which the previous song's cover sits behind
 * the new title.
 */
@Composable
fun rememberNowPlayingArtwork(
    track: Track,
    targetSizePx: Int = 1280
): LoadedNowPlayingArtwork? {
    val context = LocalContext.current
    val stateKey = remember(track.id, track.artworkUrl, track.artworkLocalPath, targetSizePx) {
        "${track.id}|${track.artworkUrl}|${track.artworkLocalPath}|$targetSizePx"
    }
    var loaded by remember(stateKey) { mutableStateOf<LoadedNowPlayingArtwork?>(null) }

    LaunchedEffect(stateKey) {
        loaded = null
        val models = buildList<Any> {
            track.artworkLocalPath
                ?.takeIf { it.isNotBlank() }
                ?.let(::File)
                ?.takeIf { it.exists() && it.length() > 0L }
                ?.let { add(it) }
            addAll(ArtworkUrlResolver.candidates(track.id, track.artworkUrl))
        }

        for (model in models) {
            val request = ImageRequest.Builder(context)
                .data(model)
                .size(targetSizePx)
                .allowHardware(false)
                // Downloaded artwork is already durable in filesDir/artwork; do not duplicate
                // it in the temporary Coil disk cache. Streaming art still uses that cache.
                .diskCachePolicy(if (model is File) CachePolicy.DISABLED else CachePolicy.ENABLED)
                .memoryCachePolicy(CachePolicy.ENABLED)
                .build()
            val result = runCatching { context.imageLoader.execute(request) }.getOrNull()
            if (result !is SuccessResult) continue

            val bitmap = withContext(Dispatchers.Default) {
                runCatching { result.drawable.toBitmap() }.getOrNull()
            } ?: continue
            if (bitmap.width < 2 || bitmap.height < 2) {
                bitmap.recycle()
                continue
            }

            val cacheKey = "${model}|$targetSizePx"
            val processed = withContext(Dispatchers.Default) {
                ArtworkProcessorCache.get(cacheKey) ?: ArtworkProcessor.process(bitmap).also {
                    ArtworkProcessorCache.put(cacheKey, it)
                }
            }

            loaded = LoadedNowPlayingArtwork(
                image = bitmap.asImageBitmap(),
                blurred = processed.blurred.asImageBitmap(),
                dominantColor = processed.dominantColor,
                width = bitmap.width,
                height = bitmap.height
            )
            break
        }
    }

    return loaded
}

@Composable
fun NowPlayingBackdrop(
    artwork: LoadedNowPlayingArtwork?,
    modifier: Modifier = Modifier,
    maxAlpha: Float = 1f
) {
    val alpha by animateFloatAsState(
        targetValue = if (artwork != null) maxAlpha else 0f,
        animationSpec = tween(420),
        label = "now_playing_backdrop_alpha"
    )
    if (artwork != null) {
        Image(
            bitmap = artwork.blurred,
            contentDescription = null,
            modifier = modifier
                .fillMaxSize()
                .graphicsLayer {
                    // A tiny overscan hides the soft edge of the upscaled 96 px bitmap.
                    scaleX = 1.08f
                    scaleY = 1.08f
                }
                .alpha(alpha),
            contentScale = ContentScale.Crop,
            filterQuality = FilterQuality.Medium
        )
    }
}

@Composable
fun NowPlayingCover(
    artwork: LoadedNowPlayingArtwork?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(28.dp)
) {
    val alpha by animateFloatAsState(
        targetValue = if (artwork != null) 1f else 0f,
        animationSpec = tween(360),
        label = "now_playing_cover_alpha"
    )
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        NowPlayingPlaceholder(modifier = Modifier.fillMaxSize())
        if (artwork != null) {
            Image(
                bitmap = artwork.image,
                contentDescription = contentDescription,
                modifier = Modifier
                    .fillMaxSize()
                    .clip(shape)
                    .alpha(alpha),
                contentScale = ContentScale.Crop,
                filterQuality = FilterQuality.High
            )
        }
    }
}

@Composable
private fun NowPlayingPlaceholder(modifier: Modifier = Modifier) {
    val colors = SuzieeTheme.colors
    Box(
        modifier = modifier.background(
            Brush.linearGradient(
                listOf(colors.surfaceElevated, colors.surfaceCard)
            )
        ),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = Icons.Default.MusicNote,
            contentDescription = null,
            tint = colors.accentPrimary.copy(alpha = 0.72f),
            modifier = Modifier.size(64.dp)
        )
    }
}

private data class ProcessedArtwork(
    val blurred: Bitmap,
    val dominantColor: Color
)

/**
 * 96x96 is deliberate: after GPU upscaling it reads as a smooth ambient blur, while the
 * blur itself is a sub-millisecond CPU pass on a background dispatcher.
 */
private object ArtworkProcessor {
    private const val SIZE = 96
    private const val RADIUS = 4
    private const val PASSES = 3
    private val FALLBACK = Color(0xFFA78BFA)

    fun process(source: Bitmap): ProcessedArtwork {
        val side = min(source.width, source.height)
        val left = (source.width - side) / 2
        val top = (source.height - side) / 2
        val cropped = if (side == source.width && side == source.height) {
            source
        } else {
            Bitmap.createBitmap(source, left, top, side, side)
        }
        val scaled = if (cropped.width == SIZE && cropped.height == SIZE) {
            cropped
        } else {
            Bitmap.createScaledBitmap(cropped, SIZE, SIZE, true)
        }

        val palette = runCatching {
            Palette.from(scaled).maximumColorCount(16).generate()
        }.getOrNull()
        val dominant = palette
            ?.getDominantColor(FALLBACK.toArgb())
            ?.let { Color(it) }
            ?: FALLBACK

        val blurred = boxBlur(scaled)

        if (scaled !== source) scaled.recycle()
        if (cropped !== source && cropped !== scaled) cropped.recycle()
        return ProcessedArtwork(blurred = blurred, dominantColor = dominant)
    }

    private fun boxBlur(source: Bitmap): Bitmap {
        val width = source.width
        val height = source.height
        val pixels = IntArray(width * height)
        source.getPixels(pixels, 0, width, 0, 0, width, height)

        var input = pixels
        var output = IntArray(pixels.size)
        repeat(PASSES) {
            blurPass(input, output, width, height, horizontal = true)
            blurPass(output, input, width, height, horizontal = false)
        }

        val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        result.setPixels(input, 0, width, 0, 0, width, height)
        return result
    }

    private fun blurPass(
        src: IntArray,
        dst: IntArray,
        width: Int,
        height: Int,
        horizontal: Boolean
    ) {
        for (y in 0 until height) {
            for (x in 0 until width) {
                var a = 0
                var r = 0
                var g = 0
                var b = 0
                var count = 0
                for (k in -RADIUS..RADIUS) {
                    val nx = if (horizontal) (x + k).coerceIn(0, width - 1) else x
                    val ny = if (horizontal) y else (y + k).coerceIn(0, height - 1)
                    val color = src[ny * width + nx]
                    a += (color ushr 24) and 0xFF
                    r += (color ushr 16) and 0xFF
                    g += (color ushr 8) and 0xFF
                    b += color and 0xFF
                    count++
                }
                dst[y * width + x] =
                    ((a / count) shl 24) or
                    ((r / count) shl 16) or
                    ((g / count) shl 8) or
                    (b / count)
            }
        }
    }
}

private val ArtworkProcessorCache = object : LruCache<String, ProcessedArtwork>(8) {}
