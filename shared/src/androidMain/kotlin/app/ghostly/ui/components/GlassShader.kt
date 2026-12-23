package app.ghostly.ui.components

import androidx.compose.ui.graphics.*

internal actual fun filteredGlassShader(image: ImageBitmap): Shader =
    ImageShader(image, TileMode.Clamp, TileMode.Clamp)

internal actual fun noteFirstGlassDraw(width: Int, height: Int) = Unit

internal actual fun glassSceneEffect(rects: List<androidx.compose.ui.geometry.Rect>,density: Float): RenderEffect? {
    if(android.os.Build.VERSION.SDK_INT < 33) return null
    val shader=android.graphics.RuntimeShader(glassSceneShader(rects.size))
    shader.setFloatUniform("panes",rects.flatMap {listOf(it.left,it.top,it.right,it.bottom)}.toFloatArray())
    shader.setFloatUniform("dp",density)
    return android.graphics.RenderEffect.createRuntimeShaderEffect(shader,"content").asComposeRenderEffect()
}

internal actual fun androidx.compose.ui.graphics.drawscope.DrawScope.drawGlassBackdrop(effect: RenderEffect): Boolean = false

internal actual val usesInlineGlassBackdrop: Boolean = false
