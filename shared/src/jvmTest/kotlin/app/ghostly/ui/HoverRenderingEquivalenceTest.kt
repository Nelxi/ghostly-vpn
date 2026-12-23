package app.ghostly.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.ghostly.ui.components.HoverSpotlight
import app.ghostly.ui.components.buttonContentAlpha
import org.jetbrains.skia.Bitmap
import kotlin.test.Test
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.nanoseconds

@OptIn(ExperimentalComposeUiApi::class, kotlin.time.ExperimentalTime::class)
class HoverRenderingEquivalenceTest {
    @Test fun repeatedPointerMotionReusesTheExactGradient() {
        val light = HoverSpotlight(83f)
        for (c in listOf(Color.Red, Color(0x207E4DFF), Color.White.copy(alpha = 0.06f))) {
            val first = light.brush(c)
            repeat(180) { assertSame(first, light.brush(c)) }
        }
        assertSame(Modifier, Modifier.buttonContentAlpha(true))
    }

    @Test fun clippedFractionalCursorAndButtonFadeKeepPixels() {
        for (density in listOf(1f, 1.5f, 2f)) {
            val ref = runFrames(false, false, density)
            val buttonOnly = runFrames(true, false, density)
            val all = runFrames(true, true, density)
            var maxDelta = 0
            var edits = 0
            for (i in ref.indices) for (j in ref[i].indices) {
                val reference = ref[i][j].toInt() and 255
                check(buttonOnly[i][j] == ref[i][j]) { "Button identity layer changed a pixel at density $density" }
                val delta = kotlin.math.abs(reference - (all[i][j].toInt() and 255))
                if (delta != 0) edits++
                maxDelta = maxOf(maxDelta, delta)
            }
            val total = ref.sumOf { it.size }
            println("moving spotlight density=$density differing channels=$edits/$total maxChannelDelta=$maxDelta")
            // Recentring a radial shader can change the last bit of an antialiased edge.
            // At most one code value and fewer than one in ten thousand channel samples.
            check(maxDelta <= 1 && edits * 10000L < total) { "density=$density, unequal=$edits/$total, max=$maxDelta" }
        }
    }

    /** Diagnostic only: thread allocation in the actual draw scope, excluding scene setup and readback. */
    @Test fun profileSteadyPointerSweep() {
        val bean = java.lang.management.ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean ?: return
        if (!bean.isThreadAllocatedMemorySupported || !bean.isThreadAllocatedMemoryEnabled) return
        fun sample(candidate: Boolean): Pair<Long, Long> {
            var n by mutableIntStateOf(0)
            var bytes = 0L
            var nanos = 0L
            val scene = ImageComposeScene(290, 130, density = Density(1.5f)) {
                val lights = remember { List(8) { HoverSpotlight(33f) } }
                Canvas(Modifier.fillMaxSize()) {
                    val frame = n
                    val before = bean.currentThreadAllocatedBytes
                    val start = System.nanoTime()
                    for (i in lights.indices) {
                        val pos = Offset(8.125f + (frame * 3 + i * 19) % 273, 8.5f + (frame + i * 23) % 111)
                        val tint = Color(0x21C891EE)
                        if (candidate) lights[i].draw(this, tint, pos)
                        else drawCircle(Brush.radialGradient(listOf(tint, Color.Transparent), pos, 33f), 33f, pos)
                    }
                    val end = System.nanoTime()
                    val allocated = bean.currentThreadAllocatedBytes - before
                    if (frame >= 45) { bytes += allocated; nanos += end - start }
                }
            }
            try {
                for (i in 0 until 145) {
                    n = i
                    Snapshot.sendApplyNotifications()
                    scene.render((1_000_000_000L + i * 16_000_000L).nanoseconds).close()
                }
            } finally { scene.close() }
            return bytes to nanos
        }
        sample(false); sample(true)
        val a = mutableListOf<Pair<Long, Long>>(); val b = mutableListOf<Pair<Long, Long>>()
        repeat(4) { i ->
            if (i % 2 == 0) { a += sample(false); b += sample(true) }
            else { b += sample(true); a += sample(false) }
        }
        fun med(values: List<Long>): Long = values.sorted().let { (it[1] + it[2]) / 2 }
        println("eight stationary-colour lights x 100 moving frames: stockBytes=${med(a.map { it.first })} cacheBytes=${med(b.map { it.first })} stockNs=${med(a.map { it.second })} cacheNs=${med(b.map { it.second })}")
    }

    private fun runFrames(buttonCandidate: Boolean, lightCandidate: Boolean, d: Float): List<ByteArray> {
        val result = mutableListOf<ByteArray>()
        var frame by mutableIntStateOf(0)
        val scene = ImageComposeScene(90, 62, density = Density(d)) {
            val r = 27.5f * d
            val light = remember(r) { HoverSpotlight(r) }
            val enabled = frame % 3 != 0
            val effect = if (buttonCandidate) Modifier.buttonContentAlpha(enabled) else Modifier.graphicsLayer {
                compositingStrategy = CompositingStrategy.ModulateAlpha
                alpha = if (enabled) 1f else 0.45f
            }
            Box(Modifier.fillMaxSize().background(Color(0xFF112139))) {
                Canvas(Modifier.fillMaxSize().graphicsLayer { scaleX = 0.97f; scaleY = 0.97f }
                    .clip(RoundedCornerShape(9.dp)).then(effect)) {
                    drawRect(Color(0xC43A1937), Offset(5f, 4f), Size(72f, 37f))
                    drawCircle(Color(0x878CFDFC), 15f, Offset(27f, 26f))
                    val pos = Offset(-4.75f + frame * 3.125f, 2.375f + (frame * 13 % 54))
                    val a = ((frame % 12) / 11f) * 0.13f
                    val c = Color(0xFFB36BFD).copy(alpha = a)
                    if (lightCandidate) light.draw(this, c, pos)
                    else drawCircle(Brush.radialGradient(listOf(c, Color.Transparent), pos, r), r, pos)
                }
            }
        }
        try {
            for (i in 0 until 36) {
                frame = i
                Snapshot.sendApplyNotifications()
                scene.render((1_000_000_000L + i * 16_000_000L).nanoseconds).use { image ->
                    Bitmap().use { bitmap ->
                        check(bitmap.allocPixels(image.imageInfo))
                        check(image.readPixels(bitmap))
                        result.add(checkNotNull(bitmap.readPixels()))
                    }
                }
            }
        } finally { scene.close() }
        return result
    }
}
