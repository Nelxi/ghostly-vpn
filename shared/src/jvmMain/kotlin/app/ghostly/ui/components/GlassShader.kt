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
