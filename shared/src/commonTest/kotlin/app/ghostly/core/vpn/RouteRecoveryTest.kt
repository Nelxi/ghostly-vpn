package app.ghostly.core.vpn

import app.ghostly.core.model.Server
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class RouteRecoveryTest {
    private val backup = Server(id = "backup", name = "Backup", protocol = "vless", host = "example.invalid", port = 443)

    @Test
    fun tunFailureWrongSessionAndExhaustedSwitchesDoNotStartProbes() {
        assertFalse(RouteRecovery.eligible(VpnState.Failed("TUN"), backup, 0))
        assertFalse(RouteRecovery.eligible(VpnState.Connecting, backup, 0))
        assertFalse(RouteRecovery.eligible(VpnState.Connected(1, "other"), backup, 0))
        assertFalse(RouteRecovery.eligible(VpnState.Connected(1, backup.id), backup, 3))
        assertTrue(RouteRecovery.eligible(VpnState.Connected(1, backup.id), backup, 0))
    }

    @Test
    fun onlyARealNegativeMeasurementCounts() {
        assertFalse(RouteRecovery.failed(Probe.UNAVAILABLE))
        assertFalse(RouteRecovery.failed(10))
        assertTrue(RouteRecovery.failed(-1))
    }

    @Test
    fun probeOverlapsConfirmationAndDoesNotSwitchOnFirstTimeout() = runTest {
        val events = mutableListOf<String>()
        val next = RouteRecovery.confirm(6000, { true }, {
            events += "retry at $currentTime"
            -1L
        }) {
            events += "reserve at $currentTime"
            delay(1500)
            backup
        }
        assertEquals(backup, next)
        assertEquals(listOf("reserve at 0", "retry at 1000"), events)
        assertEquals(1500L, currentTime)
    }

    @Test
    fun recoveredOrUnmeasurablePrimaryCancelsSearch() = runTest {
        for (ms in listOf(25L, Probe.UNAVAILABLE)) {
            var cancelled = false
            val next = RouteRecovery.confirm(6000, { true }, { ms }) {
                try { awaitCancellation() } finally { cancelled = true }
            }
            assertNull(next)
            assertTrue(cancelled)
        }
    }

    @Test
    fun networkOrSessionChangeDiscardsTheAnswer() = runTest {
        var current = true
        assertNull(RouteRecovery.confirm(6000, { current }, { -1L }) {
            delay(1500)
            current = false
            backup
        })
        assertNull(RouteRecovery.confirm(6000, { current }, { error("stale recheck") }) {
            error("stale probe")
        })
    }

    @Test
    fun manualStopCancelsBothOperations() = runTest {
        var cancelled = false
        val job = async {
            RouteRecovery.confirm(6000, { true }, { error("unexpected retry") }) {
                try { awaitCancellation() } finally { cancelled = true }
            }
        }
        runCurrent()
        job.cancelAndJoin()
        assertTrue(cancelled)
        assertEquals(0L, currentTime)
    }

    @Test
    fun noAnswerAndHungReserveNeverPromoteAnUnverifiedServer() = runTest {
        assertNull(RouteRecovery.confirm(6000, { true }, { -1L }) { null })
        assertNull(RouteRecovery.confirm(6000, { true }, { -1L }) { awaitCancellation() })
        assertEquals(7000L, currentTime)
    }
}
