package app.ghostly.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.Vertices
import androidx.compose.ui.graphics.VertexMode
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.ghostly.ui.theme.Ghost
import app.ghostly.ui.theme.LocalDesign
import app.ghostly.ui.theme.LocalReduceMotion
import app.ghostly.ui.theme.Motion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

/*
 * «Ночь и свет»: the whole app is one night over the sea, filmed by one camera, and colour means protection.
 * While the VPN is off the world is grey: a cold moon shooting rays, its path on the water, the ghost asleep
 * over its reflection. When the tunnel comes up colour spreads out of the ghost: an aurora lights the sky,
 * fireflies wake up, and the water mirrors it all.
 *
 * Every page is a shot of that same world. [nightSky] says where the page wants the horizon and how the
 * camera stands (turned by `yaw`, pulled back by `zoom`); [nightGhost] gives the ghost its box. Both are kept
 * per page key, so a page that is leaving, or a copy drawn beneath during predictive back, can't take them
 * over. On a page change the camera moves: the ghost flies to its new place, the horizon slides, and the far
 * things (stars, moon, aurora, islands) pan and shrink with depth.
 *
 * Nothing is blurred at draw time. The aurora is painted at a few pixels per strip into a small offscreen
 * picture about 30 times a second and stretched with bilinear filtering (soft for free; the same picture,
 * flipped, is its reflection); crisp rays, stars and glows are thin shapes and radial falloffs with cached
 * gradients. The scene draws on its own layer, so its ticking never redraws the interface above it.
 */

/** What the scene draws, and where; one per app ([LocalNight]). */
@Stable
class NightState {
    /** The page on screen (a tab, the first screen…): whose anchors the camera follows. */
    var page: Any by mutableStateOf(Unit)

    // Plain maps on purpose: pages report their anchors on every scroll frame (up to the monitor's 300 Hz),
    // and a snapshot map would redraw the whole night that often. The scene reads them on its own ~60 Hz
    // ambient tick instead.
    internal val ghosts = HashMap<Any, Rect>()
    internal val skies = HashMap<Any, SkyAnchor>()
    internal val rig = GhostRig()

    /** Last pointer position in root pixels while it is over the window (a mouse, or a finger that is down). */
    // Plain too: the mouse moves at the monitor's rate; the eyes catch up on the scene's own tick.
    internal var pointer: Offset? = null
    internal var mouse = false

    internal var energySource: State<Float> = mutableFloatStateOf(0f)

    /** 0 = the grey night, 1 = full colour. Animated: read it while drawing, not in composition. */
    val energy: Float get() = energySource.value
}

/** A page's shot: where the horizon is (root px) and how the camera stands. */
internal class SkyAnchor(val horizon: Float, val yaw: Float, val zoom: Float)

val LocalNight = staticCompositionLocalOf { NightState() }

/**
 * False inside a page that is leaving: only the page on screen (or on its way in) tells the scene where the
 * horizon and the ghost are. Two pages of one tab (Settings and its sub-pages) answer under the same key, and a
 * leaving one used to fight the arriving one for it, frame after frame.
 */
val LocalAnchorsActive = androidx.compose.runtime.compositionLocalOf { true }

/** The ghost's moods that pages and taps drive; the scene reads them while drawing. */
@Stable
internal class GhostRig {
    val squish = Animatable(0f)
    val waveR = Animatable(0f)
    val waveL = Animatable(0f)
    var expr by mutableStateOf(GhostExpr.NONE)
    var hover by mutableStateOf(false)
    var pressed by mutableStateOf(false)

    /** One hand (or both) up for a wave. */
    fun greet(scope: CoroutineScope, both: Boolean, holdMs: Long) {
        scope.launch {
            waveR.animateTo(1f, spring(dampingRatio = 0.55f, stiffness = 220f))
            delay(holdMs)
            waveR.animateTo(0f, tween(450, easing = Motion.Ease))
        }
        if (both) scope.launch {
            waveL.animateTo(1f, spring(dampingRatio = 0.55f, stiffness = 200f))
            delay(holdMs)
            waveL.animateTo(0f, tween(450, easing = Motion.Ease))
        }
    }

    /** A tap: the ghost squishes, waves and pulls a face for a moment. */
    fun poke(scope: CoroutineScope, reduce: Boolean) {
        if (!reduce) greet(scope, both = false, holdMs = 900)
        expr = listOf(GhostExpr.GIGGLE, GhostExpr.WINK, GhostExpr.SURPRISED).random()
        scope.launch {
            squish.snapTo(1f)
            squish.animateTo(0f, spring(dampingRatio = 0.3f, stiffness = 300f))
        }
        scope.launch {
            delay(900)
            expr = GhostExpr.NONE
        }
    }
}

private fun LayoutCoordinates.rootRect(): Rect = findRootCoordinates().localBoundingBoxOf(this, clipBounds = false)

/**
 * Marks the part of a page above the horizon: its bottom edge is where the sky meets the water.
 * [yaw] turns the camera (in screen widths, far things pan by it), [zoom] < 1 pulls it back.
 */
fun Modifier.nightSky(key: Any, yaw: Float = 0f, zoom: Float = 1f): Modifier = composed {
    val night = LocalNight.current
    if (!LocalAnchorsActive.current) this
    else onGloballyPositioned {
        val bottom = it.rootRect().bottom
        val old = night.skies[key]
        if (old == null || old.horizon != bottom || old.yaw != yaw || old.zoom != zoom) night.skies[key] = SkyAnchor(bottom, yaw, zoom)
    }
}

/**
 * The ghost's box on a page: the scene draws the ghost here. [onTap] (spoken as [label]) makes it a button;
 * a tap always makes it giggle.
 */
fun Modifier.nightGhost(key: Any, label: String? = null, onTap: (() -> Unit)? = null): Modifier = composed {
    val night = LocalNight.current
    val reduce = LocalReduceMotion.current
    val scope = rememberCoroutineScope()
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val mine = night.page == key
    val active = LocalAnchorsActive.current
    LaunchedEffect(hovered, pressed, mine) {
        if (mine) {
            night.rig.hover = hovered
            night.rig.pressed = pressed
        }
    }
    (if (active) this.onGloballyPositioned {
        val r = it.rootRect()
        if (night.ghosts[key] != r) night.ghosts[key] = r
    } else this)
        .semantics {
            if (label != null) {
                contentDescription = label
                role = Role.Button
            }
        }
        .pointerHoverIcon(PointerIcon.Hand)
        .hoverSound()
        .clickable(interaction, null) {
            onTap?.invoke()
            night.rig.poke(scope, reduce)
        }
}

/**
 * Grey while unprotected, full colour once the tunnel is up (flags and other pictures on the home screen).
 * [floor] keeps some colour in the grey night.
 */
fun Modifier.nightColor(floor: Float = 0f): Modifier = composed {
    val night = LocalNight.current
    val paint = remember { Paint() }
    val matrix = remember { ColorMatrix() }
    drawWithContent {
        val sat = (floor + (1f - floor) * night.energy).coerceIn(0f, 1f)
        if (sat >= 0.995f) {
            drawContent()
        } else {
            matrix.setToSaturation(sat)
            paint.colorFilter = ColorFilter.colorMatrix(matrix)
            drawContext.canvas.saveLayer(Rect(Offset.Zero, size), paint)
            drawContent()
            drawContext.canvas.restore()
        }
    }
}

// ============================================================================ palette

/** Hue of [c] in degrees, or [fallback] for a grey. */
private fun hueOf(c: Color, fallback: Float): Float {
    val mx = max(c.red, max(c.green, c.blue))
    val mn = min(c.red, min(c.green, c.blue))
    val d = mx - mn
    if (d < 0.04f) return fallback
    val h = when (mx) {
        c.red -> 60f * (((c.green - c.blue) / d) % 6f)
        c.green -> 60f * ((c.blue - c.red) / d + 2f)
        else -> 60f * ((c.red - c.green) / d + 4f)
    }
    return (h + 360f) % 360f
}

private fun hsv(h: Float, s: Float, v: Float, a: Float = 1f): Color =
    Color.hsv(((h % 360f) + 360f) % 360f, s.coerceIn(0f, 1f), v.coerceIn(0f, 1f), a.coerceIn(0f, 1f))

/** [from] towards [to] by [t] along the shorter way round the colour wheel. */
private fun lerpHue(from: Float, to: Float, t: Float): Float {
    var d = (to - from) % 360f
    if (d > 180f) d -= 360f
    if (d < -180f) d += 360f
    return from + d * t
}

/**
 * The colours of the protected night, all from the user's accent: the sky leans to it from deep navy, the
 * aurora is the accent with a warmer and a colder curtain beside it (violet → magenta and cyan by default,
 * mint → cyan and green, rose → orange and purple).
 */
private class NightPalette(accent: Color) {
    val hue = hueOf(accent, 254f)
    private val skyHue = lerpHue(244f, hue, 0.35f)
    val skyTop = hsv(skyHue, 0.77f, 0.10f)
    val skyMid = hsv(skyHue, 0.73f, 0.17f)
    val skyHorizon = hsv(skyHue + 3f, 0.70f, 0.26f)
    val waterTop = hsv(skyHue + 2f, 0.72f, 0.125f)
    val waterBottom = hsv(skyHue + 2f, 0.75f, 0.03f)
    val island = hsv(skyHue, 0.62f, 0.085f)

    /** Light of the horizon line, ripples, rays and fireflies. */
    val light = hsv(hue, 0.20f, 1f)
    val halo = hsv(hue, 0.47f, 1f)
    val ghostTone = hsv(hue, 0.38f, 1f)

    // Aurora curtains, bottom-lit: a soft fade below the lower edge, the bright edge, mid colour, a faint top.
    private fun curtain(dh0: Float, s0: Float, dh1: Float, s1: Float, dh2: Float, s2: Float, v2: Float, peak: Float) =
        Brush.verticalGradient(
            0f to hsv(hue + dh2, s2, v2, 0f),
            0.40f to hsv(hue + dh2, s2, v2, 0.16f * peak),
            0.70f to hsv(hue + dh1, s1, 1f, 0.50f * peak),
            0.925f to hsv(hue + dh0, s0, 1f, 0.86f * peak),
            1f to hsv(hue + dh0, s0, 1f, 0f),
            startY = 0f, endY = 1f,
        )
    val main = curtain(0f, 0.35f, 0f, 0.60f, -5f, 0.75f, 0.94f, 1f)
    val warm = curtain(38f, 0.39f, 22f, 0.64f, 18f, 0.76f, 1f, 0.9f)
    val cold = curtain(-58f, 0.44f, -45f, 0.71f, -29f, 0.77f, 1f, 0.82f)
}

// The grey night.
private val OFF_SKY_TOP = Color(0xFF08090C)
private val OFF_SKY_MID = Color(0xFF0E1015)
private val OFF_SKY_HORIZON = Color(0xFF171A21)
private val OFF_WATER_TOP = Color(0xFF0A0B0E)
private val OFF_WATER_BOTTOM = Color(0xFF040406)
private val OFF_ISLAND = Color(0xFF0B0C10)
private val OFF_LIGHT = Color(0xFFC3C9D6)
private val OFF_HALO = Color(0xFFC8CCD8)
private val MOON = Color(0xFFD9DFEB)
private val MOONLIGHT = Color(0xFFDFE5F2)
private val OFF_GHOST = Color(0xFFB3B8C4)

/**
 * The camera's travel between shots: it eases out of one station, flies, and settles into the next. Pages
 * ride the same curve over the same time (see `travel` in App.kt), so the interface moves with the world.
 */
val TRAVEL = CubicBezierEasing(0.45f, 0f, 0.2f, 1f)
const val TRAVEL_MS = 950

// ============================================================================ the world

/**
 * One aurora curtain in world space: x in screen widths at yaw 0, heights as parts of the sky's height.
 * [palette] picks its colours.
 */
private class Curtain(
    val x0: Float, val x1: Float, val lift: Float, val height: Float, val amp: Float,
    val seed: Float, val alpha: Float, val rays: Boolean, val pick: (NightPalette) -> Brush,
) {
    /** Lower edge: a slow double wave travelling along the curtain (−1..1). */
    fun edge(xw: Float, ph1: Float, ph2: Float): Float =
        sin(TAU * (xw * 1.3f + seed + ph1)) * 0.6f + sin(TAU * (xw * 2.7f - ph2) + seed * 7f) * 0.4f

    /** 0 at the curtain's ends, 1 inside. */
    fun envelope(xw: Float): Float {
        val f = (xw - x0) / (x1 - x0)
        return smooth(f / 0.2f) * smooth((1f - f) / 0.2f)
    }
}

// Back to front. Wide enough for every page's yaw (the camera turns up to about half a screen).
private val CURTAINS: List<Curtain> = listOf(
    Curtain(-0.15f, 0.52f, 0.33f, 0.64f, 0.05f, 0.17f, 0.62f, false) { it.cold },
    Curtain(1.30f, 2.05f, 0.31f, 0.60f, 0.05f, 0.29f, 0.60f, false) { it.cold },
    Curtain(0.36f, 1.12f, 0.34f, 0.62f, 0.06f, 0.61f, 0.80f, false) { it.warm },
    Curtain(-0.75f, -0.02f, 0.32f, 0.60f, 0.06f, 0.47f, 0.70f, false) { it.warm },
    Curtain(-0.06f, 1.06f, 0.22f, 0.74f, 0.07f, 0.38f, 0.95f, true) { it.main },
    Curtain(0.98f, 1.95f, 0.25f, 0.70f, 0.07f, 0.83f, 0.85f, true) { it.main },
    Curtain(1.95f, 2.75f, 0.33f, 0.62f, 0.06f, 0.11f, 0.78f, false) { it.warm },
    Curtain(2.45f, 3.20f, 0.31f, 0.64f, 0.05f, 0.71f, 0.62f, false) { it.cold },
    Curtain(1.85f, 3.05f, 0.23f, 0.72f, 0.07f, 0.53f, 0.92f, true) { it.main },
).let { base ->
    // The first screen's trio (cold, warm, main) again further to the left and right: the camera visits up to four
    // screens along the sea, and a zoomed-out page shows beyond its own.
    val trio = listOf(base[0], base[2], base[4])
    base + listOf(-1.9f, 3.45f, 4.5f).flatMapIndexed { i, s ->
        trio.map { c -> Curtain(c.x0 + s, c.x1 + s, c.lift, c.height, c.amp, c.seed + 0.13f * (i + 1), c.alpha, c.rays, c.pick) }
    }
}

/** How far things slide as the camera moves sideways (`yaw`): the farther, the less. */
private const val DEPTH_STARS = 0.22f
private const val DEPTH_MOON = 0.3f
private const val DEPTH_AURORA = 0.5f
private const val AURORA_PAD = 0.4f
private const val DEPTH_FAR_ISLES = 0.78f
private const val DEPTH_NEAR_ISLES = 1f

/** Stars on a tile 1.7 screens wide (it repeats as the camera turns); y is height above the horizon. */
private class Star(val x: Float, val y: Float, val r: Float, val tw: Float, val speed: Int, val glint: Boolean)

private const val STAR_TILE = 1.7f
private val STARS: List<Star> = Random(11).let { r ->
    List(78) { i -> Star(r.nextFloat() * STAR_TILE, 0.05f + r.nextFloat() * 0.97f, 0.5f + r.nextFloat() * 0.85f, r.nextFloat(), 2 + r.nextInt(3), i % 19 == 4) }
}

/** Crisp rays along the front curtains: world x, width (dp), height share, phase. */
private class Ray(val curtain: Curtain, val x: Float, val width: Float, val tall: Float, val ph: Float) {
    val envelope = curtain.envelope(x)
}

private val RAYS: List<Ray> = Random(5).let { r ->
    CURTAINS.filter { it.rays }.flatMap { cu ->
        val n = ((cu.x1 - cu.x0) * 22f).toInt()
        List(n) { j -> Ray(cu, cu.x0 + (j + 0.25f + r.nextFloat() * 0.5f) / n * (cu.x1 - cu.x0), 1f + r.nextFloat() * 1.4f, 0.42f + r.nextFloat() * 0.3f, r.nextFloat()) }
    }
}

/** Islands on the horizon: world x of the centre, half width (screen widths), height (sky heights). */
private val FAR_ISLES = floatArrayOf(
    0.16f, 0.11f, 0.020f, 1.02f, 0.17f, 0.030f, 1.55f, 0.14f, 0.024f, -0.42f, 0.16f, 0.026f,
    2.05f, 0.15f, 0.028f, 2.62f, 0.12f, 0.022f, 3.2f, 0.18f, 0.03f,
)
private val NEAR_ISLES = floatArrayOf(
    -0.04f, 0.15f, 0.036f, 0.9f, 0.09f, 0.022f, 1.32f, 0.19f, 0.042f, 1.9f, 0.12f, 0.03f,
    2.4f, 0.16f, 0.038f, 2.95f, 0.1f, 0.026f, 3.45f, 0.2f, 0.044f, 4.0f, 0.13f, 0.032f,
)

/** The Milky Way's fine stars in the band's own frame: along (0..1), across (-1..1, thick in the middle), brightness, phase. */
private val MILKY: List<FloatArray> = Random(41).let { r ->
    List(110) {
        val across = (r.nextFloat() + r.nextFloat() + r.nextFloat() - 1.5f) / 1.5f
        floatArrayOf(r.nextFloat(), across, r.nextFloat() * (1f - 0.5f * kotlin.math.abs(across)), r.nextFloat())
    }
}

/** Fireflies around the ghost, in ghost sizes from its centre. */
private val FIREFLIES = floatArrayOf(
    -0.35f, -0.16f, 0.46f, -0.26f, 0.57f, 0.22f, -0.47f, 0.33f, 0.24f, -0.46f,
    -0.16f, 0.59f, 0.71f, -0.04f, -0.59f, 0.03f, 0.37f, 0.67f, -0.08f, -0.62f,
)

/**
 * Snowflakes in three depths: 0 = far (falls into the sea at the horizon), 1 = middle, 2 = near (in front of
 * the ghost, few and soft). Each: x on a tile (it repeats as the camera turns), fall phase, fall time (ms per
 * screen), size (dp), sway time (ms), sway width (dp), sway phase. 2.5× the default count, for design.json `snow`.
 */
private class Flake(val x: Float, val ph: Float, val fallMs: Long, val r: Float, val swayMs: Long, val sway: Float, val swayPh: Float, val spin: Float)

/** A six-armed snow crystal (white, branched), drawn once into a picture; flakes are stamps of it, rotated. */
private fun snowCrystal(px: Int): ImageBitmap {
    val img = ImageBitmap(px, px)
    androidx.compose.ui.graphics.drawscope.CanvasDrawScope().draw(
        androidx.compose.ui.unit.Density(1f), androidx.compose.ui.unit.LayoutDirection.Ltr,
        androidx.compose.ui.graphics.Canvas(img), Size(px.toFloat(), px.toFloat()),
    ) {
        val c = Offset(px / 2f, px / 2f)
        val r = px * 0.36f
        val stroke = (px * 0.045f).coerceAtLeast(1f)
        val ink = Color.White.copy(alpha = 0.96f)
        // a faint glow under the arms
        drawCircle(Brush.radialGradient(listOf(Color(0x55C8BEFF), Color.Transparent), c, px * 0.5f), px * 0.5f, c)
        for (k in 0 until 6) {
            rotate(k * 60f, c) {
                drawLine(ink, c, Offset(c.x, c.y - r), stroke, StrokeCap.Round)
                for ((b, len) in listOf(0.42f to 0.3f, 0.68f to 0.22f)) {
                    val y = c.y - r * b
                    val l = r * len
                    drawLine(ink, Offset(c.x, y), Offset(c.x - l * 0.8f, y - l * 0.75f), stroke * 0.85f, StrokeCap.Round)
                    drawLine(ink, Offset(c.x, y), Offset(c.x + l * 0.8f, y - l * 0.75f), stroke * 0.85f, StrokeCap.Round)
                }
            }
        }
        drawCircle(ink, r * 0.12f, c)
    }
    return img
}

private const val SNOW_TILE = 1.6f
private val SNOW_COUNT = intArrayOf(58, 30, 10)
private val SNOW_DEPTH = floatArrayOf(0.35f, 0.7f, 1.25f)
private val SNOW: List<List<Flake>> = Random(97).let { rnd ->
    List(3) { layer ->
        List((SNOW_COUNT[layer] * 2.5f).toInt()) {
            // Real snow pace: far flakes reach the horizon in ~10 s, near ones cross the screen in ~5 s.
            val (fall, size) = when (layer) {
                0 -> (9_000L + rnd.nextLong(3_500)) to (1.4f + rnd.nextFloat() * 0.8f)
                1 -> (7_000L + rnd.nextLong(2_200)) to (5.5f + rnd.nextFloat() * 2f)
                else -> (4_600L + rnd.nextLong(1_600)) to (9.5f + rnd.nextFloat() * 3.5f)
            }
            Flake(rnd.nextFloat() * SNOW_TILE, rnd.nextFloat(), fall, size, 3_500L + rnd.nextLong(4_000),
                (4f + rnd.nextFloat() * 10f) * (1f + layer * 0.6f), rnd.nextFloat(), (rnd.nextFloat() - 0.5f) * 70f)
        }
    }
}

/** The moon's rays: angle (deg), length and width factors. */
private val MOON_RAYS: List<FloatArray> = Random(23).let { r ->
    List(11) { i -> floatArrayOf(i * 360f / 11f + r.nextFloat() * 14f, 0.55f + r.nextFloat() * 0.6f, 0.6f + r.nextFloat() * 0.8f, r.nextFloat()) }
}

// ---- the real day (see SkyClock.kt): daylight colours, the low sun's warm light, an overcast sky.
private val DAY_SKY_TOP = Color(0xFF3F7CC4)
private val DAY_SKY_MID = Color(0xFF7DB3E3)
private val DAY_SKY_HORIZON = Color(0xFFCFE5F3)
private val DAWN_SKY_MID = Color(0xFFE59AB4)
private val DAWN_SKY_HORIZON = Color(0xFFFFC890)
private val DUSK_SKY_MID = Color(0xFFD9707A)
private val DUSK_SKY_HORIZON = Color(0xFFFFA45E)
private val GOLD_SKY_TOP = Color(0xFF3A4884)
private val OVERCAST_TOP = Color(0xFF6E7987)
private val OVERCAST_MID = Color(0xFF8E98A5)
private val OVERCAST_HORIZON = Color(0xFFABB3BD)
private val DAY_WATER_TOP = Color(0xFF5A8EBE)
private val DAY_WATER_BOTTOM = Color(0xFF1E4466)
private val DAY_ISLAND = Color(0xFF34503F)
private val DAY_FAR_ISLE = Color(0xFF7091A3)
private val SUN = Color(0xFFFFF3D2)
private val SUN_LOW = Color(0xFFFFA45A)
private val BIRD = Color(0xFF29323D)

/** A daylight colour drained toward grey: the world off the tunnel is grey by day as well, only lighter. */
private fun muted(c: Color, vivid: Float): Color {
    val l = 0.299f * c.red + 0.587f * c.green + 0.114f * c.blue
    return lerp(Color(l, l, l * 1.04f, c.alpha), c, vivid.coerceIn(0f, 1f))
}

/** Clouds in world space: x (screen widths), height (sky heights), width (dp), puff seed. */
private val CLOUDS: List<FloatArray> = Random(73).let { r ->
    List(9) { i -> floatArrayOf(i * 0.42f - 0.6f + r.nextFloat() * 0.2f, 0.42f + r.nextFloat() * 0.42f, 120f + r.nextFloat() * 110f, r.nextFloat()) }
}
private const val CLOUD_TILE = 3.8f
private val CLOUD_PUFF = Brush.radialGradient(
    0f to Color.White, 0.55f to Color.White.copy(alpha = 0.8f), 1f to Color.Transparent,
    center = Offset.Zero, radius = 1f,
)

/** Raindrops: x on a tile, fall phase, fall time (ms), length (dp), layer (0 = far, falls into the sea; 1 = near). */
private const val RAIN_TILE = 1.5f
private val RAIN: List<FloatArray> = Random(61).let { r ->
    List(170) { i ->
        val near = i % 3 == 0
        floatArrayOf(
            r.nextFloat() * RAIN_TILE, r.nextFloat(),
            if (near) 620f + r.nextFloat() * 260f else 1_050f + r.nextFloat() * 450f,
            if (near) 16f + r.nextFloat() * 9f else 6f + r.nextFloat() * 5f,
            if (near) 1f else 0f,
        )
    }
}

/** Sparkles of the sun's / moon's light on the water: depth (0 = horizon), side (−1..1), length, phase, twinkle time. */
private val GLITTER: List<FloatArray> = Random(17).let { r ->
    List(64) { floatArrayOf(r.nextFloat(), (r.nextFloat() + r.nextFloat() - 1f), 0.5f + r.nextFloat(), r.nextFloat(), 900f + r.nextFloat() * 1_600f) }
}

/** Wavelets on the open water: depth (0 = horizon), x on a tile, width factor, phase. */
private val WAVELETS: List<FloatArray> = Random(29).let { r ->
    List(34) { floatArrayOf(r.nextFloat(), r.nextFloat() * 1.4f, 0.6f + r.nextFloat() * 0.8f, r.nextFloat()) }
}

// These seeded shapes never change; only their camera, light and motion do.
private val seedShape = SceneSeedShape(GLITTER, WAVELETS, MOON_RAYS)

/** Reeds in the near corners: side (−1 left, 1 right), x from the edge (dp), height (dp), lean, phase, kind (0 stalk, 1 blade, 2 cattail). */
private val REEDS: List<FloatArray> = Random(53).let { r ->
    List(22) { i ->
        val side = if (i % 2 == 0) -1f else 1f
        floatArrayOf(side, 2f + r.nextFloat() * 62f, 60f + r.nextFloat() * 95f, 0.15f + r.nextFloat() * 0.35f, r.nextFloat(), (i % 3).toFloat())
    }
}

/** Lily pads on the near water: x (screen widths), depth in the water (0..1), size (dp), turn (deg), flower (0/1). */
private val LILIES = listOf(
    floatArrayOf(0.13f, 0.30f, 26f, 20f, 1f), floatArrayOf(0.25f, 0.38f, 18f, 140f, 0f),
    floatArrayOf(0.84f, 0.25f, 22f, 250f, 1f), floatArrayOf(0.93f, 0.34f, 15f, 70f, 0f),
    floatArrayOf(0.06f, 0.45f, 20f, 300f, 0f),
)
private val LILY_PAD = Color(0xFF2F5C3F)
private val LILY_PAD_NIGHT = Color(0xFF0E1814)
private val REED_DAY = Color(0xFF203427)
private val REED_NIGHT = Color(0xFF06080A)

private fun smooth(x: Float): Float {
    val t = x.coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/** A unit wedge (apex at the origin, opening along +x) and unit falloffs: drawn scaled, their shaders stay cached. */
private val WEDGE = Path().apply { moveTo(0f, 0f); lineTo(1f, -1f); lineTo(1f, 1f); close() }
private val RAY_FADE = Brush.verticalGradient(0f to Color.Transparent, 0.82f to Color.White.copy(alpha = 0.55f), 1f to Color.Transparent, startY = 0f, endY = 1f)
private val DOT_GLOW = Brush.radialGradient(listOf(Color.White.copy(alpha = 0.55f), Color.Transparent), Offset.Zero, 1f)

/** What the camera drew last frame and where a move started. Plain fields: written while drawing. */
private class Camera {
    var ghost: Rect? = null
    var horizon = 0f
    var yaw = 0f
    var zoom = 1f
    var fromGhost: Rect? = null
    var fromHorizon = 0f
    var fromYaw = 0f
    var fromZoom = 1f
    var look = Offset.Zero
    var lastMs = 0L
    /** Which way the current move goes: 1 to a later page, -1 back. */
    var heading = 1f
    /** An anchor jumped without a page change: the shot glides to it (see the scene). */
    var chase = false
    var chaseMs = 0L
    /** The page last drawn, and whether its move has been captured but not started yet. */
    var drawnPage: Any? = null
    var pending = false
}

private class CurtainSpan(val curtain: Curtain, val start: Int, val envelope: FloatArray)

/** Mutable input columns only. Each published Vertices has its own independent encoded arrays. */
internal class AuroraColumns {
    private var geometry = FloatArray(64 * 3)
    private val textures = ArrayList<Offset>()
    private val indices = ArrayList<Int>()

    // Keep references to 256 boxed sRGB whites. A generic lookup returns the stored entry without
    // unboxing/reboxing the same color four times for every strip.
    private class PaletteView<T>(private val entries: List<T>) : AbstractList<T>(), RandomAccess {
        private var values = ByteArray(64)
        var columns = 0
            private set
        override val size: Int get() = columns * 4
        override fun get(index: Int): T = entries[values[index ushr 2].toInt() and 255]
        fun append(value: Byte) {
            if (columns == values.size) values = values.copyOf(values.size * 2)
            values[columns++] = value
        }
        fun reset() { columns = 0 }
    }

    private val points = object : AbstractList<Offset>(), RandomAccess {
        override val size: Int get() = count * 4
        override fun get(index: Int): Offset {
            val p = (index ushr 2) * 3
            val corner = index and 3
            val x = geometry[p]
            return Offset(if (corner == 1 || corner == 2) x + 1f else x, geometry[p + if (corner < 2) 1 else 2])
        }
    }
    private val colors = PaletteView(whites)
    private val count: Int get() = colors.columns
    val empty: Boolean get() = count == 0

    fun clear() { colors.reset() }

    fun column(x: Float, top: Float, height: Float, alpha: Float) {
        val p = count * 3
        if (p == geometry.size) geometry = geometry.copyOf(geometry.size * 2)
        geometry[p] = x
        geometry[p + 1] = top
        geometry[p + 2] = top + height
        val i = count * 4
        if (i == textures.size) {
            textures.add(Offset.Zero); textures.add(Offset(1f, 0f))
            textures.add(Offset(1f, 1f)); textures.add(Offset(0f, 1f))
            indices.add(i); indices.add(i + 1); indices.add(i + 2)
            indices.add(i); indices.add(i + 2); indices.add(i + 3)
        }
        colors.append((Color.White.copy(alpha = alpha).toArgb() ushr 24).toByte())
    }

    fun snapshot(): Vertices = Vertices(
        VertexMode.Triangles, points, textures.subList(0, count * 4), colors, indices.subList(0, count * 6),
    )

    private companion object {
        val whites = List(256) { Color((it shl 24) or 0xffffff) }
    }
}

/** Independent textured strips in one GPU submission per curtain, instead of one draw per column. */
private class AuroraMesh {
    private val columns = AuroraColumns()
    private val paint = Paint()

    fun clear() = columns.clear()
    fun column(x: Float, top: Float, height: Float, alpha: Float) = columns.column(x, top, height, alpha)

    fun draw(canvas: androidx.compose.ui.graphics.Canvas, brush: Brush) {
        if (columns.empty) return
        brush.applyTo(Size(1f, 1f), paint, 1f)
        canvas.drawVertices(columns.snapshot(), BlendMode.Modulate, paint)
    }
}

/** The aurora's small offscreen picture and the columns each curtain can cover. */
private class AuroraBuffer {
    val mesh = AuroraMesh()
    var ms = Long.MIN_VALUE
    var yaw = 0f
    var palette: NightPalette? = null
    private var screenWidth = 0f
    private var columnScale = 0f
    private var columnYaw = Float.NaN
    var worldX = FloatArray(0)
        private set
    var spans = emptyList<CurtainSpan>()
        private set

    fun prepareColumns(width: Int, screen: Float, scale: Float, yaw: Float) {
        if (worldX.size == width && screenWidth == screen && columnScale == scale && columnYaw == yaw) return
        screenWidth = screen
        columnScale = scale
        columnYaw = yaw
        worldX = FloatArray(width) { (it + 0.5f) * scale / screen + yaw - AURORA_PAD }
        spans = CURTAINS.mapNotNull { curtain ->
            val first = worldX.binarySearch(curtain.x0).let { if (it < 0) -it - 1 else it }
            val end = worldX.binarySearch(curtain.x1).let { if (it < 0) -it - 1 else it + 1 }
            if (end <= first) null
            else CurtainSpan(curtain, first, FloatArray(end - first) { curtain.envelope(worldX[first + it]) })
        }
    }
}

/** The island outlines depend only on camera geometry, not time, lighting, or weather. */
internal class IslandGeometryStamp {
    private var width = Float.NaN
    private var horizon = Float.NaN
    private var yaw = Float.NaN
    private var zoom = Float.NaN
    private var skyHeight = Float.NaN

    fun changed(width: Float, horizon: Float, yaw: Float, zoom: Float, skyHeight: Float): Boolean {
        if (this.width == width && this.horizon == horizon && this.yaw == yaw &&
            this.zoom == zoom && this.skyHeight == skyHeight
        ) return false
        this.width = width
        this.horizon = horizon
        this.yaw = yaw
        this.zoom = zoom
        this.skyHeight = skyHeight
        return true
    }
}

// ============================================================================ the scene

/**
 * The night behind every page. [orb] is the tunnel's state, [page] the page on screen; pages set up their
 * shot with [nightSky] / [nightGhost] under that key.
 */
@Composable
fun NightScene(
    night: NightState, orb: OrbState, page: Any, modifier: Modifier = Modifier,
    /** 0..1: a banned subscription — the whole night turns blood-red and the ghost glares with red eyes. */
    blood: Float = 0f,
    content: @Composable BoxScope.() -> Unit,
) {
    val c = Ghost.colors
    val reduce = LocalReduceMotion.current
    val design = LocalDesign.current
    val precipitation = app.ghostly.ui.theme.LocalPrecipitation.current
    val crystal = remember { snowCrystal(96) }
    val stage = app.ghostly.ui.stage.LocalStage.current
    val time = LocalAmbientTime.current
    val palette = remember(c.accent) { NightPalette(c.accent) }
    val rig = night.rig
    val scope = rememberCoroutineScope()
    androidx.compose.runtime.SideEffect { night.page = page }

    val connected = orb == OrbState.CONNECTED
    // Colour comes slowly (it spreads out of the ghost) and drains back into it a little faster.
    val energy = animateFloatAsState(if (connected) 1f else 0f, tween(if (connected) 2000 else 1300, easing = Motion.EaseInOut))
    night.energySource = energy
    val busy = animateFloatAsState(if (orb == OrbState.CONNECTING) 1f else 0f, Motion.quick(500))
    val err = animateFloatAsState(if (orb == OrbState.ERROR) 1f else 0f, Motion.quick(500))
    val hoverA = animateFloatAsState(if (rig.hover) 1f else 0f, Motion.quick(300))
    val press = animateFloatAsState(if (rig.pressed) 0.93f else 1f, Motion.bouncy())
    LaunchedEffect(rig.hover) { if (rig.hover && !reduce) rig.greet(scope, both = false, holdMs = 1200) }
    LaunchedEffect(orb) { if (connected && !reduce) rig.greet(scope, both = true, holdMs = 1600) }

    // Stage mode: shades and a microphone while music plays on the PC; a new track takes the outfit off for a
    // moment (design.json outfitReplayMs) so its entrance is seen again.
    val musicOn by remember(stage) { derivedStateOf { stage?.track?.value?.playing == true } }
    val song by remember(stage) { derivedStateOf { stage?.track?.value?.let { it.artist + "|" + it.title } ?: "" } }
    val replayMs = if (reduce) 0 else design.outfitReplayMs
    var outfitOff by remember { mutableStateOf(false) }
    var lastSong by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(song) {
        val previous = lastSong
        lastSong = song
        if (previous.isNullOrEmpty() || song.isEmpty() || previous == song || replayMs <= 0 || !musicOn) return@LaunchedEffect
        try {
            outfitOff = true
            delay(replayMs.toLong())
        } finally {
            outfitOff = false
        }
    }
    val showtime = animateFloatAsState(
        if (musicOn && !outfitOff) 1f else 0f,
        if (outfitOff) tween(220, easing = Motion.Ease) else spring(dampingRatio = 0.5f, stiffness = 90f),
    )

    // A new page: the camera moves from the shot it drew last to the new one.
    val cam = remember { Camera() }
    val move = remember { StepClock(1f) }
    var lastPage by remember { mutableStateOf(page) }
    LaunchedEffect(page) {
        val before = lastPage
        lastPage = page
        cam.heading = if (page is Enum<*> && before is Enum<*> && page.ordinal < before.ordinal) -1f else 1f
        if (cam.ghost == null) return@LaunchedEffect
        // The start of the move was captured by the frame that first drew the new page (see `pending`). Wait
        // that frame out like the pages do (rememberPageMove): the camera and the interface start together.
        androidx.compose.runtime.withFrameNanos { }
        move.set(0f)
        cam.pending = false
        move.run(if (reduce) 220 else TRAVEL_MS)
    }

    var origin by remember { mutableStateOf(Offset.Zero) }
    val buffer = remember { AuroraBuffer() }
    val skyStamp = remember { SkyPlateStamp() }
    val hazePlate = androidx.compose.ui.graphics.rememberGraphicsLayer()
    val nebulaPlate = androidx.compose.ui.graphics.rememberGraphicsLayer()
    // Keep the small aurora surface on the renderer: no software bitmap painting, texture uploads or
    // fresh native bitmaps for every pixel of a camera/resize animation. Compose owns their lifetime.
    val auroraLayer = androidx.compose.ui.graphics.rememberGraphicsLayer()
    val auroraMirror = androidx.compose.ui.graphics.rememberGraphicsLayer()
    // The ghost and its reflection are dozens of fresh curves a frame, re-tessellated by the GPU each time:
    // on a phone that was more than half of every frame. They are recorded into layers ~30 times a second
    // and those are replayed in between; floating, leaning and pressing move the layer at full rate.
    val ghostLayer = androidx.compose.ui.graphics.rememberGraphicsLayer()
    val mirrorLayer = androidx.compose.ui.graphics.rememberGraphicsLayer()
    val ghostRec = remember { LongArray(2) { Long.MIN_VALUE } } // [time, size]
    val isles = remember { arrayOf(Path(), Path(), Path(), Path()) }
    val islandGeometry = remember { IslandGeometryStamp() }
    // The real local time: sampled now and then, carried forward by the ambient clock in between.
    val skyClock = remember { LongArray(2) { Long.MIN_VALUE } } // [ambient ms at sample, wall-clock ms]
    val birdPath = remember { Path() }
    val crescent = remember { Path() }

    Box(
        modifier.fillMaxSize().background(OFF_WATER_BOTTOM)
            .onGloballyPositioned { origin = it.positionInRoot() }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val ev = awaitPointerEvent(PointerEventPass.Initial)
                        val ch = ev.changes.firstOrNull() ?: continue
                        val isMouse = ch.type == PointerType.Mouse
                        night.mouse = isMouse
                        night.pointer = when {
                            ev.type == PointerEventType.Exit -> null
                            !isMouse && !ch.pressed -> null
                            else -> ch.position + origin
                        }
                    }
                }
            },
    ) {
        // Its own layer: the scene ticks every frame, the interface above it is not redrawn for that.
        Canvas(
            Modifier.fillMaxSize().graphicsLayer {
                val p = if (cam.pending) 0f else move.value
                if (p >= 1f || reduce) return@graphicsLayer
                // The night takes part in the page change like Kasane's menu background: it drifts a
                // touch in depth and softens out of focus at the cut, then comes back sharp.
                val k = TRAVEL.transform(p)
                val bump = sin(PI.toFloat() * k)
                val z = 1f + cam.heading * 0.025f * bump
                scaleX = z; scaleY = z
                val blur = 5.dp.toPx() * bump * (1f - k)
                renderEffect = if (blur > 0.5f) androidx.compose.ui.graphics.BlurEffect(blur, blur, androidx.compose.ui.graphics.TileMode.Clamp) else null
            },
        ) {
            val now = time.value
            val w = size.width
            val h = size.height
            val e = energy.value
            val b = busy.value
            val er = err.value
            val motion = if (reduce) 0.3f else 1f
            val slow = if (reduce) 4L else 1L
            // Seamless loops from the ambient clock (Long modulo keeps them exact after days of uptime).
            fun loop(ms: Long): Float = (now % (ms * slow)).toFloat() / (ms * slow)
            fun wave(ms: Long, shift: Float = 0f): Float = sin(TAU * (loop(ms) + shift))

            // ---- the real day: time of day, sun and moon, weather (SkyClock.kt)
            if (skyClock[0] == Long.MIN_VALUE || now - skyClock[0] > 15_000L || now < skyClock[0]) {
                skyClock[0] = now
                skyClock[1] = localWallClockMs()
            }
            val wall = ShowClock.wallMs ?: (skyClock[1] + (now - skyClock[0]))
            val dl = dayLight(minuteOfDay(wall))
            val wx = weatherAt(wall)
            val dayK = dl.day
            val nightK = 1f - dayK
            val rain = precipitation.rainAt(wx)
            val snowW = precipitation.snowAt(wx)
            val overcast = max(rain, snowW * 0.8f)
            // Off the tunnel the day is grey too (lighter than the night); colour comes with the connection.
            val vivid = 0.35f + 0.65f * e
            val goldVivid = 0.55f + 0.45f * e
            fun skyStop(night: Color, day: Color, gold: Color, over: Color, goldW: Float): Color {
                var col = lerp(night, muted(day, vivid), dayK)
                col = lerp(col, muted(gold, goldVivid), dl.golden * goldW)
                return lerp(col, lerp(lerp(night, Color(0xFF15181E), 0.5f), over, dayK), overcast * 0.62f)
            }
            val goldMid = lerp(DUSK_SKY_MID, DAWN_SKY_MID, dl.morning)
            val goldHorizon = lerp(DUSK_SKY_HORIZON, DAWN_SKY_HORIZON, dl.morning)
            val starK = nightK * (1f - 0.85f * overcast)
            val snowAmt = precipitation.flakes(design.snow, snowW)

            // ---- the shot (moving between pages)
            // The page changed in this very frame, before the move's clock was reset: hold the shot where it
            // was instead of jumping to the new one for a frame (that was the blink).
            if (cam.drawnPage != page) {
                if (cam.drawnPage != null && cam.ghost != null) {
                    cam.fromGhost = cam.ghost
                    cam.fromHorizon = cam.horizon
                    cam.fromYaw = cam.yaw
                    cam.fromZoom = cam.zoom
                    cam.pending = true
                }
                cam.drawnPage = page
            }
            val p = if (cam.pending) 0f else move.value
            val k = TRAVEL.transform(p)
            val moving = p < 1f
            val skyT = night.skies[page]
            val ghostT = night.ghosts[page]?.translate(-origin)
            val defGhost = Rect(Offset(w / 2f, h * 0.3f), min(w * 0.5f, 220.dp.toPx()) / 2f)
            var tGhost = ghostT ?: cam.ghost ?: defGhost
            var tHorizon = skyT?.let { it.horizon - origin.y } ?: if (cam.ghost == null) h * 0.53f else cam.horizon
            // An anchor that jumps without a page change (a sub-page with another header, a page that reports a frame
            // late) is chased, not snapped to: the ghost and the horizon glide over instead of blinking. A scroll moves
            // the anchors a little every frame and stays rigid.
            val chaseDt = (now - cam.chaseMs).coerceIn(0L, 100L)
            cam.chaseMs = now
            val seen = cam.ghost
            if (!moving && seen != null) {
                val dh = abs(tHorizon - cam.horizon)
                val dg = hypot(tGhost.center.x - seen.center.x, tGhost.center.y - seen.center.y) + abs(tGhost.width - seen.width)
                if (!cam.chase && (dh > 36.dp.toPx() || dg > 36.dp.toPx())) cam.chase = true
                if (cam.chase) {
                    val f = 1f - exp(-chaseDt / 120f)
                    tGhost = androidx.compose.ui.geometry.lerp(seen, tGhost, f)
                    tHorizon = cam.horizon + (tHorizon - cam.horizon) * f
                    if (dh < 0.6f && dg < 0.6f) cam.chase = false
                }
            }
            val tYaw = skyT?.yaw ?: cam.yaw
            val tZoom = skyT?.zoom ?: cam.zoom
            val ghostR = if (moving && cam.fromGhost != null) androidx.compose.ui.geometry.lerp(cam.fromGhost!!, tGhost, k) else tGhost
            // Mid-flight the camera lifts and stands back: the horizon rises a little, the world shrinks a little.
            val lift = if (moving) sin(PI.toFloat() * k) * motion else 0f
            val hz = ((if (moving) cam.fromHorizon + (tHorizon - cam.fromHorizon) * k else tHorizon) - lift * 22.dp.toPx()).coerceIn(-h, h)
            val yaw = if (moving) cam.fromYaw + (tYaw - cam.fromYaw) * k else tYaw
            val zoom = ((if (moving) cam.fromZoom + (tZoom - cam.fromZoom) * k else tZoom) * (1f - 0.1f * lift)).coerceIn(0.5f, 1.5f)
            // Which way the world slides: the ghost leans into it.
            val heading = if (moving) (if (tYaw >= cam.fromYaw) 1f else -1f) else 0f
            cam.ghost = ghostR
            cam.horizon = hz
            cam.yaw = yaw
            cam.zoom = zoom
            // The ghost arcs up a little on the way, like it is carried by the camera move.
            val arc = if (moving) -sin(PI.toFloat() * k) * 30.dp.toPx() * motion else 0f
            val gs = ghostR.width
            val gx = ghostR.center.x
            val gy = ghostR.center.y + arc
            val skyH = max(h * 0.55f, 300.dp.toPx())
            val cx = w / 2f
            // World → screen: x in screen widths at yaw 0, y as a height above the horizon (in sky heights).
            fun sx(xw: Float, depth: Float): Float = cx + ((xw - yaw * depth) - 0.5f) * w * zoom
            fun sy(f: Float): Float = hz - f * skyH * zoom

            // ---- snow: one depth at a time (far before the water, middle before the ghost, near on top)
            val snowTint = lerp(Color.White, palette.light, 0.28f * e)
            val snowFilter = if (snowAmt > 0f && e > 0.05f) ColorFilter.tint(snowTint, BlendMode.Modulate) else null
            val crystalSize = IntSize(crystal.width, crystal.height)
            val wind = (0.6f * wave(41_000) + 0.4f * wave(17_000, 0.3f)) * motion
            fun snow(layer: Int) {
                val n = (SNOW_COUNT[layer] * snowAmt).toInt().coerceIn(0, SNOW[layer].size)
                if (n == 0) return
                val depth = SNOW_DEPTH[layer]
                val bottom = if (layer == 0) hz else h
                if (bottom <= 0f) return
                val top = -12.dp.toPx()
                val fall = bottom - top + 12.dp.toPx()
                val base = if (layer == 1) 0.62f else 0.42f
                for (i in 0 until n) {
                    val f = SNOW[layer][i]
                    val q = (loop(f.fallMs) + f.ph) % 1f
                    val y = top + q * fall
                    var u = ((f.x - yaw * depth + wind * 0.05f * q * depth) % SNOW_TILE + SNOW_TILE) % SNOW_TILE
                    if (u > 1.3f) u -= SNOW_TILE
                    val x = cx + (u - 0.5f) * w * zoom + wave(f.swayMs, f.swayPh) * f.sway.dp.toPx() * motion
                    if (x < -8f || x > w + 8f || y > bottom) continue
                    // far flakes melt into the sea just above the horizon; all of them fade in at the top
                    val melt = if (layer == 0) smooth((hz - y) / 26.dp.toPx()) else 1f
                    val fadeIn = smooth((y - top) / 40.dp.toPx())
                    val a = (base * melt * fadeIn * (0.75f + 0.25f * wave(2_600, f.swayPh))).coerceIn(0f, 1f)
                    if (a <= 0.01f) continue
                    val r = f.r.dp.toPx() * (0.8f + 0.2f * zoom)
                    if (layer == 0) {
                        // far: soft round flakes
                        withTransform({ translate(x, y); scale(r * 2.4f, r * 2.4f, Offset.Zero) }) {
                            drawCircle(DOT_GLOW, 1f, Offset.Zero, alpha = a * 0.6f)
                        }
                        drawCircle(snowTint.copy(alpha = a), r * 0.6f, Offset(x, y))
                    } else {
                        // middle and near: crystals, slowly turning
                        val d = r * 2f / 0.72f
                        withTransform({ rotate(f.spin * (now % 360_000L) / 1000f, Offset(x, y)) }) {
                            drawImage(
                                crystal, IntOffset.Zero, crystalSize,
                                IntOffset((x - d / 2f).toInt(), (y - d / 2f).toInt()), IntSize(d.toInt().coerceAtLeast(1), d.toInt().coerceAtLeast(1)),
                                alpha = a, colorFilter = snowFilter,
                                filterQuality = FilterQuality.Low,
                            )
                        }
                    }
                }
            }

            // ---- the pointer: eyes follow it, far things lean away a touch (mouse only)
            val ptr = night.pointer?.minus(origin)
            val lookTarget = ptr?.let { q ->
                Offset(((q.x - gx) / (gs * 1.3f)).coerceIn(-1f, 1f), ((q.y - gy) / (gs * 1.3f)).coerceIn(-1f, 1f))
            } ?: Offset(0.18f * wave(11_000) * motion, 0.12f * wave(7_700, 0.3f) * motion)
            val dt = (now - cam.lastMs).coerceIn(0L, 100L)
            cam.lastMs = now
            cam.look = cam.look + (lookTarget - cam.look) * (1f - exp(-dt / 110f))
            val look = cam.look
            val par = if (night.mouse && ptr != null && !reduce) Offset(ptr.x / w - 0.5f, ptr.y / h - 0.5f) * design.parallax else Offset.Zero

            // ---- stage: light breathes with the bass
            val sa = stage?.a
            val singing = stage?.track?.value?.playing == true
            val bass = sa?.let { it.bass * (1f - it.mood) } ?: 0f
            val beat = sa?.let { it.beat * (1f - 0.6f * it.mood) } ?: 0f
            val sing = if (singing && sa != null) (sa.vocal * 1.4f).coerceIn(0f, 1f) else 0f

            // Colour reaches a point once the front spreading from the ghost has passed it.
            val dMax = hypot(max(gx, w - gx), max(gy, h - gy)).coerceAtLeast(1f)
            val band = 0.35f
            fun lit(x: Float, y: Float): Float = smooth((e * (1f + band) - hypot(x - gx, y - gy) / dMax) / band)
            val ghostLit = smooth(e * (1f + band) / band)

            // ---- sky
            val skyMidC = skyStop(lerp(OFF_SKY_MID, palette.skyMid, e), DAY_SKY_MID, goldMid, OVERCAST_MID, 0.7f)
            val skyHorizonC = skyStop(lerp(OFF_SKY_HORIZON, palette.skyHorizon, e), DAY_SKY_HORIZON, goldHorizon, OVERCAST_HORIZON, 0.95f)
            if (hz > 0f) drawRect(
                Brush.verticalGradient(
                    0f to skyStop(lerp(OFF_SKY_TOP, palette.skyTop, e), DAY_SKY_TOP, GOLD_SKY_TOP, OVERCAST_TOP, 0.45f),
                    0.62f to skyMidC,
                    1f to skyHorizonC,
                    startY = sy(1.05f), endY = hz,
                ),
                size = Size(w, hz),
            )

            // ---- stars
            if (hz > 0f && starK > 0.01f) clipRect(0f, 0f, w, hz) {
                STARS.forEach { s ->
                    var u = ((s.x - yaw * DEPTH_STARS) % STAR_TILE + STAR_TILE) % STAR_TILE
                    if (u > 1.35f) u -= STAR_TILE
                    val x = cx + (u - 0.5f) * w * zoom - par.x * 10.dp.toPx()
                    val y = sy(s.y) - par.y * 7.dp.toPx()
                    if (y < -4f || y > hz || x < -6f || x > w + 6f) return@forEach
                    val tw = 0.5f + 0.5f * wave(1_900L * s.speed, s.tw)
                    val nearHorizon = 0.5f + 0.5f * smooth((hz - y) / 30.dp.toPx())
                    val a = ((0.20f + 0.26f * e) + (0.28f + 0.25f * e) * tw) * (1f + bass * 0.4f) * nearHorizon * starK
                    val r = s.r.dp.toPx() * (0.85f + 0.3f * tw) * (0.8f + 0.2f * zoom)
                    drawCircle(Color.White.copy(alpha = a.coerceIn(0f, 0.95f)), r, Offset(x, y))
                    if (s.glint) {
                        val g = r * (3.4f + 1.8f * tw)
                        val ga = a * 0.5f
                        drawLine(Color.White.copy(alpha = ga), Offset(x - g, y), Offset(x + g, y), 0.7.dp.toPx(), StrokeCap.Round)
                        drawLine(Color.White.copy(alpha = ga), Offset(x, y - g), Offset(x, y + g), 0.7.dp.toPx(), StrokeCap.Round)
                    }
                }
            }

            // ---- the sky's depth: a slanted Milky Way of haze and fine stars, and two nebulae
            if (hz > 0f && starK > 0.01f) clipRect(0f, 0f, w, hz) {
                val haze = lerp(Color(0xFFC9D2E8), palette.halo, e)
                val bandX = cx - yaw * w * 0.10f - par.x * 6.dp.toPx()
                val bandY = sy(0.56f)
                val len = w * 2.6f
                val thick = 150.dp.toPx() * (0.8f + 0.2f * zoom)
                val plateMode = skyStamp.mode(
                    stable = !moving && !cam.chase, width = w, height = h, horizon = hz, sky = skyH,
                    yaw = yaw, zoom = zoom, par = par.x, energy = e, stars = starK, density = density,
                    palette = palette, direction = layoutDirection,
                )
                val plateSize = IntSize(ceil(w).toInt(), ceil(hz).toInt())
                drawSkyPlate(hazePlate, plateMode, plateSize) {
                    withTransform({ translate(bandX, bandY); rotate(-26f, Offset.Zero) }) {
                        drawMilkyHaze(len, thick, haze, e, starK)
                    }
                }
                withTransform({
                    translate(bandX, bandY)
                    rotate(-26f, Offset.Zero)
                }) {
                    MILKY.forEach { m ->
                        val x = (m[0] - 0.5f) * len
                        if (x * 0.9f < -w * 1.5f || x > w * 1.5f) return@forEach
                        val tw = 0.55f + 0.45f * wave(2_300L + (m[3] * 1_900f).toLong(), m[3])
                        drawCircle(Color.White.copy(alpha = ((0.10f + 0.30f * m[2]) * tw * (0.7f + 0.3f * e) * starK).coerceIn(0f, 0.9f)), (0.35f + 0.55f * m[2]).dp.toPx(), Offset(x, m[1] * thick * 0.9f))
                    }
                }
                drawSkyPlate(nebulaPlate, plateMode, plateSize) {
                    fun nebula(xw: Float, f: Float, rDp: Float, c: Color, a: Float) {
                        val x = sx(xw, DEPTH_MOON)
                        val y = sy(f)
                        val radius = rDp.dp.toPx() * zoom
                        if (x < -radius || x > w + radius) return
                        drawSkyNebula(x, y, radius, c, a * starK)
                    }
                    nebula(0.20f, 0.70f, 200f, lerp(Color(0xFFAEB8D6), palette.halo, e), 0.035f + 0.075f * e)
                    nebula(0.92f, 0.42f, 170f, lerp(Color(0xFFB9B2D6), hsv(palette.hue - 55f, 0.5f, 1f), e), 0.03f + 0.065f * e)
                    nebula(1.85f, 0.62f, 210f, lerp(Color(0xFFAEB8D6), hsv(palette.hue + 40f, 0.5f, 1f), e), 0.03f + 0.07f * e)
                    nebula(2.9f, 0.5f, 190f, lerp(Color(0xFFB4BCD8), palette.halo, e), 0.03f + 0.07f * e)
                }
            }

            // ---- the moon: it shoots rays now and then, its path lies on the water
            // It rises at sunset on the left, crosses the night sky and sets on the right at dawn.
            val mx = sx(0.2f + 0.6f * dl.moonPath, DEPTH_MOON) - par.x * 5.dp.toPx()
            val my = sy(0.04f + 0.74f * dl.moonAlt) - par.y * 4.dp.toPx()
            val moonTint = lerp(MOONLIGHT, palette.light, 0.45f * e)
            val moonVis = smooth(dl.moonAlt / 0.12f) * (1f - 0.9f * dayK) * (1f - 0.75f * overcast)
            val moonPower = (1f - 0.45f * e) * moonVis
            val mr = 15.dp.toPx() * (0.85f + 0.15f * zoom)
            if (moonVis > 0.01f && hz > 0f && mx > -260.dp.toPx() && mx < w + 260.dp.toPx() && my > -300.dp.toPx()) clipRect(0f, 0f, w, hz) {
                // a faint haze, then the rays
                val haze = 170.dp.toPx() * zoom
                drawCircle(Brush.radialGradient(listOf(moonTint.copy(alpha = 0.07f * moonPower), Color.Transparent), Offset(mx, my), haze), haze, Offset(mx, my))
                val rot = loop(240_000) * 360f
                val shotN = now / (3_400L * slow)
                val shotQ = (now % (3_400L * slow)).toFloat() / (3_400L * slow) / 0.55f
                val shotRay = Random(shotN.toInt()).nextInt(MOON_RAYS.size)
                val reach = 170.dp.toPx() * zoom
                val rayGrad = Brush.radialGradient(
                    0f to moonTint.copy(alpha = 1f), 0.25f to moonTint.copy(alpha = 0.45f), 1f to Color.Transparent,
                    center = Offset.Zero, radius = 1f,
                )
                MOON_RAYS.forEachIndexed { i, r ->
                    val shot = if (!reduce && i == shotRay && shotQ < 1f) sin(PI.toFloat() * shotQ) else 0f
                    val len = reach * r[1] * (0.88f + 0.12f * wave(7_000, r[3])) * (1f + 0.9f * shot)
                    val half = seedShape.moonRayHalfWidth(i)
                    val a = (0.075f + 0.035f * wave(5_300, r[3]) + 0.12f * shot) * moonPower
                    withTransform({
                        translate(mx, my)
                        rotate(r[0] + rot * (if (i % 2 == 0) 1f else -0.6f), Offset.Zero)
                        scale(len, len * half, Offset.Zero)
                    }) { drawPath(WEDGE, rayGrad, alpha = a.coerceIn(0f, 1f)) }
                    if (shot > 0.01f) {
                        // the shot: a spark running out along the ray
                        val ang = (r[0] + rot * (if (i % 2 == 0) 1f else -0.6f)) * PI.toFloat() / 180f
                        val dist = mr * 1.4f + len * 0.92f * shotQ
                        val sp = Offset(mx + cos(ang) * dist, my + sin(ang) * dist)
                        val gr = 6.dp.toPx()
                        withTransform({ translate(sp.x, sp.y); scale(gr, gr, Offset.Zero) }) { drawCircle(DOT_GLOW, 1f, Offset.Zero, alpha = shot * moonPower) }
                        drawCircle(moonTint.copy(alpha = (0.85f * shot * moonPower).coerceIn(0f, 1f)), 1.3.dp.toPx(), sp)
                    }
                }
                val glow = 64.dp.toPx() * zoom
                drawCircle(Brush.radialGradient(listOf(moonTint.copy(alpha = 0.26f * moonPower), Color.Transparent), Offset(mx, my), glow), glow, Offset(mx, my))
                crescent.apply {
                    reset()
                    moveTo(mx, my - mr)
                    arcTo(Rect(Offset(mx, my), mr), -90f, -180f, false)
                    val ix = mr * 11f / 15f
                    arcTo(Rect(mx - ix, my - mr, mx + ix, my + mr), 90f, 180f, false)
                    close()
                }
                drawPath(crescent, lerp(MOON, palette.light, 0.3f * e).copy(alpha = (1f - 0.35f * e) * moonVis))
            }

            // ---- the sun: rises on the left in the morning, sets on the right, warm and low at both ends
            val sunX = sx(0.2f + 0.6f * dl.sunPath, DEPTH_MOON) - par.x * 5.dp.toPx()
            val sunY = sy(-0.03f + 0.82f * dl.sunAlt) - par.y * 4.dp.toPx()
            val sunVis = smooth((dl.sunAlt + 0.06f) / 0.1f) * (1f - 0.8f * overcast)
            val sunTint = muted(lerp(SUN, SUN_LOW, dl.golden), goldVivid)
            if (sunVis > 0.01f && hz > 0f && sunX > -300.dp.toPx() && sunX < w + 300.dp.toPx()) clipRect(0f, 0f, w, hz) {
                val sr = 17.dp.toPx() * (0.85f + 0.15f * zoom) * (1f + 0.25f * dl.golden)
                val wide = 230.dp.toPx() * zoom * (1f + 0.6f * dl.golden)
                drawCircle(Brush.radialGradient(listOf(sunTint.copy(alpha = 0.30f * sunVis), Color.Transparent), Offset(sunX, sunY), wide), wide, Offset(sunX, sunY))
                val glow = 70.dp.toPx() * zoom
                drawCircle(Brush.radialGradient(listOf(sunTint.copy(alpha = 0.55f * sunVis), Color.Transparent), Offset(sunX, sunY), glow), glow, Offset(sunX, sunY))
                drawCircle(lerp(Color.White, sunTint, 0.35f + 0.5f * dl.golden).copy(alpha = sunVis), sr, Offset(sunX, sunY))
            }

            // ---- aurora: soft curtains from the small picture, crisp rays over them
            // By day the aurora is only a faint veil (it still shows the tunnel is up).
            val glowK = design.aurora * (1f + bass * 0.55f + beat * 0.15f) * (1f - 0.8f * dayK) * (1f - 0.5f * overcast)
            val yawA = yaw * DEPTH_AURORA
            val ph1 = loop(41_000)
            val ph2 = loop(29_000)
            val ph3 = loop(17_000)
            val ph4 = loop(11_000)
            val ph5 = loop(5_300)
            val sc = max(2f, floor(3.dp.toPx()))
            // Aurora beyond each side of the screen: a camera that stands back (zoom < 1) sees more than one screen
            val bw = ceil(w * (1f + 2f * AURORA_PAD) / sc).toInt().coerceAtLeast(1)
            val bh = ceil(skyH * 1.05f / sc).toInt().coerceAtLeast(1)
            val showAurora = e > 0.003f && hz > 0f && w > 0f
            if (showAurora) {
                // Re-paint about 30 times a second (and right away when the colours change).
                if (buffer.ms == Long.MIN_VALUE || now < buffer.ms || now - buffer.ms >= 33 || buffer.palette !== palette || auroraLayer.size != IntSize(bw, bh)) {
                    buffer.ms = now
                    buffer.yaw = yawA
                    buffer.palette = palette
                    buffer.prepareColumns(bw, w, sc, yawA)
                    // ghost position in the picture's own (unzoomed) coordinates, for the spreading colour
                    val gxu = (cx + (gx - cx) / zoom + AURORA_PAD * w) / sc
                    val gyu = (skyH * 1.05f - (hz - gy) / zoom) / sc
                    val dMaxB = dMax / zoom / sc
                    val baseY = skyH * 1.05f / sc
                    val skyB = skyH / sc
                    auroraLayer.compositingStrategy = androidx.compose.ui.graphics.layer.CompositingStrategy.Offscreen
                    auroraLayer.record(this, layoutDirection, IntSize(bw, bh)) {
                        buffer.spans.forEach { span ->
                            val cu = span.curtain
                            val brush = cu.pick(palette)
                            buffer.mesh.clear()
                            for (column in span.envelope.indices) {
                                val env = span.envelope[column]
                                if (env <= 0.01f) continue
                                val bx = span.start + column
                                val xw = buffer.worldX[bx]
                                val yb = baseY - (cu.lift + cu.amp * cu.edge(xw, ph1, ph2)) * skyB
                                val litB = smooth((e * (1f + band) - hypot(bx - gxu, yb - gyu) / dMaxB) / band)
                                if (litB <= 0f) continue
                                val tall = cu.height * skyB * (0.70f + 0.30f * (0.5f + 0.5f * sin(TAU * (xw * 3.3f + ph3) + cu.seed * 5f)))
                                val ray = 0.5f + 0.5f * sin(TAU * (xw * 23f + 0.6f * sin(TAU * (xw * 3.1f + ph4)) + ph1 * 2f) + cu.seed * 11f)
                                val fine = 0.5f + 0.5f * sin(TAU * (xw * 9f - ph5) + cu.seed)
                                val bright = env * (0.40f + 0.45f * ray * ray + 0.15f * fine)
                                val a = (cu.alpha * bright * litB * glowK).coerceIn(0f, 1f)
                                if (a <= 0.004f) continue
                                buffer.mesh.column(bx.toFloat(), yb - tall, tall * 1.08f, a)
                            }
                            buffer.mesh.draw(drawContext.canvas, brush)
                        }
                    }
                    auroraMirror.alpha = 0.30f
                    auroraMirror.record(this, layoutDirection, IntSize(bw, bh)) { drawLayer(auroraLayer) }
                }
                // the camera turned since the picture was painted: shift it the rest of the way
                val shift = -(yawA - buffer.yaw) * w
                val parX = par.x * 5.dp.toPx()
                val parY = par.y * 4.dp.toPx()
                clipRect(0f, 0f, w, hz) {
                    withTransform({
                        scale(zoom, zoom, Offset(cx, hz))
                        translate(shift - parX - AURORA_PAD * w, hz - skyH * 1.05f - parY)
                        scale(sc, sc, Offset.Zero)
                    }) {
                        drawLayer(auroraLayer)
                    }
                    // crisp rays
                    RAYS.forEach { r ->
                        val x = sx(r.x, DEPTH_AURORA) - par.x * 5.dp.toPx()
                        if (x < -4f || x > w + 4f) return@forEach
                        val env = r.envelope
                        if (env <= 0.02f) return@forEach
                        val bottom = sy(r.curtain.lift + r.curtain.amp * r.curtain.edge(r.x, ph1, ph2)) + 5.dp.toPx() * zoom
                        val tall = r.tall * r.curtain.height * skyH * zoom
                        val shimmer = 0.45f + 0.55f * (0.5f + 0.5f * wave(4_700, r.ph))
                        val a = (0.40f * env * shimmer * lit(x, bottom) * glowK).coerceIn(0f, 1f)
                        if (a <= 0.004f) return@forEach
                        val rw = r.width.dp.toPx() * (0.7f + 0.3f * zoom)
                        withTransform({ translate(x, bottom - tall); scale(rw, tall, Offset.Zero) }) {
                            drawRect(RAY_FADE, size = Size(1f, 1f), alpha = a)
                        }
                    }
                }
            }

            // ---- a shooting star now and then
            if (!reduce && hz > 40.dp.toPx() && starK > 0.6f) {
                val period = if (e > 0.5f) 13_000L else 23_000L
                val n = now / period
                val q = (now % period).toFloat() / 900f
                if (q < 1f) {
                    val rnd = Random(n.toInt() * 31 + 7)
                    val start = Offset(w * (0.1f + rnd.nextFloat() * 0.6f), sy(0.62f + rnd.nextFloat() * 0.3f))
                    val len = 70.dp.toPx() * zoom
                    val dir = Offset(0.94f, 0.34f)
                    val head = start + dir * (len * 2.2f * q)
                    val tail = head - dir * (len * (0.4f + 0.6f * sin(PI.toFloat() * q)))
                    val a = sin(PI.toFloat() * q) * (0.45f + 0.4f * e)
                    if (head.y in 0f..hz) drawLine(
                        Brush.linearGradient(listOf(Color.Transparent, Color.White.copy(alpha = a)), tail, head),
                        tail, head, 1.3.dp.toPx(), StrokeCap.Round,
                    )
                }
            }

            // ---- clouds: a few by day, a full sky under rain or snow; lit pink-gold by a low sun, dark at night
            val cloudCover = 0.34f + 0.66f * overcast
            if (hz > 0f && cloudCover > 0.01f) clipRect(0f, 0f, w, hz) {
                val lit = muted(lerp(Color.White, lerp(Color(0xFFFFC2A0), Color(0xFFFFB0C4), dl.morning), dl.golden * 0.75f), goldVivid)
                val dark = lerp(Color(0xFF2B303B), Color(0xFF7F8894), dayK)
                val tint = lerp(lerp(Color(0xFF3A404C), lit, dayK), dark, overcast * 0.7f)
                val filter = androidx.compose.ui.graphics.ColorFilter.tint(tint, BlendMode.Modulate)
                // They drift with the wall clock, so the same sky shows on every device.
                val drift = (wall % 4_000_000L).toFloat() / 4_000_000f * CLOUD_TILE
                val shown = (CLOUDS.size * cloudCover).toInt().coerceIn(1, CLOUDS.size)
                val baseA = (0.30f + 0.55f * dayK) * (0.6f + 0.4f * overcast)
                for (i in 0 until shown) {
                    val cl = CLOUDS[i]
                    var u = ((cl[0] + drift - yaw * 0.4f) % CLOUD_TILE + CLOUD_TILE) % CLOUD_TILE
                    if (u > 2.2f) u -= CLOUD_TILE
                    val cxw = cx + (u - 0.5f) * w * zoom
                    val cyw = sy(cl[1] * (1f - 0.35f * overcast))
                    val cw = cl[2].dp.toPx() * zoom * (1f + 0.5f * overcast)
                    if (cxw < -cw * 1.4f || cxw > w + cw * 1.4f) continue
                    for (k in 0 until 5) {
                        val px = cxw + (k - 2f) * cw * 0.28f + sin(cl[3] * 40f + k) * cw * 0.06f
                        val py = cyw - (1f - abs(k - 2f) / 2f) * cw * 0.12f + cos(cl[3] * 17f + k) * cw * 0.03f
                        val pr = cw * (0.26f + 0.10f * (1f - abs(k - 2f) / 2f))
                        withTransform({ translate(px, py); scale(pr, pr * 0.62f, Offset.Zero) }) {
                            drawCircle(CLOUD_PUFF, 1f, Offset.Zero, alpha = baseA.coerceIn(0f, 1f), colorFilter = filter)
                        }
                    }
                }
            }

            // ---- birds: a small flock crosses the sky now and then, by day and at dusk
            val birdK = smooth((dayK + 0.25f * dl.golden - 0.2f) / 0.4f) * (1f - smooth((rain + snowW - 0.3f) / 0.4f))
            if (birdK > 0.01f && hz > 60.dp.toPx()) {
                val period = 41_000L
                val n = wall / period
                val q = (wall % period).toFloat() / 24_000f
                val rnd = Random((n * 7919L + 13L).toInt())
                if (q < 1f && rnd.nextFloat() < 0.75f) {
                    val toRight = rnd.nextBoolean()
                    val count = 3 + rnd.nextInt(5)
                    val alt = 0.45f + rnd.nextFloat() * 0.35f
                    val span = w * 1.4f
                    val lead = if (toRight) -0.2f * w + span * q else w * 1.2f - span * q
                    val size = (5.5f + rnd.nextFloat() * 2.5f).dp.toPx() * zoom
                    val ink = lerp(BIRD, Color(0xFF3B2A2E), dl.golden * 0.6f).copy(alpha = 0.78f * birdK)
                    for (i in 0 until count) {
                        // a loose V: each bird a step behind and to the side of the one before
                        val row = (i + 1) / 2
                        val side = if (i % 2 == 0) 1f else -1f
                        val bx = lead - (if (toRight) 1f else -1f) * row * size * 3.2f + sin(i * 2.3f) * size
                        val by = sy(alt) + side * row * size * 1.9f + wave(3_100, i * 0.21f) * size * 0.6f * motion
                        val flap = sin(TAU * (loop(520L + i * 37L) + i * 0.17f))
                        val tip = -size * (0.15f + 0.55f * flap)
                        birdPath.reset()
                        birdPath.moveTo(bx - size, by + tip)
                        birdPath.quadraticTo(bx - size * 0.45f, by - size * 0.35f * flap - size * 0.1f, bx, by)
                        birdPath.quadraticTo(bx + size * 0.45f, by - size * 0.35f * flap - size * 0.1f, bx + size, by + tip)
                        drawPath(birdPath, ink, style = Stroke(1.4.dp.toPx() * (0.8f + 0.2f * zoom), cap = StrokeCap.Round))
                    }
                }
            }

            // ---- islands on the horizon (and their dark reflections)
            fun isle(path: Path, edge: Path, list: FloatArray, depth: Float) {
                path.reset()
                edge.reset()
                val n = 72
                path.moveTo(-2f, hz + 1f)
                var open = false
                for (i in 0..n) {
                    val x = i * w / n
                    val xw = (x - cx) / (w * zoom) + 0.5f + yaw * depth
                    var hgt = 0f
                    for (j in list.indices step 3) {
                        val d = (xw - list[j]) / list[j + 1]
                        if (d > -1f && d < 1f) {
                            val bump = (1f - d * d).let { it * it }
                            hgt += bump * list[j + 2] * (1f + 0.14f * sin(xw * 47f + j) + 0.06f * sin(xw * 131f + j * 2f))
                        }
                    }
                    val y = hz - hgt * skyH * zoom
                    path.lineTo(x, y)
                    if (hgt > 0.0008f) {
                        if (!open) edge.moveTo(x, y) else edge.lineTo(x, y)
                        open = true
                    } else open = false
                }
                path.lineTo(w + 2f, hz + 1f)
                path.close()
            }
            val farIsle = lerp(lerp(lerp(OFF_ISLAND, OFF_SKY_HORIZON, 0.45f), lerp(palette.island, palette.skyHorizon, 0.4f), e), muted(DAY_FAR_ISLE, vivid), dayK * (1f - 0.3f * overcast))
            val nearIsle = lerp(lerp(OFF_ISLAND, palette.island, e), muted(DAY_ISLAND, vivid), dayK * (1f - 0.3f * overcast))
            if (hz > 0f && hz < h && w > 0f) {
                if (islandGeometry.changed(w, hz, yaw, zoom, skyH)) {
                    isle(isles[0], isles[1], FAR_ISLES, DEPTH_FAR_ISLES)
                    isle(isles[2], isles[3], NEAR_ISLES, DEPTH_NEAR_ISLES)
                }
                drawPath(isles[0], farIsle)
                drawPath(isles[1], palette.light.copy(alpha = 0.10f * e), style = Stroke(0.8.dp.toPx()))
                drawPath(isles[2], nearIsle)
                drawPath(isles[3], palette.light.copy(alpha = 0.16f * e), style = Stroke(0.9.dp.toPx()))
            }

            // ---- low mist along the horizon: a few soft banks drifting very slowly, lit by the aurora
            if (hz > 0f) clipRect(0f, 0f, w, hz + 4.dp.toPx()) {
                val mist = lerp(lerp(Color(0xFFB8C0D4), palette.halo, e), Color.White, 0.5f * dayK)
                val mistBrush = Brush.radialGradient(listOf(mist, Color.Transparent), Offset.Zero, 1f)
                for (i in 0 until 5) {
                    val xw = (((i * 0.31f + loop(70_000L + i * 13_000L) * 1.6f - yaw * 0.9f) % 1.6f) + 1.6f) % 1.6f - 0.3f
                    val x = cx + (xw - 0.5f) * w * zoom
                    val bwid = (170f + 60f * (i % 3)).dp.toPx() * zoom
                    val bhei = (22f + 8f * (i % 2)).dp.toPx() * zoom
                    val a = (0.07f + 0.07f * e + 0.08f * overcast) * (0.6f + 0.4f * wave(9_000L + i * 700L, i * 0.2f))
                    val bankY = hz - 5.dp.toPx() - i * 3.dp.toPx() * zoom
                    withTransform({ translate(x, bankY); scale(bwid, bhei, Offset.Zero) }) {
                        drawCircle(mistBrush, 1f, Offset.Zero, alpha = a)
                    }
                }
            }

            snow(0)

            // ---- rain: thin slanted streaks, far ones fall into the sea, near ones cross the whole screen
            val rainInk = lerp(Color(0xFFAFBCCD), Color(0xFFE6EDF5), dayK)
            fun rainLayer(layer: Int) {
                if (rain <= 0.01f) return
                val bottom = if (layer == 0) hz else h
                if (bottom <= 0f) return
                val top = -30.dp.toPx()
                val slant = 0.18f + 0.12f * wind
                val stroke = (if (layer == 0) 0.8f else 1.1f).dp.toPx()
                val n = (RAIN.size * rain).toInt()
                for (i in 0 until n) {
                    val d = RAIN[i]
                    if (d[4].toInt() != layer) continue
                    val q = (loop(d[2].toLong()) + d[1]) % 1f
                    val y = top + q * (bottom - top)
                    val depth = if (layer == 0) 0.5f else 1.2f
                    var u = ((d[0] - yaw * depth) % RAIN_TILE + RAIN_TILE) % RAIN_TILE
                    if (u > 1.2f) u -= RAIN_TILE
                    val x = cx + (u - 0.5f) * w * zoom + slant * (y - top)
                    if (x < -20f || x > w + 20f) continue
                    val len = d[3].dp.toPx()
                    val a = (if (layer == 0) 0.22f else 0.30f) * rain * smooth((bottom - y) / 20.dp.toPx())
                    if (a <= 0.01f) continue
                    drawLine(rainInk.copy(alpha = a), Offset(x - slant * len, y - len), Offset(x, y), stroke, StrokeCap.Round)
                }
            }
            if (hz > 0f) clipRect(0f, 0f, w, hz) { rainLayer(0) }

            // ---- halo behind the ghost
            val haloColor = lerp(lerp(OFF_HALO, palette.halo, ghostLit), Color(0xFFFF9AA9), er * 0.7f)
            val haloA = ((0.12f + (0.30f + 0.06f * wave(3_000)) * ghostLit + 0.10f * b * (0.5f + 0.5f * wave(1_200))) * (1f + beat * 0.5f) + 0.05f * hoverA.value) * design.halo
            val haloR = gs * 0.87f * (1f + 0.04f * bass)
            drawCircle(
                Brush.radialGradient(
                    0f to haloColor.copy(alpha = haloA.coerceIn(0f, 1f)), 0.45f to haloColor.copy(alpha = (haloA * 0.31f).coerceIn(0f, 1f)), 1f to Color.Transparent,
                    center = Offset(gx, gy), radius = haloR,
                ),
                haloR, Offset(gx, gy),
            )

            // ---- the water
            if (hz < h) {
                val top = max(hz, 0f)
                drawRect(
                    Brush.verticalGradient(
                        listOf(
                            skyStop(lerp(OFF_WATER_TOP, palette.waterTop, e), DAY_WATER_TOP, lerp(goldHorizon, DAY_WATER_TOP, 0.55f), OVERCAST_TOP, 0.5f),
                            skyStop(lerp(OFF_WATER_BOTTOM, palette.waterBottom, e), DAY_WATER_BOTTOM, DAY_WATER_BOTTOM, Color(0xFF2E3640), 0f),
                        ),
                        startY = hz, endY = hz + h * 0.5f,
                    ),
                    topLeft = Offset(0f, top), size = Size(w, h - top),
                )
                clipRect(0f, top, w, h) {
                    val lineColor = lerp(OFF_LIGHT, palette.light, e)
                    // the aurora, mirrored and faded
                    if (showAurora) {
                        val shift = -(yawA - buffer.yaw) * w
                        withTransform({
                            translate(0f, 2f * hz)
                            scale(1f, -1f, Offset.Zero)
                            scale(zoom, zoom, Offset(cx, hz))
                            translate(shift - AURORA_PAD * w, hz - skyH * 1.05f)
                            scale(sc, sc, Offset.Zero)
                        }) {
                            drawLayer(auroraMirror)
                        }
                    }
                    // islands mirrored, dark
                    if (hz > 0f) withTransform({ translate(0f, 2f * hz); scale(1f, -1f, Offset.Zero) }) {
                        drawPath(isles[0], farIsle.copy(alpha = 0.55f))
                        drawPath(isles[2], nearIsle.copy(alpha = 0.7f))
                    }
                    // the sky, mirrored: near the horizon the lake shows the sky's own colours, fading toward us
                    val reflH = min(h - hz, skyH * 0.55f)
                    if (hz > 0f && reflH > 1f) drawRect(
                        Brush.verticalGradient(
                            0f to skyHorizonC.copy(alpha = 0.62f), 0.35f to skyMidC.copy(alpha = 0.30f), 1f to Color.Transparent,
                            startY = hz, endY = hz + reflH,
                        ),
                        topLeft = Offset(0f, hz), size = Size(w, reflH),
                    )
                    // A light's reflection: a soft blurred column under it and sparkles dancing in a widening fan.
                    fun shimmer(lx: Float, ly: Float, tint: Color, power: Float, widen: Float) {
                        if (power <= 0.01f || lx < -90.dp.toPx() || lx > w + 90.dp.toPx()) return
                        val depthH = min(h - hz, max(h * 0.30f, (hz - ly) * 0.9f))
                        val colW = (26f + 30f * (widen - 1f)).dp.toPx() * zoom
                        withTransform({ translate(lx, hz + depthH * 0.32f); scale(colW, depthH * 0.42f, Offset.Zero) }) {
                            drawCircle(DOT_GLOW, 1f, Offset.Zero, alpha = (0.55f * power).coerceIn(0f, 1f), colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(tint, BlendMode.Modulate))
                        }
                        val stroke = 1.1.dp.toPx()
                        GLITTER.forEachIndexed { index, g ->
                            val t = g[0]
                            val y = hz + 2.dp.toPx() + seedShape.glitterDepth(index) * depthH
                            val fan = (5f + 58f * t).dp.toPx() * zoom * widen
                            val x = lx + g[1] * fan + wave(4_300, g[3]) * (1f + 4f * t).dp.toPx() * motion
                            val tw = (0.5f + 0.5f * wave(g[4].toLong(), g[3])).pow(3f)
                            val a = (power * seedShape.glitterFade(index) * (0.12f + 0.88f * tw) * (1f - 0.55f * abs(g[1]))).coerceIn(0f, 1f)
                            if (a <= 0.01f) return@forEachIndexed
                            val half = (1.2f + 7f * t).dp.toPx() * g[2] * zoom * (0.6f + 0.4f * tw)
                            drawLine(tint.copy(alpha = a), Offset(x - half, y), Offset(x + half, y), stroke * (0.8f + 0.6f * t), StrokeCap.Round)
                        }
                    }
                    shimmer(mx, my, moonTint, 0.75f * moonPower, 1f)
                    val sunOnWater = sunVis * smooth((dl.sunAlt + 0.02f) / 0.08f)
                    shimmer(sunX, sunY, sunTint, 0.9f * sunOnWater, 1f + 0.9f * dl.golden)
                    // rings on the water: raindrops, and now and then a fish
                    val ringInk = lerp(lineColor, Color.White, 0.3f * dayK)
                    fun ring(x: Float, y: Float, q: Float, maxDp: Float, alpha: Float) {
                        val persp = ((y - hz) / max(h - hz, 1f)).coerceIn(0.08f, 1f)
                        val rx = (2f + maxDp * q).dp.toPx() * persp * zoom
                        val a = (1f - q) * alpha
                        if (a > 0.005f) drawOval(ringInk.copy(alpha = a.coerceIn(0f, 1f)), Offset(x - rx, y - rx * 0.22f), Size(rx * 2f, rx * 0.44f), style = Stroke(0.9.dp.toPx()))
                    }
                    if (rain > 0.01f) {
                        val n = (26 * rain).toInt()
                        for (i in 0 until n) {
                            val period = 900L + i * 53L
                            val cyc = now / period
                            val q = (now % period).toFloat() / period
                            val rr = Random((cyc * 131L + i * 977L).toInt())
                            val y = hz + 4.dp.toPx() + rr.nextFloat().pow(1.6f) * (h - hz) * 0.92f
                            ring(rr.nextFloat() * w, y, q, 14f, 0.32f * rain)
                        }
                    }
                    if (!reduce && rain < 0.3f) {
                        val period = 29_000L
                        val cyc = wall / period
                        val q = (wall % period).toFloat() / 2_400f
                        val rr = Random((cyc * 389L + 5L).toInt())
                        if (q < 1f && rr.nextFloat() < 0.6f) {
                            val fx = w * (0.08f + rr.nextFloat() * 0.84f)
                            val fy = hz + (0.15f + rr.nextFloat() * 0.5f) * (h - hz) * 0.6f
                            if (abs(fx - gx) > gs * 0.6f) {
                                ring(fx, fy, q, 30f, 0.38f)
                                ring(fx, fy, (q - 0.25f).coerceAtLeast(0f) / 0.75f, 22f, if (q > 0.25f) 0.3f else 0f)
                                // the fish itself: a tiny arc over the water at the start
                                if (q < 0.3f) {
                                    val k = q / 0.3f
                                    val s = 7.dp.toPx() * ((fy - hz) / max(h - hz, 1f) + 0.4f) * zoom
                                    val jx = fx - s + 2f * s * k
                                    val jy = fy - sin(PI.toFloat() * k) * s * 1.6f
                                    drawCircle(lerp(Color(0xFF1C2430), lineColor, 0.2f).copy(alpha = 0.7f * sin(PI.toFloat() * k)), s * 0.28f, Offset(jx, jy))
                                }
                            }
                        }
                    }
                    // the surface: small wavelets catching the light, tiny and dense far off, wider near us; the
                    // nearer one is, the faster it slides past as the camera travels (the water lies flat)
                    val waveletInk = lerp(lineColor, Color.White, 0.25f * dayK)
                    WAVELETS.forEachIndexed { index, v ->
                        val t = v[0]
                        val y = hz + 3.dp.toPx() + seedShape.waveletDepth(index) * (h - hz) * 0.95f
                        val depth = 0.6f + 1.2f * t
                        val u = (((v[1] + loop(60_000L + (v[3] * 30_000f).toLong()) * 0.25f - yaw * depth) % 1.4f) + 1.4f) % 1.4f - 0.2f
                        val x = u * w
                        val ww = (6f + 46f * t).dp.toPx() * v[2] * zoom
                        val bob = 0.5f + 0.5f * wave(3_900L + (v[3] * 2_000f).toLong(), v[3])
                        val a = (0.05f + 0.05f * e + 0.07f * dayK) * (0.35f + 0.65f * bob) * (1f - 0.35f * t)
                        if (a <= 0.005f || x < -ww || x > w + ww) return@forEachIndexed
                        val hh = ww * (0.16f + 0.06f * bob)
                        drawArc(
                            waveletInk.copy(alpha = a.coerceIn(0f, 1f)), 200f, 140f, false,
                            topLeft = Offset(x - ww / 2f, y - hh / 2f), size = Size(ww, hh),
                            style = Stroke((0.7f + 0.6f * t).dp.toPx(), cap = StrokeCap.Round),
                        )
                    }
                    // the ghost, mirrored: slices that sway a little, fading with depth
                    val phase = loop(GHOST_LOOP_MS) * TAU
                    val sat = max(max(ghostLit, b * 0.55f), max(max(hoverA.value * 0.4f, showtime.value), er * 0.6f)).coerceIn(0f, 1f)
                    val tone = lerp(OFF_GHOST, palette.ghostTone, sat)
                    if (gy + gs * 0.3f < hz) {
                        val l = ceil(gs * 2f).toInt().coerceAtLeast(1)
                        if (now - ghostRec[0] >= 40L || ghostRec[1] != l.toLong() || mirrorLayer.size.width != l) {
                            val shape = mascotShape(phase, motion)
                            val body = SolidColor(lerp(tone, Color.White, 0.55f))
                            val flame = SolidColor(tone)
                            mirrorLayer.compositingStrategy = androidx.compose.ui.graphics.layer.CompositingStrategy.Offscreen
                            mirrorLayer.record(this, layoutDirection, androidx.compose.ui.unit.IntSize(l, l)) {
                                translate((l - gs) / 2f, (l - gs) / 2f) {
                                    drawMascotShape(shape, gs, phase, er, motion, body, flame, 1f)
                                }
                                // the far end of the reflection (the head, once mirrored) fades into the water
                                drawRect(
                                    Brush.verticalGradient(0f to Color.Transparent, 0.45f to Color.White.copy(alpha = 0.35f), 0.85f to Color.White, startY = 0f, endY = l.toFloat()),
                                    blendMode = BlendMode.DstIn,
                                )
                            }
                        }
                        val small = 0.45f + 0.55f * smooth((gs - 70.dp.toPx()) / 120.dp.toPx())
                        val depth = ((2f * hz - gy) - hz) / max(h * 0.32f, 1f)
                        mirrorLayer.alpha = ((0.22f + 0.08f * ghostLit) * small * (1f - depth * 0.6f)).coerceIn(0f, 1f)
                        val sway = sin(TAU * loop(2_600)) * 1.5.dp.toPx() * motion
                        val lx = gx - l / 2f + sway
                        val ly = 2f * hz - (gy - l / 2f)
                        withTransform({ translate(lx, ly); scale(1f, -1f, Offset.Zero) }) { drawLayer(mirrorLayer) }
                    }
                    // the aurora's rays, mirrored near the horizon
                    if (showAurora) RAYS.forEach { r ->
                        val x = sx(r.x, DEPTH_AURORA)
                        if (x < -4f || x > w + 4f) return@forEach
                        val env = r.envelope
                        val bottom = sy(r.curtain.lift + r.curtain.amp * r.curtain.edge(r.x, ph1, ph2))
                        val tall = r.tall * r.curtain.height * skyH * zoom
                        val a = (0.12f * env * lit(x, bottom) * glowK).coerceIn(0f, 1f)
                        if (a <= 0.004f) return@forEach
                        val rw = r.width.dp.toPx()
                        withTransform({ translate(x, 2f * hz - bottom + tall); scale(rw, -tall, Offset.Zero) }) {
                            drawRect(RAY_FADE, size = Size(1f, 1f), alpha = a)
                        }
                    }

                    // horizon: a soft band of light and a hairline
                    val bandH = 6.dp.toPx()
                    drawRect(
                        Brush.verticalGradient(
                            0f to Color.Transparent, 0.5f to lineColor.copy(alpha = 0.12f + 0.16f * e), 1f to Color.Transparent,
                            startY = hz - bandH, endY = hz + bandH,
                        ),
                        topLeft = Offset(0f, hz - bandH), size = Size(w, bandH * 2f),
                    )
                    drawRect(lineColor.copy(alpha = 0.12f + 0.10f * e), topLeft = Offset(0f, hz), size = Size(w, max(1f, 0.8.dp.toPx())))

                    // ripples under the ghost, slowly widening
                    val rip = (gs / 195.dp.toPx()).coerceIn(0.4f, 1.5f)
                    for (i in 0 until 3) {
                        val q = (loop(5_200) + i / 3f) % 1f
                        val grow = 0.75f + 0.55f * q
                        val rx = gs * 0.42f * grow * (1f + i * 0.08f)
                        val ry = 5.6.dp.toPx() * rip * grow
                        val a = (0.07f + 0.20f * e) * sin(PI.toFloat() * q) * (1f + 0.6f * b)
                        if (a > 0.004f) drawOval(
                            lineColor.copy(alpha = a.coerceIn(0f, 1f)),
                            topLeft = Offset(gx - rx, hz + 2.dp.toPx() - ry), size = Size(rx * 2f, ry * 2f),
                            style = Stroke(1.dp.toPx()),
                        )
                    }
                    // connecting: rings run out over the water
                    if (b > 0.01f) for (i in 0 until 2) {
                        val q = (loop(1_500) + i * 0.5f) % 1f
                        val rx = gs * (0.3f + 1.5f * q)
                        val ry = rx * 0.05f
                        drawOval(
                            lineColor.copy(alpha = (1f - q) * 0.34f * b),
                            topLeft = Offset(gx - rx, hz + 3.dp.toPx() - ry), size = Size(rx * 2f, ry * 2f),
                            style = Stroke(1.2.dp.toPx()),
                        )
                    }
                    // glints right under the ghost
                    val glints = floatArrayOf(18f, -0.02f, 0.52f, 0.26f, 34f, 0.02f, 0.35f, 0.2f, 53f, -0.2f, 0.25f, 0.12f, 57f, 0.2f, 0.35f, 0.14f)
                    for (i in 0 until 4) {
                        val dy = glints[i * 4].dp.toPx() * rip
                        val gxi = gx + glints[i * 4 + 1] * gs + wave(6_000, i * 0.27f) * 5.dp.toPx() * motion
                        val half = glints[i * 4 + 2] * gs / 2f
                        val a = glints[i * 4 + 3] * (0.4f + 0.6f * e) * (0.6f + 0.4f * wave(2_300, i * 0.31f))
                        drawLine(lineColor.copy(alpha = a.coerceIn(0f, 1f)), Offset(gxi - half, hz + dy), Offset(gxi + half, hz + dy), 1.1.dp.toPx(), StrokeCap.Round)
                    }
                }
            }

            // ---- the near shore: lily pads on the water, reeds and cattails in the corners, all swaying a little
            if (hz < h - 40.dp.toPx()) {
                val waterH = h - max(hz, 0f)
                val padC = lerp(LILY_PAD_NIGHT, muted(LILY_PAD, vivid), dayK)
                val padRim = lerp(padC, Color.White, 0.18f + 0.1f * dayK)
                LILIES.forEach { lp ->
                    val y = max(hz, 0f) + lp[1] * waterH + wave(5_200, lp[0]) * 1.2.dp.toPx() * motion
                    val x = cx + (lp[0] - 0.5f - yaw * 1.3f) * w * zoom
                    val r = lp[2].dp.toPx() * zoom * (0.55f + 0.6f * lp[1])
                    if (x < -r * 2f || x > w + r * 2f) return@forEach
                    val sq = 0.36f
                    val turn = lp[3] + wave(9_000, lp[0] * 3f) * 6f * motion
                    // its dark reflection-shadow, the pad (a disc with a notch), a light rim
                    drawOval(Color.Black.copy(alpha = 0.18f), Offset(x - r * 1.05f, y - r * sq + 1.5.dp.toPx()), Size(r * 2.1f, r * 2f * sq))
                    withTransform({ scale(1f, sq, Offset(x, y)) }) {
                        drawArc(padC, turn + 14f, 332f, true, Offset(x - r, y - r), Size(r * 2f, r * 2f))
                        drawArc(padRim.copy(alpha = 0.35f), turn + 14f, 332f, false, Offset(x - r, y - r), Size(r * 2f, r * 2f), style = Stroke(0.9.dp.toPx() / sq))
                        drawLine(padRim.copy(alpha = 0.18f), Offset(x, y), Offset(x + cos((turn + 180f) * PI.toFloat() / 180f) * r * 0.85f, y + sin((turn + 180f) * PI.toFloat() / 180f) * r * 0.85f), 0.8.dp.toPx() / sq)
                    }
                    if (lp[4] > 0.5f) {
                        // a water lily: a few pale petals, glowing a little at night
                        val petal = lerp(Color(0xFFF3D5E2), Color(0xFFFFF4F8), dayK).let { muted(it, 0.5f + 0.5f * vivid) }
                        val fr = r * 0.34f
                        val fy = y - fr * 0.35f
                        if (dayK < 0.6f) drawCircle(Brush.radialGradient(listOf(petal.copy(alpha = 0.22f * (1f - dayK)), Color.Transparent), Offset(x, fy), fr * 3.2f), fr * 3.2f, Offset(x, fy))
                        for (k in 0 until 6) {
                            val ang = (k * 60f + lp[3]) * PI.toFloat() / 180f
                            drawOval(petal.copy(alpha = 0.9f), Offset(x + cos(ang) * fr * 0.55f - fr * 0.42f, fy + sin(ang) * fr * 0.25f - fr * 0.55f), Size(fr * 0.84f, fr * 1.1f))
                        }
                        drawCircle(Color(0xFFF2C14E).copy(alpha = 0.95f), fr * 0.26f, Offset(x, fy - fr * 0.1f))
                    }
                }
                // reeds: rooted below the screen's bottom corners
                val reedC = lerp(REED_NIGHT, muted(REED_DAY, vivid), dayK)
                val rim = lerp(moonTint.copy(alpha = 0.22f * moonPower), sunTint.copy(alpha = 0.3f * sunVis), dayK)
                REEDS.forEach { rd ->
                    val left = rd[0] < 0f
                    val bx = if (left) rd[1].dp.toPx() else w - rd[1].dp.toPx()
                    val by = h + 6.dp.toPx()
                    val tall = rd[2].dp.toPx() * (0.85f + 0.15f * zoom)
                    val lean = (if (left) 1f else -1f) * rd[3] * tall * 0.35f + (wind * 6f + wave(4_600L + (rd[4] * 1_500f).toLong(), rd[4]) * 4f).dp.toPx() * motion
                    val tx = bx + lean
                    val ty = by - tall
                    val ctrl = Offset(bx + lean * 0.15f, by - tall * 0.55f)
                    birdPath.reset()
                    when (rd[5].toInt()) {
                        1 -> {
                            // a blade: a narrow leaf curving over
                            val wdt = 3.2.dp.toPx()
                            birdPath.moveTo(bx - wdt, by)
                            birdPath.quadraticTo(ctrl.x - wdt * 0.6f, ctrl.y, tx + lean * 0.25f, ty + tall * 0.06f)
                            birdPath.quadraticTo(ctrl.x + wdt * 0.6f, ctrl.y, bx + wdt, by)
                            birdPath.close()
                            drawPath(birdPath, reedC)
                        }
                        else -> {
                            birdPath.moveTo(bx, by)
                            birdPath.quadraticTo(ctrl.x, ctrl.y, tx, ty)
                            drawPath(birdPath, reedC, style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round))
                            drawPath(birdPath, rim, style = Stroke(0.6.dp.toPx(), cap = StrokeCap.Round))
                            if (rd[5].toInt() == 2) {
                                // a cattail head just under the tip
                                val hx = bx + (tx - bx) * 0.86f
                                val hy = by + (ty - by) * 0.86f
                                val ang = atan2(ty - by, tx - bx) * 180f / PI.toFloat() + 90f
                                withTransform({ rotate(ang, Offset(hx, hy)) }) {
                                    val cw = 5.dp.toPx()
                                    val ch = 18.dp.toPx() * (0.8f + 0.2f * zoom)
                                    drawRoundRect(lerp(Color(0xFF0B0907), muted(Color(0xFF5A3A22), vivid), dayK), Offset(hx - cw / 2f, hy - ch / 2f), Size(cw, ch), androidx.compose.ui.geometry.CornerRadius(cw / 2f))
                                }
                            }
                        }
                    }
                }
            }

            snow(1)

            // ---- the ban: everything drawn so far (sky, moon, its path, islands, water) takes a blood-red hue
            // and darkens a little; the ghost is drawn after this, so it keeps its own cloth and glares red.
            if (blood > 0.005f) {
                drawRect(Color(0xFFC0121F), blendMode = BlendMode.Color, alpha = blood)
                drawRect(Color(0xFF5E0410), blendMode = BlendMode.Multiply, alpha = 0.4f * blood)
            }

            // ---- the ghost
            run {
                val phase = loop(GHOST_LOOP_MS) * TAU
                val bob = gs * 0.035f * (if (reduce) 0.3f else 1f) * wave(5_200) * (0.45f + 0.55f * max(e, b))
                val blink = run {
                    val t = (now % 4_800L).toInt()
                    when {
                        t < 4_300 -> 1f
                        t < 4_400 -> 1f - 0.92f * (t - 4_300) / 100f
                        t < 4_520 -> 0.08f + 0.92f * (t - 4_400) / 120f
                        else -> 1f
                    }
                }
                val sq = rig.squish.value
                val expr = rig.expr
                val hv = hoverA.value
                val show = showtime.value
                val awake = max(max(ghostLit, b), max(max(hv * 0.9f, show), er))
                val sleepy = if (expr != GhostExpr.NONE || show > 0.05f) 0f else (1f - awake)
                val doze = smooth((sleepy - 0.55f) / 0.4f)
                val sat = max(max(ghostLit, b * 0.55f), max(max(hv * 0.4f, show), er * 0.6f)).coerceIn(0f, 1f)
                val tone = lerp(lerp(OFF_GHOST, palette.ghostTone, sat), Color(0xFFFF9AA9), er * 0.55f)
                val scaleK = press.value * (1f + 0.045f * beat)
                val l = ceil(gs * 2f).toInt().coerceAtLeast(1)
                if (now - ghostRec[0] >= 40L || ghostRec[1] != l.toLong() || ghostLayer.size.width != l) {
                    ghostRec[0] = now
                    ghostRec[1] = l.toLong()
                    val waveR = rig.waveR.value
                    val waveL = rig.waveL.value
                    // Offscreen: the layer is kept as a picture and only re-rendered when re-recorded, every other
                    // frame just shows it.
                    ghostLayer.compositingStrategy = androidx.compose.ui.graphics.layer.CompositingStrategy.Offscreen
                    ghostLayer.record(this, layoutDirection, androidx.compose.ui.unit.IntSize(l, l)) {
                        val inset = (l - gs) / 2f
                        withTransform({
                            translate(inset + look.x * gs * 0.015f, inset + look.y * gs * 0.01f - sq * gs * 0.06f)
                            scale(1f + 0.14f * sq, 1f - 0.14f * sq, Offset(gs / 2f, gs * 0.82f))
                        }) {
                            drawMascot(
                                gs, blink, ghostLit, er, tone, sleepy, look, expr, sing, show,
                                phase, waveR, waveL, motion, doze = doze, mono = 1f - sat,
                                rage = blood * (0.78f + 0.22f * wave(2_600)),
                            )
                        }
                    }
                }
                withTransform({
                    rotate(heading * lift * 13f, Offset(gx, gy))
                    scale(scaleK, scaleK, Offset(gx, gy))
                    translate(gx - l / 2f, gy - l / 2f + bob)
                }) { drawLayer(ghostLayer) }
                // connecting: a sonar ring around the ghost
                if (b > 0.01f) {
                    val q = loop(1_500)
                    drawCircle(palette.light.copy(alpha = (1f - q) * 0.22f * b), gs * (0.46f + 0.55f * q), Offset(gx, gy), style = Stroke(1.4.dp.toPx()))
                }
            }

            // ---- fireflies
            val fa = ghostLit * e * (0.3f + 0.7f * nightK) * (1f - 0.6f * rain)
            if (fa > 0.01f) {
                for (i in 0 until FIREFLIES.size / 2) {
                    val fx = gx + FIREFLIES[i * 2] * gs + gs * 0.035f * wave(7_000, i * 0.13f) * motion
                    val fy = gy + FIREFLIES[i * 2 + 1] * gs + gs * 0.03f * wave(9_100, i * 0.29f + 0.25f) * motion
                    val tw = 0.45f + 0.55f * (0.5f + 0.5f * wave(3_100, i * 0.37f))
                    val a = (fa * tw * (1f + beat * 0.6f)).coerceIn(0f, 1f)
                    val core = (1.0f + (i % 3) * 0.4f).dp.toPx() * (0.7f + 0.3f * zoom)
                    val col = if (i % 2 == 0) Color(0xFFEFE9FF) else palette.light
                    val gr = core * 4.5f
                    withTransform({ translate(fx, fy); scale(gr, gr, Offset.Zero) }) { drawCircle(DOT_GLOW, 1f, Offset.Zero, alpha = a, blendMode = BlendMode.Plus) }
                    drawCircle(col.copy(alpha = a), core, Offset(fx, fy))
                }
            }

            snow(2)
            rainLayer(1)
        }
        content()
    }
}
