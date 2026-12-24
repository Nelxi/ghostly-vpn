package app.ghostly.ui.components

import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import app.ghostly.ui.theme.Ghost
import app.ghostly.ui.theme.LocalReduceMotion
import app.ghostly.ui.theme.Motion
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * The app's card: a plate over the night. Translucent dark ink (the scene shows through a little), a hairline
 * edge, a top edge that catches the light of the sky (violet once protected, the colour fading in with the
 * scene), one soft shadow tinted like the night, and a cursor spotlight on desktop.
 * [strong]: a slightly denser plate for the one that matters most on a screen.
 */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(Radius.card),
    padding: Dp = 18.dp,
    strong: Boolean = false,
    glow: Color? = null,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = Ghost.colors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val lit by animateFloatAsState(if (hovered) 1f else 0f, Motion.quick(260))
    var m = modifier
    if (onClick != null) m = m.pressScale(interaction, 0.98f, hover = 1.006f)
    m = m.softShadow(shape, if (strong) 0.9f else 0.7f).plate(shape, strong) { lit }
    if (glow != null) m = m.background(Brush.radialGradient(listOf(glow.copy(alpha = 0.13f), Color.Transparent)))
    val stageForCard = app.ghostly.ui.stage.LocalStage.current
    if (stageForCard != null) m = m.drawWithContent {
        drawContent()
        val a = stageForCard.a
        val k = a.beat * 0.35f * (1f - a.mood * 0.6f)
        if (k > 0.02f) drawRect(Brush.verticalGradient(listOf(c.accent.copy(alpha = 0.22f * k), Color.Transparent), endY = size.height * 0.5f))
    }
    m = m.spotlight(c.accent)
    m = if (onClick != null) m.hoverSound().clickable(interactionSource = interaction, indication = null, onClick = onClick)
    else m.hoverable(interaction) // plain cards light up under the cursor too, like the site
    Column(m.padding(padding), content = content)
}

/**
 * A plate over the night (cards, the dock, the sidebar, pills): clipped to [shape], translucent ink, the
 * lit top edge and a hairline border. [lit] 0..1 (hover) warms the border towards the accent.
 */
fun Modifier.plate(shape: Shape, strong: Boolean = false, lit: () -> Float = { 0f }): Modifier =
    smokedSurface(shape, if (strong) PlateDepth.STRONG else PlateDepth.CARD, hover = lit)

internal fun Modifier.insetPlate(shape: Shape, statusEdge: Color? = null): Modifier =
    smokedSurface(shape, PlateDepth.INSET, statusEdge)

internal fun Modifier.dialogPlate(shape: Shape): Modifier = smokedSurface(shape, PlateDepth.SHEET)

private fun Modifier.smokedSurface(shape: Shape, depth: PlateDepth, statusEdge: Color? = null, hover: () -> Float = { 0f }): Modifier = composed {
    // The plate changes once with the theme. It never observes the lake's frame clock.
    val c = Ghost.colors
    val surface = smokedPlate(c.lit > .5f, depth)
    val hoverColour = lerp(Color.White, c.accent, .30f)
    val lake = LocalLakeGlass.current
    val panelLayer = androidx.compose.ui.graphics.rememberGraphicsLayer()
    var coords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    onGloballyPositioned { coords = it }.clip(shape).drawWithCache {
        val effect=glassSceneEffect(listOf(androidx.compose.ui.geometry.Rect(0f,0f,size.width,size.height)),density)
        val width = size.width.coerceAtLeast(1f)
        val height = size.height.coerceAtLeast(1f)
        val end = Offset(width * .29f, height)
        val face = Brush.linearGradient(0f to surface.top, .47f to surface.body, 1f to surface.foot, end = end)
        val rim = Brush.linearGradient(0f to surface.rimTop, .45f to surface.rimSide, 1f to surface.rimFoot,
            end = Offset(width * .70f, height))
        // A narrow inner bevel: alternating dark and silver across the same contour suggests thickness
        // without sampling the backdrop, rendering a second scene or allocating an offscreen surface.
        val bevel = Brush.linearGradient(listOf(Color.Black.copy(alpha = .24f), Color.White.copy(alpha = .085f)),
            end = Offset(width * .65f, height))
        // These are optical absorption / edge reflections over a displaced background image,
        // not an attempt to paint the image with a gradient. The opaque fallback is independent.
        val absorption = when(depth) {
            PlateDepth.CARD -> .32f; PlateDepth.STRONG -> .30f; PlateDepth.INSET -> .48f; PlateDepth.SHEET -> .64f
        }
        val tint = Brush.linearGradient(0f to surface.top.copy(alpha=absorption+.06f),
            .50f to surface.body.copy(alpha=absorption), 1f to surface.foot.copy(alpha=absorption+.07f), end=end)
        val bevelStroke = Stroke(width = 3.8.dp.toPx())
        val outline = shape.createOutline(size, layoutDirection, this)
        // The existing shape clip removes the outer half; visible width remains one dp.
        val stroke = Stroke(width = 2f * 1.dp.toPx())
        onDrawWithContent {
            val sampled = lake?.sampler
            val drawable = sampled != null && size.width >= 2 && size.height >= 2
            val inline = drawable && usesInlineGlassBackdrop && effect != null &&
                inlineGlassAvailable(lake, coords) && drawGlassBackdrop(effect)
            // A native backdrop needs no scene-to-pane projection: the canvas already has it.
            val pos = if (drawable && !inline) opticalPlacement(lake, coords) else null
            if (sampled != null && drawable && (inline || pos != null)) {
                if(!inline) {
                    lake.frame
                    val placement = checkNotNull(pos)
                    val det=placement.dx.x*placement.dy.y-placement.dx.y*placement.dy.x
                    if(kotlin.math.abs(det)>0.0001f) {
                        val m=androidx.compose.ui.graphics.Matrix()
                        m.values[0]=placement.dy.y/det*sampled.full.width/sampled.width
                        m.values[1]=-placement.dx.y/det*sampled.full.width/sampled.width
                        m.values[4]=-placement.dy.x/det*sampled.full.height/sampled.height
                        m.values[5]=placement.dx.x/det*sampled.full.height/sampled.height
                        m.values[12]=(-placement.dy.y*placement.origin.x+placement.dy.x*placement.origin.y)/det
                        m.values[13]=(placement.dx.y*placement.origin.x-placement.dx.x*placement.origin.y)/det
                        panelLayer.renderEffect=effect
                        panelLayer.record(this,layoutDirection,androidx.compose.ui.unit.IntSize(size.width.toInt(),size.height.toInt())) {
                            withTransform({ transform(m) }) { drawLayer(sampled.layer) }
                        }
                        drawLayer(panelLayer)
                    }
                }
                if (!lake.reportedFirstDraw) {
                    lake.reportedFirstDraw = true; noteFirstGlassDraw(sampled.width, sampled.height)
                }
                drawRect(tint)
            } else drawRect(face)
            drawContent()
            if (depth != PlateDepth.INSET) drawOutline(outline, bevel, style = bevelStroke)
            if (statusEdge != null) drawOutline(outline, statusEdge, style = stroke)
            else drawOutline(outline, rim, style = stroke)
            // Read only here: an existing hover transition redraws, without rebuilding gradients or layout.
            val k = hover().coerceIn(0f, 1f)
            if (k > 0f) drawOutline(outline, hoverColour, alpha = .19f * k, style = stroke)
        }
    }
}

/** A soft coloured glow under a lit control. */
fun Modifier.glowShadow(shape: Shape, color: Color, weight: Float = 1f): Modifier {
    if (weight <= 0f) return this
    return outsideShadow(shape) { Shadow(17.dp, color.copy(alpha = 0.42f * weight), offset = DpOffset(0.dp, 5.dp)) }
}

/**
 * Springy "dock" feel: lifts a little under the mouse, shrinks while held, overshoots on release.
 * Also switches the cursor to a hand on desktop.
 */
fun Modifier.pressScale(interaction: MutableInteractionSource, pressed: Float = 0.94f, hover: Float = 1.04f): Modifier = composed {
    val isPressed by interaction.collectIsPressedAsState()
    val isHovered by interaction.collectIsHoveredAsState()
    val scale by animateFloatAsState(
        when {
            isPressed -> pressed
            isHovered -> hover
            else -> 1f
        },
        Motion.bouncy(),
    )
    pointerHoverIcon(PointerIcon.Hand).graphicsLayer { scaleX = scale; scaleY = scale }
}

/** Soft light that follows the cursor across a surface (the site's card spotlight). No-op on touch. */
fun Modifier.spotlight(color: Color, radius: Dp = 240.dp): Modifier = composed {
    var pos by remember { mutableStateOf(Offset.Zero) }
    var inside by remember { mutableStateOf(false) }
    val a by animateFloatAsState(if (inside) 1f else 0f, tween(if (inside) 220 else 520))
    pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val e = awaitPointerEvent()
                when (e.type) {
                    PointerEventType.Enter, PointerEventType.Move -> {
                        // Only mouse hover counts; touch drags would leave a light trail.
                        if (e.changes.none { it.pressed } || inside) {
                            pos = e.changes.first().position
                            inside = e.type == PointerEventType.Move || e.type == PointerEventType.Enter
                        }
                    }
                    PointerEventType.Exit -> inside = false
                }
            }
        }
    }.drawWithCache {
        val light = HoverSpotlight(radius.toPx())
        onDrawWithContent {
            drawContent()
            if (a > 0.01f) light.draw(this, color.copy(alpha = 0.13f * a), pos)
        }
    }
}

/** Reuse the last exact gradient as the pointer moves. Fade-in colours are not quantized. */
internal class HoverSpotlight(private val radius: Float) {
    private var lastColor = Color.Unspecified
    private var cached: Brush? = null

    internal fun brush(color: Color): Brush {
        val old = cached
        if (old != null && color == lastColor) return old
        return Brush.radialGradient(listOf(color, Color.Transparent), Offset.Zero, radius).also {
            lastColor = color
            cached = it
        }
    }

    fun draw(scope: androidx.compose.ui.graphics.drawscope.DrawScope, color: Color, pos: Offset) {
        with(scope) {
            val gradient = brush(color)
            translate(left = pos.x, top = pos.y) { drawCircle(gradient, radius, Offset.Zero) }
        }
    }
}

/**
 * Staggered entrance: fade + rise, [index] sets the delay. [enabled] = false shows the item at once —
 * lazy lists pass false for rows that were already seen, so fast scrolling doesn't replay it.
 */
fun Modifier.appear(index: Int, step: Long = 35L, enabled: Boolean = true): Modifier = composed {
    if (!enabled) return@composed this
    val reduce = LocalReduceMotion.current
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay((index.coerceAtMost(14) * step))
        shown = true
    }
    val p by animateFloatAsState(if (shown) 1f else 0f, if (reduce) tween(200) else Motion.bouncy())
    graphicsLayer {
        // Motion only, no alpha: a fade renders through an offscreen buffer clipped to the card's box (the
        // shadow gets cut, then pops), and ModulateAlpha doesn't reach child layers (the text shows at once
        // while the shadow lags). A card with its shadow is fully drawn from the first frame instead.
        translationY = (1f - p) * 18.dp.toPx()
        val s = 0.96f + 0.04f * p
        scaleX = s; scaleY = s
    }
}

/** Diagonal light band that sweeps across a surface each time the cursor enters it (the site's button shine). */
fun Modifier.sheen(interaction: MutableInteractionSource, color: Color = Color.White, strength: Float = 0.26f): Modifier = composed {
    val hovered by interaction.collectIsHoveredAsState()
    val reduce = LocalReduceMotion.current
    val p = remember { Animatable(1f) }
    LaunchedEffect(hovered) {
        if (hovered && !reduce) {
            p.snapTo(0f)
            p.animateTo(1f, tween(760, easing = FastOutSlowInEasing))
        }
    }
    drawWithContent {
        drawContent()
        val v = p.value
        if (v < 0.999f) {
            val band = size.width * 0.32f
            val x = -band + (size.width + band * 2) * v
            drawRect(
                Brush.linearGradient(
                    listOf(Color.Transparent, color.copy(alpha = strength), Color.Transparent),
                    start = Offset(x - band, 0f), end = Offset(x + band, size.height),
                ),
            )
        }
    }
}

/** A light arc that orbits the border of the selected item (fades in/out with [active]). */
fun Modifier.orbitBorder(active: Boolean, color: Color, corner: Dp, width: Dp = 1.5.dp): Modifier = composed {
    val a by animateFloatAsState(if (active) 1f else 0f, tween(450))
    val reduce = LocalReduceMotion.current
    val phase = if (active && !reduce) ambientFloat(0f, 1f, 3400, LinearEasing) else null
    drawWithContent {
        drawContent()
        if (a > 0.01f) {
            val position = phase?.value ?: 0.125f
            val n = 36
            val stops = Array(n + 1) { i ->
                val x = i.toFloat() / n
                val d = abs(x - position).let { min(it, 1f - it) }
                x to color.copy(alpha = a * (1f - d / 0.17f).coerceIn(0f, 1f))
            }
            val sw = width.toPx()
            drawRoundRect(
                Brush.sweepGradient(*stops, center = center),
                topLeft = Offset(sw / 2, sw / 2), size = Size(size.width - sw, size.height - sw),
                cornerRadius = CornerRadius(corner.toPx() - sw / 2), style = Stroke(sw),
            )
        }
    }
}

@Composable
fun Hairline(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().background(Ghost.colors.line))
}


/** Server-tunable shadow look (design.json `shadow` / `shadowSoft`); snapshot state, so a change redraws. */
object ShadowLook {
    var strength by androidx.compose.runtime.mutableFloatStateOf(app.ghostly.core.design.DesignTokens().shadow)
    var spread by androidx.compose.runtime.mutableFloatStateOf(app.ghostly.core.design.DesignTokens().shadowSoft)
}

/** Soft shadow for a plate, scaled by the server-tunable [ShadowLook]. */
fun Modifier.softShadow(shape: Shape, weight0: Float = 1f): Modifier = outsideShadow(shape) {
    val weight = weight0 * ShadowLook.strength.coerceAtMost(1.2f)
    val s = ShadowLook.spread
    Shadow(
        radius = (11f * s).coerceAtMost(23f).dp,
        color = Color(0xFF030207).copy(alpha = 0.5f * weight),
        offset = DpOffset(0.dp, (3f * s).coerceAtMost(7f).dp),
    )
}

/** Cache the blurred mask and draw it outside the outline so it never darkens translucent content. */
private fun Modifier.outsideShadow(shape: Shape, shadow: () -> Shadow): Modifier = drawWithCache {
    val style = shadow()
    if (style.color.alpha <= 0.001f) return@drawWithCache onDrawBehind {}
    val cut = androidx.compose.ui.graphics.Path().apply { addOutline(shape.createOutline(size, layoutDirection, this@drawWithCache)) }
    val painter = obtainShadowContext().createDropShadowPainter(shape, style)
    onDrawBehind {
        clipPath(cut, androidx.compose.ui.graphics.ClipOp.Difference) {
            with(painter) { draw(size) }
        }
    }
}

/** Fade the draw operations directly so their shadows can extend past the layout bounds. */
@Composable
fun Modifier.pageFade(scope: androidx.compose.animation.AnimatedVisibilityScope, inMs: Int, outMs: Int): Modifier {
    val a by scope.transition.animateFloat(
        transitionSpec = {
            if (targetState == androidx.compose.animation.EnterExitState.Visible) tween(inMs) else tween(outMs)
        },
        label = "pageFade",
    ) { if (it == androidx.compose.animation.EnterExitState.Visible) 1f else 0f }
    return graphicsLayer {
        alpha = a
        compositingStrategy = CompositingStrategy.ModulateAlpha
    }
}
