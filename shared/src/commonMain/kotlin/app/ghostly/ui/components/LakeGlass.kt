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
    val panes = mutableStateMapOf<Any, GlassPane>()
    var effectRects: List<Rect> = emptyList()
    var effect: RenderEffect? = null
}
internal data class GlassPane(val coords: LayoutCoordinates,val shape: Shape)
internal val LocalLakeGlass = staticCompositionLocalOf<LakeGlass?> { null }
internal expect fun noteFirstGlassDraw(width: Int, height: Int)
internal expect fun filteredGlassShader(image: ImageBitmap): Shader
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
    val globalGlass = rememberGraphicsLayer()
    val mix = remember { Paint().apply { alpha = .40f } }
    Canvas(modifier.onGloballyPositioned { lake.scene = it }) {
        val extent = IntSize(size.width.roundToInt(), size.height.roundToInt())
        if (extent.width < 2 || extent.height < 2) return@Canvas
        val now = time.value
        source.record(this, layoutDirection, extent) { drawWorld() }
        drawLayer(source)
        val mask=Path()
        val rects=ArrayList<Rect>()
        for(pane in lake.panes.values) {
            val pos=opticalPlacement(lake,pane.coords) ?: continue
            val paneSize=Size(pane.coords.size.width.toFloat(),pane.coords.size.height.toFloat())
            val outline=pane.shape.createOutline(paneSize,layoutDirection,this)
            val path=Path().apply { addOutline(outline) }
            val m=Matrix()
            m.values[0]=pos.dx.x;m.values[1]=pos.dx.y
            m.values[4]=pos.dy.x;m.values[5]=pos.dy.y
            m.values[12]=pos.origin.x;m.values[13]=pos.origin.y
            path.transform(m)
            val scene=lake.scene ?: continue
            val root=pane.coords.findRootCoordinates()
            val visible=if(root === scene.findRootCoordinates()) {
                scene.localBoundingBoxOf(pane.coords,clipBounds=true)
            } else {
                val bounds=root.localBoundingBoxOf(pane.coords,clipBounds=true)
                val a=scene.screenToLocal(root.localToScreen(bounds.topLeft))
                val b=scene.screenToLocal(root.localToScreen(bounds.bottomRight))
                if(!a.isSpecified || !b.isSpecified) continue
                Rect(a,b)
            }
            if(visible.isEmpty) continue
            val clip=Path().apply {addRect(visible)}
            val clipped=Path.combine(PathOperation.Intersect,path,clip)
            if(clipped.isEmpty) continue
            mask.addPath(clipped)
            rects.add(path.getBounds())
        }
        if(rects.isNotEmpty()) {
            if(lake.effectRects!=rects) {lake.effectRects=rects;lake.effect=glassSceneEffect(rects,density)}
            var direct=false
            if(lake.effect!=null) clipPath(mask) { direct=drawGlassBackdrop(lake.effect!!) }
            if(direct) {
                if(lake.sampler?.full!=extent) lake.sampler=GlassSampler(snapshot,extent,extent.width,extent.height)
                if(lake.last!=now) {lake.last=now;lake.captures++;lake.frame++}
                return@Canvas
            }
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
            globalGlass.renderEffect=lake.effect
            globalGlass.record(this,layoutDirection,extent) {
                withTransform({scale(extent.width.toFloat()/lake.sampler!!.width,extent.height.toFloat()/lake.sampler!!.height,Offset.Zero)}) { drawLayer(snapshot) }
            }
            clipPath(mask) { drawLayer(globalGlass) }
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
