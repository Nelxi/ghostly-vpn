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
import kotlin.math.*

/** Only the world behind the interface. One frame-driven, prefrosted sampler per scene, not per control. */
internal class LakeGlass {
    var sampler by mutableStateOf<GlassSampler?>(null)
    var frame by mutableLongStateOf(0L)
    var scene: LayoutCoordinates? = null
    var last = Long.MIN_VALUE
    var captures = 0
    var reportedFirstDraw = false
}
internal val LocalLakeGlass = staticCompositionLocalOf<LakeGlass?> { null }
internal expect fun noteFirstGlassDraw(width: Int, height: Int)
internal expect fun filteredGlassShader(image: ImageBitmap): Shader
internal expect val usesInlineGlassBackdrop: Boolean
internal expect fun DrawScope.drawGlassBackdrop(effect: RenderEffect): Boolean
internal expect fun glassSceneEffect(rects: List<Rect>, density: Float): RenderEffect?
internal fun glassSceneShader(count: Int) = """
uniform shader content;
uniform float4 panes[${count.coerceAtLeast(1)}];
uniform float dp;
half4 main(float2 p) {
 float2 q=p;
 for(int i=0;i<${count};i++) {
  float4 r=panes[i];float2 local=p-r.xy;float2 extent=r.zw-r.xy;
  if(local.x>=0.0 && local.y>=0.0 && local.x<=extent.x && local.y<=extent.y) {
   float reach=min(20.0*dp,min(extent.x,extent.y)*0.42);
   float2 near=clamp(1.0-min(local,extent-local)/reach,0.0,1.0);
   float2 edge=sign(extent*0.5-local)*near*near;
   q += edge*min(float2(15.0*dp),extent*0.14)+(extent*0.5-local)*0.025;
   q.y+=edge.x*min(8.0*dp,extent.y*0.08);break;
  }
 }
 return content.eval(q);
}
"""
internal class GlassSampler(val layer: androidx.compose.ui.graphics.layer.GraphicsLayer, val full: IntSize, val width: Int, val height: Int)

@Composable
internal fun LakeSceneCanvas(modifier: Modifier, lake: LakeGlass, time: State<Long>, drawWorld: DrawScope.() -> Unit) {
    val source = rememberGraphicsLayer()
    val soft = rememberGraphicsLayer()
    val snapshot = rememberGraphicsLayer()
    val mix = remember { Paint().apply { alpha = .40f } }
    Canvas(modifier.onGloballyPositioned { lake.scene = it }) {
        val extent = IntSize(size.width.roundToInt(), size.height.roundToInt())
        if (extent.width < 2 || extent.height < 2) return@Canvas
        val now = time.value
        if (usesInlineGlassBackdrop) {
            // Desktop glass samples the current canvas directly. Recording the whole
            // world into another layer here adds work without supplying any sampler.
            drawWorld()
            if(lake.sampler?.full!=extent) lake.sampler=GlassSampler(snapshot,extent,extent.width,extent.height)
            if(lake.last!=now) {lake.last=now;lake.captures++;lake.frame++}
            return@Canvas
        }
        source.record(this, layoutDirection, extent) { drawWorld() }
        drawLayer(source)
        if (lake.last != now || lake.sampler?.full != extent) {
            val s = minOf(1f / (4.5f * density), 360f / max(extent.width,extent.height))
            val small = IntSize((extent.width*s).roundToInt().coerceAtLeast(2),(extent.height*s).roundToInt().coerceAtLeast(2))
            soft.renderEffect = BlurEffect(1.05f,1.05f,TileMode.Clamp)
            soft.record(this,layoutDirection,small) {
                withTransform({scale(small.width.toFloat()/extent.width,small.height.toFloat()/extent.height,Offset.Zero)}) { drawLayer(source) }
            }
            snapshot.record(this,layoutDirection,small) {
                drawLayer(soft)
                drawRect(Color(0xFF414651),blendMode=BlendMode.Darken)
                drawContext.canvas.saveLayer(Rect(0f,0f,small.width.toFloat(),small.height.toFloat()),mix)
                drawLayer(soft)
                drawContext.canvas.restore()
                drawRect(Color.Black.copy(alpha=.28f))
            }
            if(lake.sampler?.full != extent) lake.sampler=GlassSampler(snapshot,extent,small.width,small.height)
            lake.last=now; lake.captures++; lake.frame++
        }
    }
}

internal data class OpticalPlacement(val origin: Offset, val dx: Offset, val dy: Offset)

/** Inline native backdrops already use the pane's canvas transform and ancestor clip. */
internal fun inlineGlassAvailable(lake: LakeGlass?, panel: LayoutCoordinates?): Boolean {
    val scene = lake?.scene ?: return false
    if (!scene.isAttached || panel?.isAttached != true) return false
    if (scene.findRootCoordinates() === panel.findRootCoordinates()) return true
    // Keep the existing separate-window popup visibility check.
    return opticalPlacement(lake, panel) != null
}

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
