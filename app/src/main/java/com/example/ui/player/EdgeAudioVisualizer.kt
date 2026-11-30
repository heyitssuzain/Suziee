package com.example.ui.player

import android.animation.ValueAnimator
import android.content.Context
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.ui.theme.LocalReducedMotion
import com.example.ui.theme.SuzieeColors
import com.example.ui.theme.SuzieeTheme
import com.example.ui.theme.SuzieeThemeId
import kotlinx.coroutines.isActive
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

private val TWO_PI = (2.0 * PI).toFloat()

/** Soft edge glow: 30 Hz redraws are visually identical to 60 Hz but half the path work. */
private const val DRAW_INTERVAL_NANOS = 33_000_000L

private const val EQ_H_COUNT = 24
private const val EQ_V_COUNT = 32

/**
 * Edge-to-edge, audio-reactive light that hugs the four screen edges of the full player.
 *
 * One shared engine (audio features, frame loop, lifecycle, Reduce Motion) drives three
 * independent style configurations:
 *  - [AuroraVisualizerStyle] — luminous cyan/violet ribbons (preserved from the original).
 *  - [ClayVisualizerStyle]   — layered warm-pastel dimensional waves.
 *  - [MinimalVisualizerStyle]— a high-contrast hairline contour with travelling highlights.
 *
 * The engine draws in the draw phase only: a `withFrameNanos` loop mutates a small frame
 * holder and bumps one `MutableIntState`. No recomposition and no per-frame brush allocation.
 */
@Composable
fun EdgeAudioVisualizer(
    isPlaying: Boolean,
    amplitudes: List<Float>,
    modifier: Modifier = Modifier
) {
    val reducedMotion = LocalReducedMotion.current
    val colors = SuzieeTheme.colors
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val density = LocalDensity.current

    var resumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, _ ->
            resumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var systemAnimationsEnabled by remember { mutableStateOf(readSystemAnimationsEnabled(context)) }
    DisposableEffect(context) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                systemAnimationsEnabled = readSystemAnimationsEnabled(context)
            }
        }
        context.contentResolver.registerContentObserver(
            Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE),
            false,
            observer
        )
        onDispose { context.contentResolver.unregisterContentObserver(observer) }
    }

    val active = isPlaying && !reducedMotion && resumed && systemAnimationsEnabled
    val style = remember(colors) { visualizerStyleFor(colors) }

    val frame = remember { EdgeFrame() }
    val tick = remember { mutableIntStateOf(0) }
    val latestAmplitudes = rememberUpdatedState(amplitudes)

    LaunchedEffect(active, reducedMotion, style.mode) {
        if (reducedMotion) {
            frame.silence()
            tick.intValue++
            return@LaunchedEffect
        }

        if (!active) {
            if (frame.intensity <= 0.001f) return@LaunchedEffect
            var last = 0L
            while (isActive && frame.intensity > 0.01f) {
                withFrameNanos { now ->
                    if (last == 0L) last = now
                    val dt = ((now - last) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
                    last = now
                    frame.intensity = approach(frame.intensity, 0f, dt, 9f)
                    tick.intValue++
                }
            }
            frame.silence()
            tick.intValue++
            return@LaunchedEffect
        }

        var last = 0L
        var lastDraw = 0L
        while (isActive) {
            withFrameNanos { now ->
                if (last == 0L) last = now
                val dt = ((now - last) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
                last = now

                val amps = latestAmplitudes.value
                frame.bass = approach(frame.bass, band(amps, 0, 4), dt, 7f)
                frame.mid = approach(frame.mid, band(amps, 4, 12), dt, 5f)
                frame.high = approach(frame.high, band(amps, 12, 16), dt, 9f)
                frame.energy = approach(frame.energy, band(amps, 0, amps.size), dt, 4f)
                frame.intensity = approach(frame.intensity, 1f, dt, 4f)
                frame.phase += dt * (0.8f + frame.mid * 2.0f + frame.high * 1.2f)
                frame.flow = (
                    frame.flow + dt * (0.045f + frame.mid * 0.16f + frame.bass * 0.03f)
                    ) % 1f

                // Physics still advances every display frame, but the expensive path
                // rebuild + draw happens at ~30 Hz. A soft edge glow does not need more.
                if (lastDraw == 0L || now - lastDraw >= DRAW_INTERVAL_NANOS) {
                    lastDraw = now
                    tick.intValue++
                }
            }
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .testTag("edge_audio_visualizer_${style.mode.name.lowercase()}")
    ) {
        val widthPx = with(density) { maxWidth.toPx() }
        val heightPx = with(density) { maxHeight.toPx() }
        val cache = remember(style, widthPx, heightPx) {
            buildVisualizerCache(style, widthPx, heightPx, density)
        }

        Canvas(modifier = Modifier.fillMaxSize()) {
            tick.intValue
            if (frame.intensity <= 0.001f) return@Canvas
            when (cache) {
                is AuroraCache -> drawAurora(cache, frame)
                is ClayCache -> drawClay(cache, frame)
                is MinimalCache -> drawMinimal(cache, frame)
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Shared frame state + pure helpers
// ---------------------------------------------------------------------------------------------

private class EdgeFrame {
    var bass = 0f
    var mid = 0f
    var high = 0f
    var energy = 0f
    var phase = 0f
    var flow = 0f
    var intensity = 0f

    /** 16 smoothed, normalised FFT bands used by the Clay/Minimal equalizer bars. */
    val bars = FloatArray(16)

    fun silence() {
        bass = 0f
        mid = 0f
        high = 0f
        energy = 0f
        intensity = 0f
        bars.fill(0f)
    }
}

private fun approach(current: Float, target: Float, dt: Float, speed: Float): Float {
    val factor = 1f - exp(-speed * dt)
    return current + (target - current) * factor
}

private fun band(amplitudes: List<Float>, from: Int, to: Int): Float {
    if (amplitudes.isEmpty()) return 0f
    val start = from.coerceIn(0, amplitudes.lastIndex)
    val end = to.coerceIn(start + 1, amplitudes.size)
    var sum = 0f
    for (i in start until end) sum += amplitudes[i]
    val average = sum / (end - start)
    return ((average - 0.08f) / 0.92f).coerceIn(0f, 1f)
}

private fun readSystemAnimationsEnabled(context: Context): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ValueAnimator.areAnimatorsEnabled()) {
        return false
    }
    val scale = Settings.Global.getFloat(
        context.contentResolver,
        Settings.Global.ANIMATOR_DURATION_SCALE,
        1f
    )
    return scale > 0f
}

// ---------------------------------------------------------------------------------------------
// Theme-specific style configuration (shared engine, independent identities)
// ---------------------------------------------------------------------------------------------

private enum class VisualizerMode { AURORA, CLAY, MINIMAL }

private data class VisualizerStyle(
    val mode: VisualizerMode,
    val primary: Color,
    val secondary: Color,
    val accent: Color,
    val highlight: Color,
    val shadow: Color,
    val edgeH: Dp,
    val edgeV: Dp,
    val cornerR: Dp,
    val cornerInset: Dp,
    val waveAmp: Dp,
    val flowScale: Float,
    val inset: Dp,
    val cornerArc: Dp
)

private fun visualizerStyleFor(colors: SuzieeColors): VisualizerStyle = when (colors.themeId) {
    SuzieeThemeId.AURORA_GLASS -> AuroraVisualizerStyle(colors)
    SuzieeThemeId.PINK_CLAY -> ClayVisualizerStyle(colors)
    SuzieeThemeId.MINIMAL_SLATE -> MinimalVisualizerStyle(colors)
}

/** Aurora: the original working look, unchanged. */
private fun AuroraVisualizerStyle(colors: SuzieeColors) = VisualizerStyle(
    mode = VisualizerMode.AURORA,
    primary = colors.accentSecondary,      // cyan
    secondary = colors.accentPrimary,      // violet
    accent = colors.highlight,
    highlight = Color.White,
    shadow = colors.bgPrimary,
    edgeH = 56.dp,
    edgeV = 32.dp,
    cornerR = 210.dp,
    cornerInset = 0.dp,
    waveAmp = 0.dp,
    flowScale = 1f,
    inset = 0.dp,
    cornerArc = 0.dp
)

/**
 * Clay: warm pastel light with real contrast. A deep-rose core defines the edge, a coral
 * band gives body, and peach/lavender layers create the dimensional, rounded clay light.
 */
private fun ClayVisualizerStyle(colors: SuzieeColors) = VisualizerStyle(
    mode = VisualizerMode.CLAY,
    primary = colors.accentPrimary,        // #D9557B coral-rose
    secondary = colors.accentSecondary,    // #F49BB8 pink
    accent = Color(0xFFFFC9B8),            // peach
    highlight = Color(0xFFC9B6E4),         // lavender
    shadow = colors.highlight,             // #6B2A3F deep rose definition
    edgeH = 72.dp,
    edgeV = 48.dp,
    cornerR = 240.dp,
    cornerInset = 10.dp,
    waveAmp = 5.dp,
    flowScale = 0.7f,
    inset = 2.dp,
    cornerArc = 34.dp
)

/**
 * Minimal: a thin but genuinely visible contour. Deep wine at 38–52% alpha gives a
 * 2:1–2.7:1 luminance contrast on the pale background; rose highlights and a cyan
 * high-frequency glint provide restrained movement.
 */
private fun MinimalVisualizerStyle(colors: SuzieeColors) = VisualizerStyle(
    mode = VisualizerMode.MINIMAL,
    primary = colors.accentPrimary,        // #5E1B2A deep wine
    secondary = colors.accentSecondary,    // #8E4A5A rose
    accent = Color(0xFF3FA9B8),            // soft teal-cyan high-band accent
    highlight = Color.White,               // white sparkle
    shadow = colors.accentPrimary,
    edgeH = 8.dp,
    edgeV = 8.dp,
    cornerR = 0.dp,
    cornerInset = 0.dp,
    waveAmp = 0.dp,
    flowScale = 0.55f,
    inset = 2.dp,
    cornerArc = 34.dp
)

// ---------------------------------------------------------------------------------------------
// Caches (brushes/paths built once per size + theme, never per frame)
// ---------------------------------------------------------------------------------------------

private sealed interface VisualizerCache

private fun buildVisualizerCache(
    style: VisualizerStyle,
    width: Float,
    height: Float,
    density: Density
): VisualizerCache = with(density) {
    when (style.mode) {
        VisualizerMode.AURORA -> buildAuroraCache(style, width, height, this)
        VisualizerMode.CLAY -> buildClayCache(style, width, height, this)
        VisualizerMode.MINIMAL -> buildMinimalCache(style, width, height, this)
    }
}

// --- Aurora ----------------------------------------------------------------------------------

private class AuroraCache(
    val width: Float,
    val height: Float,
    val edgeH: Float,
    val edgeV: Float,
    val cornerR: Float,
    val flowH: Brush,
    val flowV: Brush,
    val bandTop: Brush,
    val bandBottom: Brush,
    val bandLeft: Brush,
    val bandRight: Brush,
    val cornerTL: Brush,
    val cornerTR: Brush,
    val cornerBL: Brush,
    val cornerBR: Brush,
    val shimmerColor: Color
) : VisualizerCache

private fun buildAuroraCache(
    style: VisualizerStyle,
    width: Float,
    height: Float,
    density: Density
): AuroraCache = with(density) {
    val w = width.coerceAtLeast(1f)
    val h = height.coerceAtLeast(1f)
    val c1 = style.secondary // violet
    val c2 = style.primary   // cyan
    val edgeH = style.edgeH.toPx()
    val edgeV = style.edgeV.toPx()
    val cornerR = style.cornerR.toPx()

    val flowH = Brush.linearGradient(
        colors = listOf(
            Color.Transparent,
            c2.copy(alpha = 0.55f),
            c1.copy(alpha = 0.85f),
            c2.copy(alpha = 0.45f),
            Color.Transparent,
            c2.copy(alpha = 0.50f),
            Color.Transparent
        ),
        start = Offset(0f, 0f),
        end = Offset(w * 2f, 0f)
    )
    val flowV = Brush.linearGradient(
        colors = listOf(
            Color.Transparent,
            c2.copy(alpha = 0.50f),
            c1.copy(alpha = 0.80f),
            c2.copy(alpha = 0.40f),
            Color.Transparent,
            c1.copy(alpha = 0.45f),
            Color.Transparent
        ),
        start = Offset(0f, 0f),
        end = Offset(0f, h * 2f)
    )
    val bandTop = Brush.verticalGradient(
        colors = listOf(c2.copy(alpha = 0.45f), c2.copy(alpha = 0.10f), Color.Transparent),
        startY = 0f,
        endY = edgeH
    )
    val bandBottom = Brush.verticalGradient(
        colors = listOf(Color.Transparent, c1.copy(alpha = 0.10f), c1.copy(alpha = 0.42f)),
        startY = h - edgeH,
        endY = h
    )
    val bandLeft = Brush.horizontalGradient(
        colors = listOf(c2.copy(alpha = 0.38f), c2.copy(alpha = 0.08f), Color.Transparent),
        startX = 0f,
        endX = edgeV
    )
    val bandRight = Brush.horizontalGradient(
        colors = listOf(Color.Transparent, c1.copy(alpha = 0.08f), c1.copy(alpha = 0.36f)),
        startX = w - edgeV,
        endX = w
    )

    fun corner(cx: Float, cy: Float): Brush = Brush.radialGradient(
        colors = listOf(c2.copy(alpha = 0.65f), c1.copy(alpha = 0.22f), Color.Transparent),
        center = Offset(cx, cy),
        radius = cornerR
    )

    AuroraCache(
        width = w,
        height = h,
        edgeH = edgeH,
        edgeV = edgeV,
        cornerR = cornerR,
        flowH = flowH,
        flowV = flowV,
        bandTop = bandTop,
        bandBottom = bandBottom,
        bandLeft = bandLeft,
        bandRight = bandRight,
        cornerTL = corner(0f, 0f),
        cornerTR = corner(w, 0f),
        cornerBL = corner(0f, h),
        cornerBR = corner(w, h),
        shimmerColor = Color.White
    )
}

// --- Clay ------------------------------------------------------------------------------------

private class ClayCache(
    val w: Float,
    val h: Float,
    val cornerR: Float,
    val cornerInset: Float,
    val waveAmp: Float,
    val flowScale: Float,
    val coreThickness: Float,
    val outerThickness: Float,
    val innerThickness: Float,
    val coreColor: Color,
    val outerBrushH: Brush,
    val innerBrushH: Brush,
    val outerBrushV: Brush,
    val innerBrushV: Brush,
    val cornerTL: Brush,
    val cornerTR: Brush,
    val cornerBL: Brush,
    val cornerBR: Brush,
    val ambient: Brush,
    val ambientR: Float,
    val eqBrushH: Brush,
    val eqBrushV: Brush,
    val barThickness: Float,
    val barMin: Float,
    val barMax: Float,
    val barMargin: Float,
    val barInset: Float,
    val pathCore: Path,
    val pathOuter: Path,
    val pathInner: Path
) : VisualizerCache

private fun buildClayCache(
    style: VisualizerStyle,
    width: Float,
    height: Float,
    density: Density
): ClayCache = with(density) {
    val w = width.coerceAtLeast(1f)
    val h = height.coerceAtLeast(1f)
    val cornerR = style.cornerR.toPx()
    val cornerInset = style.cornerInset.toPx()

    val outerBrushH = Brush.linearGradient(
        colors = listOf(
            Color.Transparent,
            style.primary.copy(alpha = 1f),
            style.accent.copy(alpha = 1f),
            style.highlight.copy(alpha = 0.92f),
            style.primary.copy(alpha = 1f),
            Color.Transparent
        ),
        start = Offset(0f, 0f),
        end = Offset(w, 0f)
    )
    val innerBrushH = Brush.linearGradient(
        colors = listOf(
            Color.Transparent,
            style.accent.copy(alpha = 0.88f),
            style.highlight.copy(alpha = 0.76f),
            style.accent.copy(alpha = 0.88f),
            Color.Transparent
        ),
        start = Offset(0f, 0f),
        end = Offset(w, 0f)
    )
    val outerBrushV = Brush.linearGradient(
        colors = listOf(
            Color.Transparent,
            style.primary.copy(alpha = 1f),
            style.accent.copy(alpha = 1f),
            style.highlight.copy(alpha = 0.92f),
            style.primary.copy(alpha = 1f),
            Color.Transparent
        ),
        start = Offset(0f, 0f),
        end = Offset(0f, h)
    )
    val innerBrushV = Brush.linearGradient(
        colors = listOf(
            Color.Transparent,
            style.accent.copy(alpha = 0.88f),
            style.highlight.copy(alpha = 0.76f),
            style.accent.copy(alpha = 0.88f),
            Color.Transparent
        ),
        start = Offset(0f, 0f),
        end = Offset(0f, h)
    )

    fun corner(cx: Float, cy: Float): Brush = Brush.radialGradient(
        colors = listOf(
            style.primary.copy(alpha = 0.58f),
            style.accent.copy(alpha = 0.24f),
            Color.Transparent
        ),
        center = Offset(cx, cy),
        radius = cornerR
    )

    val ambient = Brush.radialGradient(
        colors = listOf(
            style.accent.copy(alpha = 0.28f),
            style.highlight.copy(alpha = 0.14f),
            Color.Transparent
        ),
        center = Offset(w / 2f, 0f),
        radius = 320.dp.toPx()
    )

    val eqBrushH = Brush.linearGradient(
        colors = listOf(
            style.primary.copy(alpha = 0.95f),
            style.accent.copy(alpha = 0.95f),
            style.highlight.copy(alpha = 0.90f),
            style.secondary.copy(alpha = 0.95f),
            style.primary.copy(alpha = 0.95f)
        ),
        start = Offset(0f, 0f),
        end = Offset(w, 0f)
    )
    val eqBrushV = Brush.linearGradient(
        colors = listOf(
            style.primary.copy(alpha = 0.95f),
            style.accent.copy(alpha = 0.95f),
            style.highlight.copy(alpha = 0.90f),
            style.secondary.copy(alpha = 0.95f),
            style.primary.copy(alpha = 0.95f)
        ),
        start = Offset(0f, 0f),
        end = Offset(0f, h)
    )

    ClayCache(
        w = w,
        h = h,
        cornerR = cornerR,
        cornerInset = cornerInset,
        waveAmp = style.waveAmp.toPx(),
        flowScale = style.flowScale,
        coreThickness = 3.6.dp.toPx(),
        outerThickness = 16.dp.toPx(),
        innerThickness = 40.dp.toPx(),
        coreColor = style.shadow,
        outerBrushH = outerBrushH,
        innerBrushH = innerBrushH,
        outerBrushV = outerBrushV,
        innerBrushV = innerBrushV,
        cornerTL = corner(cornerInset, cornerInset),
        cornerTR = corner(w - cornerInset, cornerInset),
        cornerBL = corner(cornerInset, h - cornerInset),
        cornerBR = corner(w - cornerInset, h - cornerInset),
        ambient = ambient,
        ambientR = 320.dp.toPx(),
        eqBrushH = eqBrushH,
        eqBrushV = eqBrushV,
        barThickness = 9.dp.toPx(),
        barMin = 5.dp.toPx(),
        barMax = 28.dp.toPx(),
        barMargin = style.cornerArc.toPx() + 10.dp.toPx(),
        barInset = 4.dp.toPx(),
        pathCore = Path(),
        pathOuter = Path(),
        pathInner = Path()
    )
}

// --- Minimal ---------------------------------------------------------------------------------

private class MinimalCache(
    val w: Float,
    val h: Float,
    val inset: Float,
    val cornerArc: Float,
    val baseColor: Color,
    val haloColor: Color,
    val highlightH: Brush,
    val highlightV: Brush,
    val glintColor: Color,
    val segment: Float,
    val lineWidth: Float,
    val highlightWidth: Float,
    val flowScale: Float,
    val eqBrushH: Brush,
    val eqBrushV: Brush,
    val barThickness: Float,
    val barMin: Float,
    val barMax: Float,
    val barMargin: Float,
    val barInset: Float,
    val waveAmp: Float,
    val waveFlowScale: Float,
    val coreThickness: Float,
    val outerThickness: Float,
    val innerThickness: Float,
    val coreColor: Color,
    val waveOuterH: Brush,
    val waveOuterV: Brush,
    val waveInnerH: Brush,
    val waveInnerV: Brush,
    val pathCore: Path,
    val pathOuter: Path,
    val pathInner: Path
) : VisualizerCache

private fun buildMinimalCache(
    style: VisualizerStyle,
    width: Float,
    height: Float,
    density: Density
): MinimalCache = with(density) {
    val w = width.coerceAtLeast(1f)
    val h = height.coerceAtLeast(1f)
    val segment = 170.dp.toPx()
    val highlightH = Brush.linearGradient(
        colors = listOf(
            Color.Transparent,
            style.secondary.copy(alpha = 0.95f),
            Color.Transparent
        ),
        start = Offset(0f, 0f),
        end = Offset(segment, 0f)
    )
    val highlightV = Brush.linearGradient(
        colors = listOf(
            Color.Transparent,
            style.secondary.copy(alpha = 0.95f),
            Color.Transparent
        ),
        start = Offset(0f, 0f),
        end = Offset(0f, segment)
    )

    val eqBrushH = Brush.linearGradient(
        colors = listOf(
            style.primary.copy(alpha = 0.95f),
            style.secondary.copy(alpha = 0.95f),
            style.accent.copy(alpha = 0.95f)
        ),
        start = Offset(0f, 0f),
        end = Offset(w, 0f)
    )
    val eqBrushV = Brush.linearGradient(
        colors = listOf(
            style.primary.copy(alpha = 0.95f),
            style.secondary.copy(alpha = 0.95f),
            style.accent.copy(alpha = 0.95f)
        ),
        start = Offset(0f, 0f),
        end = Offset(0f, h)
    )

    val waveOuterH = Brush.linearGradient(
        colors = listOf(
            Color.Transparent,
            style.primary.copy(alpha = 0.90f),
            style.secondary.copy(alpha = 0.95f),
            style.primary.copy(alpha = 0.90f),
            Color.Transparent
        ),
        start = Offset(0f, 0f),
        end = Offset(w, 0f)
    )
    val waveInnerH = Brush.linearGradient(
        colors = listOf(
            Color.Transparent,
            style.secondary.copy(alpha = 0.55f),
            style.accent.copy(alpha = 0.42f),
            style.secondary.copy(alpha = 0.55f),
            Color.Transparent
        ),
        start = Offset(0f, 0f),
        end = Offset(w, 0f)
    )
    val waveOuterV = Brush.linearGradient(
        colors = listOf(
            Color.Transparent,
            style.primary.copy(alpha = 0.90f),
            style.secondary.copy(alpha = 0.95f),
            style.primary.copy(alpha = 0.90f),
            Color.Transparent
        ),
        start = Offset(0f, 0f),
        end = Offset(0f, h)
    )
    val waveInnerV = Brush.linearGradient(
        colors = listOf(
            Color.Transparent,
            style.secondary.copy(alpha = 0.55f),
            style.accent.copy(alpha = 0.42f),
            style.secondary.copy(alpha = 0.55f),
            Color.Transparent
        ),
        start = Offset(0f, 0f),
        end = Offset(0f, h)
    )

    MinimalCache(
        w = w,
        h = h,
        inset = style.inset.toPx(),
        cornerArc = style.cornerArc.toPx(),
        baseColor = style.primary,
        haloColor = style.secondary,
        highlightH = highlightH,
        highlightV = highlightV,
        glintColor = style.accent,
        segment = segment,
        lineWidth = 2.6.dp.toPx(),
        highlightWidth = 4.4.dp.toPx(),
        flowScale = style.flowScale,
        eqBrushH = eqBrushH,
        eqBrushV = eqBrushV,
        barThickness = 3.dp.toPx(),
        barMin = 3.dp.toPx(),
        barMax = 18.dp.toPx(),
        barMargin = style.cornerArc.toPx() + 10.dp.toPx(),
        barInset = 3.dp.toPx(),
        waveAmp = 3.dp.toPx(),
        waveFlowScale = 0.55f,
        coreThickness = 2.8.dp.toPx(),
        outerThickness = 10.dp.toPx(),
        innerThickness = 26.dp.toPx(),
        coreColor = style.primary,
        waveOuterH = waveOuterH,
        waveOuterV = waveOuterV,
        waveInnerH = waveInnerH,
        waveInnerV = waveInnerV,
        pathCore = Path(),
        pathOuter = Path(),
        pathInner = Path()
    )
}

// ---------------------------------------------------------------------------------------------
// Drawing
// ---------------------------------------------------------------------------------------------

/** Aurora Glass — unchanged from the working implementation. */
private fun DrawScope.drawAurora(cache: AuroraCache, frame: EdgeFrame) {
    val i = frame.intensity
    val bass = frame.bass
    val mid = frame.mid
    val high = frame.high
    val w = cache.width
    val h = cache.height

    drawRect(
        brush = cache.bandTop,
        topLeft = Offset.Zero,
        size = Size(w, cache.edgeH),
        alpha = (0.30f + 0.40f * bass) * i
    )
    drawRect(
        brush = cache.bandBottom,
        topLeft = Offset(0f, h - cache.edgeH),
        size = Size(w, cache.edgeH),
        alpha = (0.25f + 0.35f * bass) * i
    )
    drawRect(
        brush = cache.bandLeft,
        topLeft = Offset.Zero,
        size = Size(cache.edgeV, h),
        alpha = (0.22f + 0.30f * bass) * i
    )
    drawRect(
        brush = cache.bandRight,
        topLeft = Offset(w - cache.edgeV, 0f),
        size = Size(cache.edgeV, h),
        alpha = (0.22f + 0.30f * bass) * i
    )

    val x = -w + frame.flow * 2f * w
    translate(left = x) {
        drawRect(
            brush = cache.flowH,
            topLeft = Offset.Zero,
            size = Size(w * 2f, 7.dp.toPx()),
            alpha = (0.35f + 0.45f * mid) * i
        )
        drawRect(
            brush = cache.flowH,
            topLeft = Offset(0f, h - 11.dp.toPx()),
            size = Size(w * 2f, 5.dp.toPx()),
            alpha = (0.25f + 0.35f * mid) * i
        )
    }

    val y = -h + ((frame.flow * 1.35f) % 1f) * 2f * h
    translate(top = y) {
        drawRect(
            brush = cache.flowV,
            topLeft = Offset.Zero,
            size = Size(5.dp.toPx(), h * 2f),
            alpha = (0.25f + 0.35f * mid) * i
        )
        drawRect(
            brush = cache.flowV,
            topLeft = Offset(w - 7.dp.toPx(), 0f),
            size = Size(5.dp.toPx(), h * 2f),
            alpha = (0.20f + 0.30f * mid) * i
        )
    }

    val cornerScale = 0.85f + 0.30f * bass
    val cornerAlpha = (0.35f + 0.45f * bass) * i
    scale(cornerScale, cornerScale, Offset.Zero) {
        drawCircle(cache.cornerTL, cache.cornerR, Offset.Zero, alpha = cornerAlpha)
    }
    scale(cornerScale, cornerScale, Offset(w, 0f)) {
        drawCircle(cache.cornerTR, cache.cornerR, Offset(w, 0f), alpha = cornerAlpha)
    }
    scale(cornerScale, cornerScale, Offset(0f, h)) {
        drawCircle(cache.cornerBL, cache.cornerR, Offset(0f, h), alpha = cornerAlpha)
    }
    scale(cornerScale, cornerScale, Offset(w, h)) {
        drawCircle(cache.cornerBR, cache.cornerR, Offset(w, h), alpha = cornerAlpha)
    }

    if (high > 0.04f) {
        val count = 7
        for (k in 0 until count) {
            val px = ((k / count.toFloat() + frame.flow * 0.9f) % 1f) * w
            val py = 3.dp.toPx() + (k % 2) * 4.dp.toPx()
            drawCircle(
                color = cache.shimmerColor.copy(alpha = 0.55f * high * i),
                radius = 1.4.dp.toPx(),
                center = Offset(px, py)
            )
        }
    }
}

/**
 * Clay — layered dimensional light:
 *   1. soft corner glows inset from the clipped display corners,
 *   2. a wide peach/lavender inner wave,
 *   3. a coral/peach outer wave,
 *   4. a thin deep-rose core line that guarantees visible definition.
 * The warm palette and rounded wave shapes keep it distinct from Aurora.
 */
private fun DrawScope.drawClay(cache: ClayCache, frame: EdgeFrame) {
    val i = frame.intensity
    val bass = frame.bass
    val energy = frame.energy
    val phase = frame.phase
    val w = cache.w
    val h = cache.h
    val inset = 2.dp.toPx()

    // 1. Corner glows, centered inside the display's rounded corners.
    val cornerScale = 0.90f + 0.20f * bass
    val cornerAlpha = (0.40f + 0.18f * energy) * i
    scale(cornerScale, cornerScale, Offset(cache.cornerInset, cache.cornerInset)) {
        drawCircle(cache.cornerTL, cache.cornerR, Offset(cache.cornerInset, cache.cornerInset), alpha = cornerAlpha)
    }
    scale(cornerScale, cornerScale, Offset(w - cache.cornerInset, cache.cornerInset)) {
        drawCircle(cache.cornerTR, cache.cornerR, Offset(w - cache.cornerInset, cache.cornerInset), alpha = cornerAlpha)
    }
    scale(cornerScale, cornerScale, Offset(cache.cornerInset, h - cache.cornerInset)) {
        drawCircle(cache.cornerBL, cache.cornerR, Offset(cache.cornerInset, h - cache.cornerInset), alpha = cornerAlpha)
    }
    scale(cornerScale, cornerScale, Offset(w - cache.cornerInset, h - cache.cornerInset)) {
        drawCircle(cache.cornerBR, cache.cornerR, Offset(w - cache.cornerInset, h - cache.cornerInset), alpha = cornerAlpha)
    }

    // 2. Soft top ambient wash for depth.
    drawCircle(
        brush = cache.ambient,
        radius = cache.ambientR * (0.95f + 0.08f * sin(phase * 0.7f)),
        center = Offset(w / 2f, 0f),
        alpha = (0.10f + 0.06f * energy) * i
    )

    val amp = cache.waveAmp * (0.6f + 0.9f * bass)
    val innerAlpha = (0.12f + 0.08f * energy) * i
    val outerAlpha = (0.30f + 0.16f * energy) * i
    val coreAlpha = (0.52f + 0.14f * bass) * i
    val p = phase * cache.flowScale

    // 3. Wide inner wave (peach/lavender).
    buildHorizontalWave(cache.pathInner, w, inset, amp, cache.innerThickness, p + PI.toFloat(), invert = false)
    drawPath(cache.pathInner, cache.innerBrushH, alpha = innerAlpha)
    buildHorizontalWave(cache.pathInner, w, h - inset, amp, cache.innerThickness, p + PI.toFloat(), invert = true)
    drawPath(cache.pathInner, cache.innerBrushH, alpha = innerAlpha)
    buildVerticalWave(cache.pathInner, h, inset, amp, cache.innerThickness, p + PI.toFloat() / 2f, invert = false)
    drawPath(cache.pathInner, cache.innerBrushV, alpha = innerAlpha)
    buildVerticalWave(cache.pathInner, h, w - inset, amp, cache.innerThickness, p + 3f * PI.toFloat() / 2f, invert = true)
    drawPath(cache.pathInner, cache.innerBrushV, alpha = innerAlpha)

    // 4. Coral/peach outer wave.
    buildHorizontalWave(cache.pathOuter, w, inset, amp, cache.outerThickness, p, invert = false)
    drawPath(cache.pathOuter, cache.outerBrushH, alpha = outerAlpha)
    buildHorizontalWave(cache.pathOuter, w, h - inset, amp, cache.outerThickness, p, invert = true)
    drawPath(cache.pathOuter, cache.outerBrushH, alpha = outerAlpha)
    buildVerticalWave(cache.pathOuter, h, inset, amp, cache.outerThickness, p + PI.toFloat() / 2f, invert = false)
    drawPath(cache.pathOuter, cache.outerBrushV, alpha = outerAlpha)
    buildVerticalWave(cache.pathOuter, h, w - inset, amp, cache.outerThickness, p + 3f * PI.toFloat() / 2f, invert = true)
    drawPath(cache.pathOuter, cache.outerBrushV, alpha = outerAlpha)

    // 5. Deep-rose core line: the visibility guarantee.
    buildHorizontalWave(cache.pathCore, w, inset, amp, cache.coreThickness, p, invert = false)
    drawPath(cache.pathCore, color = cache.coreColor, alpha = coreAlpha)
    buildHorizontalWave(cache.pathCore, w, h - inset, amp, cache.coreThickness, p, invert = true)
    drawPath(cache.pathCore, color = cache.coreColor, alpha = coreAlpha)
    buildVerticalWave(cache.pathCore, h, inset, amp, cache.coreThickness, p + PI.toFloat() / 2f, invert = false)
    drawPath(cache.pathCore, color = cache.coreColor, alpha = coreAlpha)
    buildVerticalWave(cache.pathCore, h, w - inset, amp, cache.coreThickness, p + 3f * PI.toFloat() / 2f, invert = true)
    drawPath(cache.pathCore, color = cache.coreColor, alpha = coreAlpha)

}

/**
 * Minimal — a thin rounded contour that follows the screen's corners, so all four edges
 * are always visible. Rose highlights travel along the straight sections and a tiny cyan
 * glint marks high frequencies.
 */
private fun DrawScope.drawMinimal(cache: MinimalCache, frame: EdgeFrame) {
    val i = frame.intensity
    val bass = frame.bass
    val mid = frame.mid
    val high = frame.high
    val energy = frame.energy
    val w = cache.w
    val h = cache.h
    val inset = cache.inset
    val line = cache.lineWidth * (0.90f + 0.35f * bass)

    // Always-visible base contour.
    val baseAlpha = (0.20f + 0.06f * energy) * i
    drawRoundRect(
        color = cache.baseColor.copy(alpha = baseAlpha),
        topLeft = Offset(inset, inset),
        size = Size(w - 2f * inset, h - 2f * inset),
        cornerRadius = CornerRadius(cache.cornerArc),
        style = Stroke(width = line, cap = StrokeCap.Round)
    )

    // Soft inner halo: presence without bloom.
    val haloInset = inset + 6.dp.toPx()
    drawRoundRect(
        color = cache.haloColor.copy(alpha = (0.04f + 0.03f * energy) * i),
        topLeft = Offset(haloInset, haloInset),
        size = Size(w - 2f * haloInset, h - 2f * haloInset),
        cornerRadius = CornerRadius((cache.cornerArc - 6.dp.toPx()).coerceAtLeast(1f)),
        style = Stroke(width = 9.dp.toPx(), cap = StrokeCap.Round)
    )

    // Flowing edge waves, the same language as Aurora, in deep wine + rose so they read
    // clearly on the pale Minimal background.
    val phase = frame.phase
    val amp = cache.waveAmp * (0.6f + 0.9f * bass)
    val innerAlpha = (0.10f + 0.06f * energy) * i
    val outerAlpha = (0.30f + 0.14f * energy) * i
    val coreAlpha = (0.50f + 0.14f * bass) * i
    val p = phase * cache.waveFlowScale

    buildHorizontalWave(cache.pathInner, w, inset, amp, cache.innerThickness, p + PI.toFloat(), invert = false)
    drawPath(cache.pathInner, cache.waveInnerH, alpha = innerAlpha)
    buildHorizontalWave(cache.pathInner, w, h - inset, amp, cache.innerThickness, p + PI.toFloat(), invert = true)
    drawPath(cache.pathInner, cache.waveInnerH, alpha = innerAlpha)
    buildVerticalWave(cache.pathInner, h, inset, amp, cache.innerThickness, p + PI.toFloat() / 2f, invert = false)
    drawPath(cache.pathInner, cache.waveInnerV, alpha = innerAlpha)
    buildVerticalWave(cache.pathInner, h, w - inset, amp, cache.innerThickness, p + 3f * PI.toFloat() / 2f, invert = true)
    drawPath(cache.pathInner, cache.waveInnerV, alpha = innerAlpha)

    buildHorizontalWave(cache.pathOuter, w, inset, amp, cache.outerThickness, p, invert = false)
    drawPath(cache.pathOuter, cache.waveOuterH, alpha = outerAlpha)
    buildHorizontalWave(cache.pathOuter, w, h - inset, amp, cache.outerThickness, p, invert = true)
    drawPath(cache.pathOuter, cache.waveOuterH, alpha = outerAlpha)
    buildVerticalWave(cache.pathOuter, h, inset, amp, cache.outerThickness, p + PI.toFloat() / 2f, invert = false)
    drawPath(cache.pathOuter, cache.waveOuterV, alpha = outerAlpha)
    buildVerticalWave(cache.pathOuter, h, w - inset, amp, cache.outerThickness, p + 3f * PI.toFloat() / 2f, invert = true)
    drawPath(cache.pathOuter, cache.waveOuterV, alpha = outerAlpha)

    buildHorizontalWave(cache.pathCore, w, inset, amp, cache.coreThickness, p, invert = false)
    drawPath(cache.pathCore, color = cache.coreColor, alpha = coreAlpha)
    buildHorizontalWave(cache.pathCore, w, h - inset, amp, cache.coreThickness, p, invert = true)
    drawPath(cache.pathCore, color = cache.coreColor, alpha = coreAlpha)
    buildVerticalWave(cache.pathCore, h, inset, amp, cache.coreThickness, p + PI.toFloat() / 2f, invert = false)
    drawPath(cache.pathCore, color = cache.coreColor, alpha = coreAlpha)
    buildVerticalWave(cache.pathCore, h, w - inset, amp, cache.coreThickness, p + 3f * PI.toFloat() / 2f, invert = true)
    drawPath(cache.pathCore, color = cache.coreColor, alpha = coreAlpha)

    val travel = (frame.flow * cache.flowScale) % 1f
    val seg = cache.segment
    val yTop = inset + line / 2f
    val yBottom = h - inset - line / 2f
    val xLeft = inset + line / 2f
    val xRight = w - inset - line / 2f
    val hiAlpha = (0.22f + 0.20f * mid) * i
    val hiAlphaDim = hiAlpha * 0.82f

    translate(left = travel * (w + seg) - seg) {
        drawLine(
            brush = cache.highlightH,
            start = Offset(0f, yTop),
            end = Offset(seg, yTop),
            strokeWidth = cache.highlightWidth,
            cap = StrokeCap.Round,
            alpha = hiAlpha
        )
    }
    translate(left = (1f - travel) * (w + seg) - seg) {
        drawLine(
            brush = cache.highlightH,
            start = Offset(0f, yBottom),
            end = Offset(seg, yBottom),
            strokeWidth = cache.highlightWidth,
            cap = StrokeCap.Round,
            alpha = hiAlphaDim
        )
    }
    translate(top = travel * (h + seg) - seg) {
        drawLine(
            brush = cache.highlightV,
            start = Offset(xLeft, 0f),
            end = Offset(xLeft, seg),
            strokeWidth = cache.highlightWidth,
            cap = StrokeCap.Round,
            alpha = hiAlphaDim
        )
    }
    translate(top = (1f - travel) * (h + seg) - seg) {
        drawLine(
            brush = cache.highlightV,
            start = Offset(xRight, 0f),
            end = Offset(xRight, seg),
            strokeWidth = cache.highlightWidth,
            cap = StrokeCap.Round,
            alpha = hiAlpha
        )
    }

    if (high > 0.06f) {
        val g = (0.45f + 0.35f * high) * i
        val topLead = (travel * (w + seg)).coerceIn(inset, w - inset)
        val bottomLead = ((1f - travel) * (w + seg)).coerceIn(inset, w - inset)
        val leftLead = (travel * (h + seg)).coerceIn(inset, h - inset)
        val rightLead = ((1f - travel) * (h + seg)).coerceIn(inset, h - inset)
        drawCircle(cache.glintColor.copy(alpha = g), radius = 1.6.dp.toPx(), center = Offset(topLead, yTop))
        drawCircle(cache.glintColor.copy(alpha = g * 0.8f), radius = 1.4.dp.toPx(), center = Offset(bottomLead, yBottom))
        drawCircle(cache.glintColor.copy(alpha = g * 0.8f), radius = 1.4.dp.toPx(), center = Offset(xLeft, leftLead))
        drawCircle(cache.glintColor.copy(alpha = g), radius = 1.6.dp.toPx(), center = Offset(xRight, rightLead))
    }
}

// ---------------------------------------------------------------------------------------------
// Equalizer bars (shared by Clay + Minimal; no per-frame allocation)
// ---------------------------------------------------------------------------------------------

/**
 * Draws [count] rounded EQ bars evenly along one edge, interpolating the 16 smoothed FFT bands
 * so short screens and tall screens both read as a dense, musical equalizer.
 *
 * @param horizontal true for the top/bottom edges (bars grow vertically), false for left/right.
 * @param base coordinate of the anchored (round-cap centre) end of every bar.
 * @param direction +1 grows down/right, -1 grows up/left.
 */
private fun DrawScope.drawBars(
    levels: FloatArray,
    count: Int,
    horizontal: Boolean,
    length: Float,
    margin: Float,
    base: Float,
    direction: Float,
    thickness: Float,
    minLen: Float,
    maxLen: Float,
    brush: Brush,
    alpha: Float,
    glow: Boolean
) {
    if (count < 2 || levels.isEmpty() || alpha <= 0f) return
    val start = margin
    val end = length - margin
    if (end <= start) return
    val step = (end - start) / (count - 1)
    val lastLevel = levels.lastIndex
    for (i in 0 until count) {
        val t = i.toFloat() / (count - 1) * lastLevel
        val a = t.toInt().coerceIn(0, lastLevel)
        val b = (a + 1).coerceAtMost(lastLevel)
        val f = t - a
        val level = (levels[a] * (1f - f) + levels[b] * f).coerceIn(0f, 1f)
        val len = minLen + (maxLen - minLen) * level
        val pos = start + i * step
        val x0: Float
        val y0: Float
        val x1: Float
        val y1: Float
        if (horizontal) {
            x0 = pos
            y0 = base
            x1 = pos
            y1 = base + direction * len
        } else {
            x0 = base
            y0 = pos
            x1 = base + direction * len
            y1 = pos
        }
        if (glow) {
            drawLine(
                brush = brush,
                start = Offset(x0, y0),
                end = Offset(x1, y1),
                strokeWidth = thickness * 2.4f,
                cap = StrokeCap.Round,
                alpha = alpha * 0.20f
            )
        }
        drawLine(
            brush = brush,
            start = Offset(x0, y0),
            end = Offset(x1, y1),
            strokeWidth = thickness,
            cap = StrokeCap.Round,
            alpha = alpha
        )
    }
}

// ---------------------------------------------------------------------------------------------
// Wave path builders (reused Path objects, no per-frame allocation)
// ---------------------------------------------------------------------------------------------

private fun buildHorizontalWave(
    path: Path,
    length: Float,
    baseY: Float,
    amplitude: Float,
    thickness: Float,
    phase: Float,
    invert: Boolean
) {
    path.reset()
    // 18 segments is visually smooth at phone widths and cuts ~20% of the per-frame
    // sin/lineTo work across the 12 wave paths.
    val steps = 18
    val sign = if (invert) -1f else 1f
    for (i in 0..steps) {
        val t = i / steps.toFloat()
        val x = t * length
        val y = baseY + waveOffset(t, phase) * amplitude
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    for (i in steps downTo 0) {
        val t = i / steps.toFloat()
        val x = t * length
        val y = baseY + waveOffset(t, phase) * amplitude + sign * thickness
        path.lineTo(x, y)
    }
    path.close()
}

private fun buildVerticalWave(
    path: Path,
    length: Float,
    baseX: Float,
    amplitude: Float,
    thickness: Float,
    phase: Float,
    invert: Boolean
) {
    path.reset()
    // 18 segments is visually smooth at phone widths and cuts ~20% of the per-frame
    // sin/lineTo work across the 12 wave paths.
    val steps = 18
    val sign = if (invert) -1f else 1f
    for (i in 0..steps) {
        val t = i / steps.toFloat()
        val y = t * length
        val x = baseX + waveOffset(t, phase) * amplitude
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    for (i in steps downTo 0) {
        val t = i / steps.toFloat()
        val y = t * length
        val x = baseX + waveOffset(t, phase) * amplitude + sign * thickness
        path.lineTo(x, y)
    }
    path.close()
}

/** Two incommensurate sines keep the wave organic instead of a repeating loop. */
private fun waveOffset(t: Float, phase: Float): Float =
    sin(t * 1.15f * TWO_PI + phase) * 0.7f +
        sin(t * 2.35f * TWO_PI - phase * 1.3f) * 0.3f
