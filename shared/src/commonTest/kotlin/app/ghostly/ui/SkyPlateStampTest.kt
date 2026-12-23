package app.ghostly.ui

import androidx.compose.ui.unit.LayoutDirection
import app.ghostly.ui.components.PlateMode
import app.ghostly.ui.components.SkyPlateStamp
import kotlin.test.Test
import kotlin.test.assertEquals

class SkyPlateStampTest {
    @Test fun recordOnStabilityReplayUntilAnyMaterialInputChanges() {
        val stamp = SkyPlateStamp()
        val key = floatArrayOf(1180f, 740f, 380f, 410f, 0.1f, 1f, 0.2f, 0.9f, 1f, 1.5f)
        val palette = Any()
        fun step(k: FloatArray = key, stable: Boolean = true, token: Any = palette, rtl: Boolean = false) =
            stamp.mode(stable, k[0], k[1], k[2], k[3], k[4], k[5], k[6], k[7], k[8], k[9], token,
                if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr)

        assertEquals(PlateMode.Direct, step())
        assertEquals(PlateMode.Record, step())
        repeat(178) { assertEquals(PlateMode.Replay, step()) }
        for (i in key.indices) {
            val changed = key.copyOf().apply { this[i] = Float.fromBits(this[i].toBits() + 1) }
            assertEquals(PlateMode.Direct, step(changed))
            assertEquals(PlateMode.Direct, step())
            assertEquals(PlateMode.Record, step())
            assertEquals(PlateMode.Replay, step())
        }
        assertEquals(PlateMode.Direct, step(token = Any()))
        assertEquals(PlateMode.Direct, step(rtl = true))
        repeat(3) { assertEquals(PlateMode.Direct, step(stable = false)) }
        assertEquals(PlateMode.Direct, step())
        assertEquals(PlateMode.Record, step())
        assertEquals(PlateMode.Replay, step())
    }
}
