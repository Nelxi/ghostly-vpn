package app.ghostly.core

import app.ghostly.core.vpn.Latency
import kotlin.test.Test
import kotlin.test.assertEquals

class LatencyTest {
    @Test
    fun settleTakesTheMedianOfSuccessfulSamples() {
        assertEquals(48, Latency.settle(listOf(52, 48, 45)))
        assertEquals(45, Latency.settle(listOf(-1, 45, 300)))
        assertEquals(60, Latency.settle(listOf(60)))
        assertEquals(-1, Latency.settle(listOf(-1, -1)))
        assertEquals(-1, Latency.settle(emptyList()))
    }
}
