package app.ghostly.ui.components

import androidx.compose.runtime.*
import androidx.compose.foundation.Canvas
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlin.math.*

/** Only the world behind the interface. One low-frequency, prefrosted sampler per scene, not per control. */
internal class LakeGlass {
    var sampler by mutableStateOf<GlassSampler?>(null)
    var scene: LayoutCoordinates? = null
    var pending = false
    var unavailable = false
    var last = Long.MIN_VALUE
    var captures = 0
    var reportedFirstDraw = false
    val requests = Channel<IntSize>(Channel.CONFLATED)
}
internal val LocalLakeGlass = staticCompositionLocalOf<LakeGlass?> { null }
internal expect fun noteFirstGlassDraw(width: Int, height: Int)
internal expect fun filteredGlassShader(image: ImageBitmap): Shader
internal class GlassSampler(val image: ImageBitmap, val full: IntSize) {
    val width = image.width
    val height = image.height
    val paint = Paint().apply {
        color = Color.White
        shader = filteredGlassShader(image)
        filterQuality = FilterQuality.Low
    }
}

@Composable
internal fun LakeSceneCanvas(modifier: Modifier, lake: LakeGlass, time: State<Long>, drawWorld: DrawScope.() -> Unit) {
    val source = rememberGraphicsLayer()
    val soft = rememberGraphicsLayer()
    val snapshot = rememberGraphicsLayer()
    val mix = remember { Paint().apply { alpha = .40f } }
    LaunchedEffect(lake, snapshot) {
        for (extent in lake.requests) {
            try {
                val image = snapshot.toImageBitmap()
                lake.sampler = GlassSampler(image, extent)
                lake.captures++
            } catch (e: CancellationException) { throw e }
            catch (_: IllegalStateException) { lake.unavailable = true }
            catch (_: UnsupportedOperationException) { lake.unavailable = true }
            finally { lake.pending = false }
        }
    }
    Canvas(modifier.onGloballyPositioned { lake.scene = it }) {
        val w = size.width.roundToInt()
        val h = size.height.roundToInt()
        val extent = IntSize(w, h)
        val now = time.value
        if (w < 2 || h < 2 || lake.pending || lake.unavailable ||
            (lake.last != Long.MIN_VALUE && now >= lake.last && now-lake.last < 240L && lake.sampler?.full == extent)) {
            drawWorld()
        } else {
            // Record the real background at the ORIGINAL size. Never rerun
            // the scene's mutable camera/ghost painter at the smaller snapshot dimensions.
            source.record(this, layoutDirection, extent) { drawWorld() }
            drawLayer(source)
            val s = minOf(1f / (4.5f * density), 360f / max(w,h))
            val sw = (w*s).roundToInt().coerceAtLeast(2)
            val sh = (h*s).roundToInt().coerceAtLeast(2)
            val small = IntSize(sw, sh)
            soft.renderEffect = BlurEffect(1.05f, 1.05f, TileMode.Clamp)
            soft.record(this, layoutDirection, small) {
                withTransform({ scale(sw.toFloat()/w, sh.toFloat()/h, Offset.Zero) }) { drawLayer(source) }
            }
            snapshot.record(this, layoutDirection, small) {
                drawLayer(soft)
                // Bound the glass's diffuse luminance without whitening the night, preserving low/midtones.
                // This copy belongs ONLY to glass. It never replaces the visible full-colour background.
                drawRect(Color(0xFF414651), blendMode = BlendMode.Darken)
                // Soft highlight roll-off, NOT a flat per-channel cap: retain 40% of variation above the knee.
                drawContext.canvas.saveLayer(Rect(0f,0f,sw.toFloat(),sh.toFloat()), mix)
                drawLayer(soft)
                drawContext.canvas.restore()
                drawRect(Color.Black.copy(alpha=.28f))
            }
            lake.pending = true
            lake.last = now
            lake.requests.trySend(extent)
        }
    }
}

internal data class OpticalPlacement(val origin: Offset, val dx: Offset, val dy: Offset)

internal fun opticalPlacement(lake: LakeGlass?, panel: LayoutCoordinates?): OpticalPlacement? {
    val scene = lake?.scene ?: return null
    if (!scene.isAttached || panel?.isAttached != true) return null
    val sameRoot=scene.findRootCoordinates() === panel.findRootCoordinates()
    fun point(offset: Offset): Offset {
        if (sameRoot) return scene.localPositionOf(panel, offset)
        // Our OWN popup can have a separate layout root. Only transfer its geometry. Pixels
        // still come exclusively from the app-owned NightScene; never sample a desktop/window.
        val screen=panel.localToScreen(offset)
        return if (screen.isSpecified) scene.screenToLocal(screen) else Offset.Unspecified
    }
    val origin = point(Offset.Zero)
    if (!origin.isSpecified) return null
    if (!sameRoot && (origin.x >= scene.size.width || origin.y >= scene.size.height ||
                origin.x+panel.size.width <= 0f || origin.y+panel.size.height <= 0f)) return null
    val ax = point(Offset(1f, 0f)) - origin
    val ay = point(Offset(0f, 1f)) - origin
    return if (origin.isSpecified && ax.isSpecified && ay.isSpecified) OpticalPlacement(origin, ax, ay) else null
}

/** A rounded lens is a non-uniform displacement field: strong signed shift at the edge,
 * a small magnification in the body. The texture coordinates point into the actual scene. */
internal fun lensMesh(size: Size, dp: Float, p: OpticalPlacement, image: GlassSampler): Vertices {
    val w = size.width; val h = size.height
    val reach = minOf(20f*dp, min(w,h)*.42f)
    fun axis(v: Float) = listOf(0f, reach*.24f, reach*.58f, reach, v*.50f, v-reach, v-reach*.58f, v-reach*.24f, v)
    val xs = axis(w); val ys = axis(h)
    val points = ArrayList<Offset>(81); val uv = ArrayList<Offset>(81)
    val colours = ArrayList<Color>(81); val indices = ArrayList<Int>(384)
    val kx=image.width.toFloat()/image.full.width; val ky=image.height.toFloat()/image.full.height
    fun edge(x: Float,v: Float): Float {
        val distance=min(x,v-x); val near=(1f-distance/reach).coerceIn(0f,1f)
        return (if (x<v*.5f) 1f else -1f)*near*near
    }
    for (y in ys) for (x in xs) {
        val ox = edge(x,w)*min(15f*dp,w*.14f) + (w*.5f-x)*.025f
        val oy = edge(y,h)*min(15f*dp,h*.14f) + (h*.5f-y)*.025f + edge(x,w)*min(8f*dp,h*.08f)
        val world = p.origin + p.dx*(x+ox) + p.dy*(y+oy)
        points.add(Offset(x,y)); uv.add(Offset(world.x*kx,world.y*ky)); colours.add(Color.White)
    }
    for (y in 0..7) for(x in 0..7) {
        val a=y*9+x; val b=a+1; val c=a+9; val d=c+1
        indices.add(a);indices.add(b);indices.add(c);indices.add(b);indices.add(d);indices.add(c)
    }
    return Vertices(VertexMode.Triangles,points,uv,colours,indices)
}
