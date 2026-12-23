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
                assertEquals(IntSize(480,240),sample.full)
                assertTrue(lake.captures >= 12,"glass must follow the 16 ms world frames, got ${lake.captures} captures for 16 frames")
                val frozenCaptures = lake.captures
                repeat(6) { scene.render(400_000_000L+it*16_000_000L).close() }
                assertEquals(frozenCaptures,lake.captures,"the frozen world needs no extra samples")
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

    @Test fun clippedOffscreenPaneCannotBlurTheHero() {
        val lake=LakeGlass();val time=mutableLongStateOf(1L)
        val scene=ImageComposeScene(320,220,Density(1f)) {
            Box(Modifier.fillMaxSize()) {
                LakeSceneCanvas(Modifier.fillMaxSize(),lake,time) {
                    drawRect(Color.Black)
                    drawRect(Color.White,Offset(0f,75f),Size(320f,3f))
                }
                CompositionLocalProvider(LocalLakeGlass provides lake,LocalGhostColors provides greyNight) {
                    Box(Modifier.offset(50.dp,110.dp).size(190.dp,80.dp).then(Modifier.graphicsLayer {clip=true})) {
                        Box(Modifier.offset(y=(-70).dp).size(190.dp,150.dp).plate(RoundedCornerShape(15.dp)))
                    }
                }
            }
        }
        try {
            repeat(4) {scene.render(it*16_000_000L).close()}
            scene.render(80_000_000L).use { image ->
                Bitmap().use {bitmap ->
                    assertTrue(bitmap.allocPixels(image.imageInfo));assertTrue(image.readPixels(bitmap))
                    assertTrue(Color(bitmap.getColor(140,76)).red>.95f,"clipped card must not darken or blur the hero stripe")
                    assertTrue(Color(bitmap.getColor(140,70)).red<.01f,"clipped card must not leak blur above its viewport")
                }
            }
        } finally {scene.close()}
    }

    @Test fun hiddenTransitionPanelLeavesNoBackdropOverlay() {
        val lake=LakeGlass();val time=mutableLongStateOf(1L);val visible=mutableStateOf(true)
        val scene=ImageComposeScene(320,180,Density(1f)) {
            Box(Modifier.fillMaxSize()) {
                LakeSceneCanvas(Modifier.fillMaxSize(),lake,time) {
                    drawRect(Color.Black);drawRect(Color.White,Offset(0f,86f),Size(320f,3f))
                }
                CompositionLocalProvider(LocalLakeGlass provides lake,LocalGhostColors provides greyNight) {
                    Box(Modifier.graphicsLayer { alpha=if(visible.value) 1f else 0f }) {
                        Box(Modifier.offset(50.dp,35.dp).size(190.dp,110.dp).plate(RoundedCornerShape(15.dp)))
                    }
                }
            }
        }
        try {
            repeat(4) {scene.render(it*16_000_000L).close()}
            scene.render(64_000_000L).use {image -> Bitmap().use {bitmap ->
                assertTrue(bitmap.allocPixels(image.imageInfo));assertTrue(image.readPixels(bitmap))
                assertTrue(Color(bitmap.getColor(140,87)).red<.8f,"visible panel must actually frost the background before hiding")
            }}
            visible.value=false
            repeat(4) {scene.render(80_000_000L+it*16_000_000L).close()}
            scene.render(160_000_000L).use {image -> Bitmap().use {bitmap ->
                assertTrue(bitmap.allocPixels(image.imageInfo));assertTrue(image.readPixels(bitmap))
                assertTrue(Color(bitmap.getColor(140,87)).red>.95f,"hidden panel must leave the background sharp")
                assertTrue(Color(bitmap.getColor(140,82)).red<.01f,"hidden panel must leave no frosted overlay")
            }}
        } finally {scene.close()}
    }

}
