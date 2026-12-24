package app.ghostly.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.unit.*
import app.ghostly.ui.components.*
import app.ghostly.ui.theme.*
import org.jetbrains.skia.Bitmap
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class GlassTransitionTrailTest {
    @Test fun movingFadingAndDisposedGlassMatchesFreshSceneWithoutTrails() {
        for (density in listOf(1f, 1.5f)) {
            val retained = Fixture(density)
            try {
                for (frame in 0..15) {
                    val actual = retained.draw(frame)
                    val fresh = Fixture(density, frame)
                    val expected = try { fresh.draw(frame) } finally { fresh.close() }
                    val changed = expected.indices.count { expected[it] != actual[it] }
                    assertEquals(0, changed, "density=$density frame=$frame changedPixels=$changed")
                }
            } finally { retained.close() }
        }
    }

    private class Fixture(density: Float, initial: Int = 0) : AutoCloseable {
        val frame = mutableIntStateOf(initial)
        val time = mutableLongStateOf(1L)
        val lake = LakeGlass()
        val scene = ImageComposeScene(420, 260, Density(density)) {
            Box(Modifier.fillMaxSize()) {
                LakeSceneCanvas(Modifier.fillMaxSize(), lake, time) {
                    drawRect(Color(0xff09101c))
                    for (i in 0..12) drawRect(Color(0xffd0e6fa), Offset(0f, i * 22f), Size(size.width, 3f))
                }
                CompositionLocalProvider(LocalLakeGlass provides lake, LocalGhostColors provides greyNight) {
                    if (frame.intValue < 14) {
                        val f = frame.intValue
                        Box(Modifier.offset((10 + f * 9).dp, 30.dp).size(95.dp, 100.dp).graphicsLayer {
                            scaleX = 0.94f + f * 0.008f; scaleY = scaleX
                            alpha = (1f - f / 13f).coerceIn(0f, 1f)
                            clip = true
                        }) {
                            Box(Modifier.fillMaxSize().plate(RoundedCornerShape(15.dp)))
                        }
                    }
                }
            }
        }

        fun draw(value: Int): IntArray {
            frame.intValue = value
            Snapshot.sendApplyNotifications()
            // Allow initial sampler/coordinates to settle in both fresh and retained scenes.
            repeat(3) { scene.render((value * 4L + it) * 16_000_000L).close() }
            return scene.render((value * 4L + 3) * 16_000_000L).use { image ->
                Bitmap().use { bitmap ->
                    check(bitmap.allocPixels(image.imageInfo) && image.readPixels(bitmap))
                    IntArray(image.width * image.height) { bitmap.getColor(it % image.width, it / image.width) }
                }
            }
        }

        override fun close() = scene.close()
    }
}
