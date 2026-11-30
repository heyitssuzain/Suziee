package com.example.ui.artwork

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.example.data.artwork.ArtworkUrlResolver
import com.example.domain.model.Track
import com.example.ui.theme.SuzieeTheme
import java.io.File

/**
 * One artwork component for every list, card and row.
 *
 * - A persisted local file wins (downloaded track, offline).
 * - Otherwise the ordered candidates are tried; `onError` advances to the next one instead
 *   of leaving a broken image.
 * - The placeholder sits behind the image, so a failed load never flashes a generic grey
 *   box and no extra subcomposition is needed.
 */
@Composable
fun TrackArtwork(
    track: Track,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    targetSizePx: Int? = null,
    crossfadeMs: Int = 220,
    placeholderIconSize: Dp = 24.dp,
    showPlaceholder: Boolean = true
) {
    TrackArtwork(
        trackId = track.id,
        artworkUrl = track.artworkUrl,
        localArtworkPath = track.artworkLocalPath,
        contentDescription = contentDescription,
        modifier = modifier,
        contentScale = contentScale,
        targetSizePx = targetSizePx,
        crossfadeMs = crossfadeMs,
        placeholderIconSize = placeholderIconSize,
        showPlaceholder = showPlaceholder
    )
}

@Composable
fun TrackArtwork(
    trackId: String,
    artworkUrl: String,
    localArtworkPath: String?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    targetSizePx: Int? = null,
    crossfadeMs: Int = 220,
    placeholderIconSize: Dp = 24.dp,
    showPlaceholder: Boolean = true
) {
    val context = LocalContext.current
    val candidates = remember(trackId, artworkUrl) {
        ArtworkUrlResolver.candidates(trackId, artworkUrl)
    }
    val localFile = remember(trackId, localArtworkPath) {
        localArtworkPath
            ?.takeIf { it.isNotBlank() }
            ?.let(::File)
            ?.takeIf { it.exists() && it.length() > 0L }
    }
    val localOffset = if (localFile != null) 1 else 0
    val maxAttempts = candidates.size + localOffset
    var attempt by remember(trackId, artworkUrl, localArtworkPath) { mutableIntStateOf(0) }

    val model: Any? = remember(trackId, artworkUrl, localArtworkPath, attempt, localFile, candidates) {
        when {
            attempt == 0 && localFile != null -> localFile
            else -> candidates.getOrNull(attempt - localOffset)
        }
    }

    val request = remember(context, model, targetSizePx, crossfadeMs) {
        ImageRequest.Builder(context)
            .data(model)
            .crossfade(crossfadeMs)
            // A downloaded cover is already a durable local file. Copying it into Coil's
            // temporary disk cache would store the same bytes twice, so local files bypass
            // that cache and are read directly (memory cache still applies).
            .diskCachePolicy(if (model is File) CachePolicy.DISABLED else CachePolicy.ENABLED)
            .memoryCachePolicy(CachePolicy.ENABLED)
            .apply { if (targetSizePx != null) size(targetSizePx) }
            .build()
    }

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        if (showPlaceholder) {
            ArtworkPlaceholder(
                modifier = Modifier.fillMaxSize(),
                iconSize = placeholderIconSize
            )
        }
        AsyncImage(
            model = request,
            contentDescription = contentDescription,
            modifier = Modifier.fillMaxSize(),
            contentScale = contentScale,
            onError = {
                if (attempt + 1 < maxAttempts) attempt += 1
            }
        )
    }
}

@Composable
fun ArtworkPlaceholder(
    modifier: Modifier = Modifier,
    iconSize: Dp = 24.dp
) {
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
            tint = colors.textMuted.copy(alpha = 0.7f),
            modifier = Modifier.size(iconSize)
        )
    }
}
