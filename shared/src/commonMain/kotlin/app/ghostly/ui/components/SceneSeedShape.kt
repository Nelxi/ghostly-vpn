package app.ghostly.ui.components

import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.tan

/** Per-seed terms only. Keep time, camera, density and colour calculations in the draw pass. */
internal class SceneSeedShape(glitter: List<FloatArray>, wavelets: List<FloatArray>, moonRays: List<FloatArray>) {
    private val glitterDepths = FloatArray(glitter.size) { glitter[it][0].pow(1.7f) }
    private val glitterFades = FloatArray(glitter.size) { (1f - glitter[it][0]).pow(1.2f) }
    private val waveletDepths = FloatArray(wavelets.size) { wavelets[it][0].pow(1.9f) }
    private val moonRayWidths = FloatArray(moonRays.size) { tan((0.55f + 0.7f * moonRays[it][2]) * PI.toFloat() / 180f) }

    fun glitterDepth(index: Int): Float = glitterDepths[index]
    fun glitterFade(index: Int): Float = glitterFades[index]
    fun waveletDepth(index: Int): Float = waveletDepths[index]
    fun moonRayHalfWidth(index: Int): Float = moonRayWidths[index]
}
