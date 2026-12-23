package app.ghostly.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.unit.*
import app.ghostly.ui.components.*
import app.ghostly.ui.theme.*
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class LakeGlassOpticsTest {
    @Test fun realBackdropIsSampledAndFrostedWithoutCopyingText() {
        val lake=LakeGlass()
        val time=mutableLongStateOf(1L)
        val scene=ImageComposeScene(320,180,Density(1f)) {
            Box(Modifier.fillMaxSize()) {
                LakeSceneCanvas(Modifier.fillMaxSize().graphicsLayer {},lake,time) {
                    drawRect(Color(0xff080d16))
                    drawRect(Color(0xff5681ce),Offset(0f,86f),Size(320f,8f))
                    drawRect(Color(0xff46804c),Offset(180f,0f),Size(18f,180f))
                }
                CompositionLocalProvider(LocalLakeGlass provides lake, LocalGhostColors provides greyNight) {
                    Box(Modifier.offset(50.dp,35.dp).size(190.dp,110.dp).plate(RoundedCornerShape(15.dp)))
                }
            }
        }
        try {
            val dir=File("build/reports/smoked-glass").apply { mkdirs() }
            repeat(8){ i-> scene.render(i*250_000_000L).close();Thread.sleep(8) }
            val snap=assertNotNull(lake.sampler)
            val colors = IntArray(snap.width*snap.height);snap.image.readPixels(colors)
            val distinct=colors.toSet().size
            val row=colors.toList().chunked(snap.width).map{Color(it[5]).blue}
            assertTrue(distinct>8 && row.max()-row.min()>.10f,"atlas is not the patterned source; distinct=$distinct range=${row.min()}..${row.max()}")
            scene.render(2_000_000_000L).use { img ->
                img.encodeToData(EncodedImageFormat.PNG)!!.use { File(dir,"optics-detail.png").writeBytes(it.bytes) }
                Bitmap().use { bm ->
                    assertTrue(bm.allocPixels(img.imageInfo));assertTrue(img.readPixels(bm))
                    fun blue(x:Int,y:Int)=Color(bm.getColor(x,y)).blue
                    assertTrue(blue(20,88)-blue(20,82)>.4f)
                    fun center(x: Int): Float {
                        val base=blue(x,62); val weights=(67..108).map { (blue(x,it)-base).coerceAtLeast(0f) }
                        return weights.indices.sumOf { ((67+it)*weights[it]).toDouble() }.toFloat()/weights.sum()
                    }
                    val bend=center(140)-center(54)
                    assertTrue(bend>2f,"real source band must bend towards the rim: $bend px")
                    assertTrue(blue(140,90)>blue(140,65)+.04f,"plate must include the blue source band")
                    assertTrue(blue(140,83)>blue(140,65)+.01f,"band should spread in the frosted body")
                }
            }
            assertEquals(1,lake.captures,"a frozen world must not produce new optical frames")
        } finally { scene.close() }
    }
    @Test fun eightPanelsShareOneSmallSamplerAndReadableWhiteScene() {
        for (c in listOf(greyNight, protectedNight)) {
            val lake=LakeGlass();val clock=mutableLongStateOf(1L)
            val scene=ImageComposeScene(480,240,Density(1f)) {
                Box(Modifier.fillMaxSize()) {
                    LakeSceneCanvas(Modifier.fillMaxSize(),lake,clock) { drawRect(Color.White) }
                    CompositionLocalProvider(LocalLakeGlass provides lake, LocalGhostColors provides c) {
                        Column { repeat(2) { Row { repeat(4) { Box(Modifier.size(120.dp).plate(RoundedCornerShape(14.dp),strong=true)) } } } }
                    }
                }
            }
            try {
                for (i in 0..15) {
                    clock.longValue=1L+i*16
                    scene.render(i*16_000_000L).close()
                }
                repeat(4) { scene.render(300_000_000L+it*16_000_000L).close() }
                val sample=assertNotNull(lake.sampler)
                assertTrue(sample.width*sample.height < 480*240/12)
                assertEquals(2,lake.captures,"8 panes share an atlas; the frozen world needs no extra samples")
                scene.render(500_000_000L).use { img ->
                    Bitmap().use { bm ->
                        assertTrue(bm.allocPixels(img.imageInfo));assertTrue(img.readPixels(bm))
                        for(y in 11..109 step 3) for(x in 11..109 step 3) {
                            val bg=Color(bm.getColor(x,y)).luminance()
                            for (ink in listOf(c.ink,c.ink2,c.ink3,c.ink4))
                                assertTrue((ink.luminance()+.05f)/(bg+.05f)>=4.5f,"small label on actual white-backed glass at $x,$y: $ink over ${Color(bm.getColor(x,y))} = ${(ink.luminance()+.05f)/(bg+.05f)}")
                            for (icon in listOf(c.ok,c.warn,c.bad,c.ink4))
                                assertTrue((icon.luminance()+.05f)/(bg+.05f)>=3f)
                        }
                    }
                }
            } finally { scene.close() }
        }
    }

}
