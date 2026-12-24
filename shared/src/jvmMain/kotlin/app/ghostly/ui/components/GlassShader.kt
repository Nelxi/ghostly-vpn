package app.ghostly.ui.components

import androidx.compose.ui.graphics.*
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.SamplingMode

internal actual fun filteredGlassShader(image: ImageBitmap): Shader =
    image.asSkiaBitmap().makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP, SamplingMode.LINEAR, null).asComposeShader()

internal actual fun noteFirstGlassDraw(width: Int, height: Int) {
    if (System.getProperty("ghostly.perf.glassVerify") == "true")
        println("GLASS_SAMPLER first textured pane; source=${width}x$height")
}

private fun compileGlassEffect(count: Int) = org.jetbrains.skia.RuntimeEffect.makeForShader(
    glassSceneShader(count).replace("return content.eval(q);", "half4 c=content.eval(q); return half4((min(c.rgb,half3(0.255,0.274,0.318))*0.6+c.rgb*0.4)*0.72,c.a);"),
)

// Every plate uses the same program; each builder still owns its size/density uniforms.
private val singlePaneEffect by lazy { compileGlassEffect(1) }

internal actual fun glassSceneEffect(rects: List<androidx.compose.ui.geometry.Rect>,density: Float): RenderEffect? {
    val effect = if (rects.size == 1) singlePaneEffect else compileGlassEffect(rects.size)
    val builder=org.jetbrains.skia.RuntimeShaderBuilder(effect)
    builder.uniform("panes",rects.flatMap {listOf(it.left,it.top,it.right,it.bottom)}.toFloatArray())
    builder.uniform("dp",density)
    return org.jetbrains.skia.ImageFilter.makeRuntimeShader(builder,"content",org.jetbrains.skia.ImageFilter.makeBlur(4.725f*density,4.725f*density,org.jetbrains.skia.FilterTileMode.CLAMP)).asComposeRenderEffect()
}

internal actual fun androidx.compose.ui.graphics.drawscope.DrawScope.drawGlassBackdrop(effect: RenderEffect): Boolean {
    val canvas=drawContext.canvas.nativeCanvas
    canvas.saveLayer(org.jetbrains.skia.Canvas.SaveLayerRec(backdrop=effect.skiaImageFilter))
    canvas.restore()
    return true
}

internal actual val usesInlineGlassBackdrop: Boolean = true
