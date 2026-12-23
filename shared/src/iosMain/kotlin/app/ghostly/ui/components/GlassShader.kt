package app.ghostly.ui.components

import androidx.compose.ui.graphics.*

internal actual fun filteredGlassShader(image: ImageBitmap): Shader =
    ImageShader(image, TileMode.Clamp, TileMode.Clamp)

internal actual fun noteFirstGlassDraw(width: Int, height: Int) = Unit
