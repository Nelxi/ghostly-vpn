package app.ghostly.ui.components

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection

internal enum class PlateMode { Direct, Record, Replay }

/** No rounding: record only after the actual inputs repeat. Keep moving/zooming frames on the direct path. */
internal class SkyPlateStamp {
    private var valid = false
    private var recorded = false
    private var w = 0f; private var h = 0f; private var hz = 0f; private var skyH = 0f
    private var y = 0f; private var z = 0f; private var pointer = 0f; private var light = 0f
    private var star = 0f; private var den = 0f
    private var pal: Any? = null
    private var dir: LayoutDirection? = null

    fun mode(stable: Boolean, width: Float, height: Float, horizon: Float, sky: Float, yaw: Float,
             zoom: Float, par: Float, energy: Float, stars: Float, density: Float, palette: Any,
             direction: LayoutDirection): PlateMode {
        if (!stable) { valid = false; return PlateMode.Direct }
        if (!valid || w != width || h != height || hz != horizon || skyH != sky || y != yaw || z != zoom ||
            pointer != par || light != energy || star != stars || den != density || pal !== palette || dir != direction) {
            w = width; h = height; hz = horizon; skyH = sky; y = yaw; z = zoom; pointer = par
            light = energy; star = stars; den = density; pal = palette; dir = direction
            valid = true; recorded = false
            return PlateMode.Direct
        }
        if (!recorded) { recorded = true; return PlateMode.Record }
        return PlateMode.Replay
    }
}

/** Cache drawing commands, not a full-window bitmap. Never change sampling, alpha group, or draw order. */
internal inline fun DrawScope.drawSkyPlate(layer: GraphicsLayer, mode: PlateMode, bounds: IntSize, crossinline pass: DrawScope.() -> Unit) {
    if (mode == PlateMode.Direct) {
        pass()
        return
    }
    if (mode == PlateMode.Record) {
        layer.compositingStrategy = CompositingStrategy.ModulateAlpha
        layer.record(this, layoutDirection, bounds) { pass() }
    }
    drawLayer(layer)
}

internal fun DrawScope.drawMilkyHaze(len: Float, thick: Float, haze: Color, energy: Float, stars: Float) {
    drawRect(
        Brush.verticalGradient(0f to Color.Transparent, 0.5f to haze.copy(alpha = (0.07f + 0.05f * energy) * stars), 1f to Color.Transparent, startY = -thick, endY = thick),
        topLeft = Offset(-len / 2f, -thick), size = Size(len, thick * 2f),
    )
    val core = thick * 0.34f
    drawRect(
        Brush.verticalGradient(0f to Color.Transparent, 0.5f to haze.copy(alpha = (0.06f + 0.05f * energy) * stars), 1f to Color.Transparent, startY = -core, endY = core),
        topLeft = Offset(-len / 2f, -core), size = Size(len, core * 2f),
    )
}

internal fun DrawScope.drawSkyNebula(x: Float, y: Float, radius: Float, tint: Color, alpha: Float) {
    drawCircle(Brush.radialGradient(listOf(tint.copy(alpha = alpha), Color.Transparent), Offset(x, y), radius), radius, Offset(x, y))
}
