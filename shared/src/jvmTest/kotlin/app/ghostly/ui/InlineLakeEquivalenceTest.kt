package app.ghostly.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.*
import app.ghostly.ui.components.*
import app.ghostly.ui.theme.*
import org.jetbrains.skia.Bitmap
import kotlin.test.*

/** Compare the former full-scene recording with direct drawing, including actual frosted panes. */
@OptIn(ExperimentalComposeUiApi::class)
class InlineLakeEquivalenceTest {
    @Test fun directWorldMatchesRecordedWorldAtEveryDensityAndFrame() {
        for (density in listOf(1f, 1.5f, 2f)) {
            val recorded = render(true, density)
            val direct = render(false, density)
            for (i in recorded.indices) {
                val changed = recorded[i].indices.count { recorded[i][it] != direct[i][it] }
                assertEquals(0, changed, "density=$density frame=$i changedPixels=$changed")
            }
            assertFalse(direct.first().contentEquals(direct.last()), "The world and panes must actually move")
        }
    }

    private fun render(recorded: Boolean, density: Float): List<IntArray> {
        val lake = LakeGlass()
        val time = mutableLongStateOf(1L)
        val scene = ImageComposeScene(480, 320, Density(density)) {
            Box(Modifier.fillMaxSize()) {
                val world: DrawScope.() -> Unit = {
                    drawRect(Brush.verticalGradient(listOf(Color(0xff163846), Color(0xff080910))))
                    drawCircle(Color(0xffa4cafa), 17f, Offset(70f + time.longValue % 40, 100f))
                    drawRect(Color(0xff5d78db), Offset(0f, 170f), Size(size.width, 7f))
                    drawMascot(110f, 1f, .8f, 0f, Color(0xffb3a5ff), 0f, phase = time.longValue / 100f)
                }
                if (recorded) {
                    val layer = rememberGraphicsLayer()
                    Canvas(Modifier.fillMaxSize().onGloballyPositioned { lake.scene = it }) {
                        val extent = IntSize(size.width.toInt(), size.height.toInt())
                        layer.record(this, layoutDirection, extent, world)
                        drawLayer(layer)
                        if (lake.sampler?.full != extent) lake.sampler = GlassSampler(layer, extent, extent.width, extent.height)
                    }
                } else LakeSceneCanvas(Modifier.fillMaxSize(), lake, time, world)
                CompositionLocalProvider(LocalLakeGlass provides lake, LocalGhostColors provides greyNight) {
                    Column(Modifier.offset(40.dp, 30.dp).width(160.dp)) {
                        Box(Modifier.fillMaxWidth().height(80.dp).plate(RoundedCornerShape(15.dp))) { Text("Ghostly VPN") }
                        Box(Modifier.fillMaxWidth().height(38.dp).plate(RoundedCornerShape(10.dp), strong = true))
                    }
                }
            }
        }
        try {
            repeat(5) { scene.render(it * 16_000_000L).close() }
            return (0..5).map { frame ->
                time.longValue = 1L + frame * 16
                Snapshot.sendApplyNotifications()
                scene.render((frame + 10) * 16_000_000L).use { image ->
                    Bitmap().use { bitmap ->
                        check(bitmap.allocPixels(image.imageInfo) && image.readPixels(bitmap))
                        IntArray(image.width * image.height) { bitmap.getColor(it % image.width, it / image.width) }
                    }
                }
            }
        } finally { scene.close() }
    }
}
