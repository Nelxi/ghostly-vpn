package app.ghostly.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.ghostly.core.model.ExtraProxy
import app.ghostly.ui.components.*
import app.ghostly.ui.screens.ExtraProxyPolicyControls
import app.ghostly.ui.screens.PortField
import app.ghostly.ui.theme.*
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class SmokedPlateTest {
    private fun ratio(fg: Color, bg: Color): Float {
        val a = fg.compositeOver(bg).luminance()
        val b = bg.luminance()
        return (maxOf(a,b) + .05f) / (minOf(a,b) + .05f)
    }

    @Test fun smallTextAndQuietIconsStayLegibleOverTheBrightestBackdrop() {
        for (c in listOf(greyNight, protectedNight)) for (depth in PlateDepth.entries) {
            val m = smokedPlate(c.lit > .5f, depth)
            assertSame(m, smokedPlate(c.lit > .5f, depth))
            for (scene in listOf(Color.Black,Color.White,Color(0xFFFFCF85),Color(0xFF42A8FF))) {
                val face = listOf(m.top,m.body,m.foot)
                for ((top,bottom) in face.zipWithNext()) for (n in 0..10) {
                    val bg = lerp(top,bottom,n/10f).compositeOver(scene)
                    for (ink in listOf(c.ink,c.ink2,c.ink3,c.ink4)) assertTrue(ratio(ink,bg)>=4.5f,"$depth small text ratio: ${ratio(ink,bg)}")
                    for (icon in listOf(c.ok,c.warn,c.bad,c.ink4)) assertTrue(ratio(icon,bg)>=3f)
                }
            }
        }
    }

    @Test fun layerIsStaticClippedTranslucentAndRetainsHoverAndInvalidFieldEdge() {
        for (density in listOf(1f,1.5f)) for (c in listOf(greyNight,protectedNight)) {
            val shape = RoundedCornerShape(14.dp)
            fun image(bg: Color, hover: Float): IntArray {
                val w=(164*density).toInt(); val h=(80*density).toInt()
                val scene = ImageComposeScene(w,h,Density(density)) {
                    CompositionLocalProvider(LocalGhostColors provides c) {
                        Row(Modifier.fillMaxSize().background(bg).padding(4.dp)) {
                            Box(Modifier.size(72.dp).plate(shape) { hover })
                            Spacer(Modifier.width(4.dp))
                            Box(Modifier.size(72.dp).insetPlate(shape,c.bad))
                        }
                    }
                }
                try {
                    fun sample(time: Long) = scene.render(time).use { img ->
                        Bitmap().use { bm ->
                            assertTrue(bm.allocPixels(img.imageInfo));assertTrue(img.readPixels(bm))
                            IntArray(w*h) { n -> bm.getColor(n%w,n/w) }
                        }
                    }
                    val result=sample(1_000_000_000L)
                    assertContentEquals(result,sample(1_500_000_000L),"static plate advanced without input")
                    return result
                } finally { scene.close() }
            }
            val bright=image(Color.White,0f);val dark=image(Color.Black,0f);val hovered=image(Color.White,1f)
            val w=(164*density).toInt()
            fun at(x:Int,y:Int)=(y*density).toInt()*w+(x*density).toInt()
            assertEquals(Color.White.toArgb(),bright[at(4,4)])
            assertEquals(Color.Black.toArgb(),dark[at(4,4)])
            assertNotEquals(bright[at(38,38)],dark[at(38,38)],"the backdrop should faintly come through")
            assertEquals(bright[at(38,38)],hovered[at(38,38)],"hover belongs on the edge")
            assertNotEquals(bright[at(40,4)],hovered[at(40,4)])
            assertNotEquals(bright[at(41,12)],bright[at(41,63)],"body should retain depth")
            assertTrue(Color(bright[at(115,4)]).red>Color(bright[at(115,4)]).green)
        }
    }

    @Test fun denseFieldExtraProxyControlsAndDialogMaterialsRenderOffscreen() {
        val dir=File("build/reports/smoked-glass").apply { mkdirs() }
        for (d in listOf(1f,1.5f)) for (c in listOf(greyNight,protectedNight)) {
            val scene=ImageComposeScene((380*d).toInt(),(320*d).toInt(),Density(d)) {
                CompositionLocalProvider(LocalGhostColors provides c) {
                    Box(Modifier.fillMaxSize().background(Color(0xFF71819C)).padding(16.dp)) {
                        Column(Modifier.fillMaxWidth().dialogPlate(RoundedCornerShape(22.dp)).padding(16.dp)) {
                            Text("Local SOCKS5",color=c.ink)
                            Spacer(Modifier.height(8.dp))
                            PortField("Port",11086,Modifier.fillMaxWidth()) {}
                            Spacer(Modifier.height(12.dp))
                            ExtraProxyPolicyControls(ExtraProxy("fixture",port=11086),null,null,emptyList(),{},{},{})
                        }
                    }
                }
            }
            try {
                scene.render(1_000_000_000L).use { img ->
                    assertEquals((380*d).toInt(),img.width)
                    img.encodeToData(EncodedImageFormat.PNG)!!.use { data ->
                        File(dir,"proxy-modal-${c.lit}-$d.png").writeBytes(data.bytes)
                    }
                }
            } finally { scene.close() }
        }
    }
}
