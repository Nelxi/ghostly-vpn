package app.ghostly.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.ghostly.ui.components.PlateMode
import app.ghostly.ui.components.SkyPlateStamp
import app.ghostly.ui.components.drawMilkyHaze
import app.ghostly.ui.components.drawSkyNebula
import app.ghostly.ui.components.drawSkyPlate
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlin.math.ceil
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.nanoseconds

/** Paired fixed-time raster surfaces: no window, screen capture, account or network. */
@OptIn(ExperimentalComposeUiApi::class, kotlin.time.ExperimentalTime::class)
class SkyPlateEquivalenceTest {
    private data class Trace(val pixels: List<IntArray>, val modes: Set<PlateMode>)

    @Test fun directRecordAndReplayArePixelIdenticalAtTwoDensities() {
        for (dpi in listOf(1f, 1.5f)) {
            val ref = trace(false, dpi)
            val actual = trace(true, dpi)
            assertTrue(actual.modes.containsAll(PlateMode.entries))
            assertTrue(ref.pixels.drop(1).any { !it.contentEquals(ref.pixels[0]) })
            for (i in ref.pixels.indices) {
                val expected = ref.pixels[i]
                val observed = actual.pixels[i]
                val first = expected.indices.firstOrNull { expected[it] != observed[it] }
                assertTrue(first == null, "density=$dpi, frame=$i, changedPixels=${expected.indices.count { expected[it] != observed[it] }} first=$first")
            }
        }
    }

    private fun trace(candidate: Boolean, dpi: Float): Trace {
        val width = 196
        val height = 137
        var frame by mutableIntStateOf(0)
        val modes = mutableSetOf<PlateMode>()
        val paletteA = Any()
        val paletteB = Any()
        val scene = ImageComposeScene(width, height, density = Density(dpi)) {
            val hazePlate = rememberGraphicsLayer()
            val cloudPlate = rememberGraphicsLayer()
            val stamp = remember { SkyPlateStamp() }
            Canvas(Modifier.fillMaxSize()) {
                val tick = frame
                val moving = tick in 5..8
                val yaw = when { moving -> tick * 0.0123f; tick >= 9 -> 0.137f; else -> 0f }
                val zoom = if (moving) 1f + tick * 0.003f else 1f
                val horizon = size.height * if (tick >= 18) 0.64f else 0.77f
                val sky = size.height * 0.55f
                val light = if (tick >= 14) 0.49f else 1f
                val star = if (tick in 13..15) 0.61f else 1f
                val palette = if (tick >= 14) paletteB else paletteA
                val tint = if (palette === paletteA) Color(0xffbfcbec) else Color(0xff99ecbd)
                val pointer = if (tick in 10..12) 0.217f else 0f
                val mx = size.width * (0.50f + yaw) - pointer * 6.dp.toPx()
                val my = horizon - 0.56f * sky * zoom
                val len = size.width * 2.6f
                val thick = 33.dp.toPx() * (0.8f + 0.2f * zoom)
                val r = 48.dp.toPx() * zoom
                val mode = if (candidate) stamp.mode(!moving, size.width, size.height, horizon, sky, yaw,
                    zoom, pointer, light, star, density, palette, layoutDirection) else PlateMode.Direct
                modes += mode
                val bounds = IntSize(ceil(size.width).toInt(), ceil(horizon).toInt())
                drawRect(Color(0xff10263a))
                drawCircle(Color(0xff75869a), 15f, Offset(60f, 40f))
                clipRect(0f, 0f, size.width, horizon) {
                    if (candidate) drawSkyPlate(hazePlate, mode, bounds) {
                        withTransform({ translate(mx, my); rotate(-26f, Offset.Zero) }) {
                            drawMilkyHaze(len, thick, tint, light, star)
                        }
                    } else withTransform({ translate(mx, my); rotate(-26f, Offset.Zero) }) {
                        // Original draw order and unmodified gradient math.
                        drawRect(Brush.verticalGradient(0f to Color.Transparent, 0.5f to tint.copy(alpha = (0.07f + 0.05f * light) * star),
                            1f to Color.Transparent, startY = -thick, endY = thick), Offset(-len / 2f, -thick), Size(len, thick * 2f))
                        val core = thick * 0.34f
                        drawRect(Brush.verticalGradient(0f to Color.Transparent, 0.5f to tint.copy(alpha = (0.06f + 0.05f * light) * star),
                            1f to Color.Transparent, startY = -core, endY = core), Offset(-len / 2f, -core), Size(len, core * 2f))
                    }
                    // Deliberately overlapping animation belongs BETWEEN the two retained passes.
                    drawCircle(Color(0xffdde2ff).copy(alpha = 0.5f), 4f, Offset(56f + tick % 3, 42f))
                    val center = Offset(57.25f + yaw * 9f, 44.75f)
                    if (candidate) drawSkyPlate(cloudPlate, mode, bounds) {
                        drawSkyNebula(center.x, center.y, r, tint, 0.14f * star)
                        drawSkyNebula(center.x + 23.75f, center.y - 7f, r * 0.7f, Color.White, 0.075f * light)
                    } else {
                        fun old(c: Offset, radius: Float, color: Color, alpha: Float) = drawCircle(
                            Brush.radialGradient(listOf(color.copy(alpha = alpha), Color.Transparent), c, radius), radius, c)
                        old(center, r, tint, 0.14f * star)
                        old(Offset(center.x + 23.75f, center.y - 7f), r * 0.7f, Color.White, 0.075f * light)
                    }
                }
            }
        }
        try {
            val out = mutableListOf<IntArray>()
            for (i in 0..22) {
                frame = i
                Snapshot.sendApplyNotifications()
                scene.render((1_000_000_000L + i * 16_000_000L).nanoseconds).use { image ->
                    val bytes = checkNotNull(image.encodeToData()).use { it.bytes }
                    val decoded = ImageIO.read(ByteArrayInputStream(bytes))
                    out += decoded.getRGB(0, 0, width, height, null, 0, width)
                }
            }
            return Trace(out, modes)
        } finally { scene.close() }
    }
}
