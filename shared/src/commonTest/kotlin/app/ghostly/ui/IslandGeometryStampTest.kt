package app.ghostly.ui

import app.ghostly.ui.components.IslandGeometryStamp
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IslandGeometryStampTest {
    @Test
    fun steadyFramesReuseGeometryButEveryGeometricInputInvalidatesBothWays() {
        val stamp = IslandGeometryStamp()
        val base = floatArrayOf(1180f, 340f, 0.1f, 1f, 400f)
        fun needsBuild(key: FloatArray) = stamp.changed(key[0], key[1], key[2], key[3], key[4])
        assertTrue(needsBuild(base))
        repeat(180) { assertFalse(needsBuild(base)) }
        for (i in base.indices) {
            val changed = base.copyOf().apply { this[i] = Float.fromBits(this[i].toBits() + 1) }
            assertTrue(needsBuild(changed), "parameter $i changed by one float step")
            assertFalse(needsBuild(changed))
            assertTrue(needsBuild(base), "return from changed parameter $i")
        }
    }

    @Test
    fun dpiFloorCanChangeSkyHeightWithoutChangingWindowOrCamera() {
        val stamp = IslandGeometryStamp()
        assertTrue(stamp.changed(800f, 120f, 0f, 1f, 300f))
        assertTrue(stamp.changed(800f, 120f, 0f, 1f, 450f))
        assertFalse(stamp.changed(800f, 120f, 0f, 1f, 450f))
    }
}
