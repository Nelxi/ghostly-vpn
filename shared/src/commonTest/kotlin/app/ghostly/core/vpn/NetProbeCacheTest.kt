package app.ghostly.core.vpn

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

@OptIn(ExperimentalCoroutinesApi::class)
class NetProbeCacheTest {
    private val wifi = ProbeNetwork(NetType.WIFI, 11)
    private val cell = ProbeNetwork(NetType.CELLULAR, 22)
    private var network: ProbeNetwork? = wifi
    private var calls = 0
    private var shown: NetProbeCache.Verdict? = null

    private fun TestScope.cache(measure: suspend () -> NetMode) = NetProbeCache(
        scope = this,
        current = { network },
        now = { currentTime },
        measure = { calls++; measure() },
        publish = { shown = it },
    )

    @Test
    fun cacheExpiresFromCompletionAndDoesNotCrossNetworkBoundaries() = runTest {
        val c = cache { delay(25); if (network == wifi) NetMode.OPEN else NetMode.WHITELIST }
        assertEquals(NetMode.OPEN, c.get())
        delay(7_999)
        assertEquals(NetMode.OPEN, c.get())
        assertEquals(1, calls)
        delay(1)
        assertEquals(NetMode.OPEN, c.get())
        assertEquals(2, calls)
        network = cell
        assertEquals(NetMode.WHITELIST, c.get())
        assertEquals(NetProbeCache.Verdict(cell, NetMode.WHITELIST), shown)
        network = cell.copy(handle = 23)
        assertEquals(NetMode.WHITELIST, c.get())
        assertEquals(4, calls)
        network = null
        assertNull(c.get())
        assertNull(shown)
        network = wifi
        assertEquals(NetMode.OPEN, c.get())
        assertEquals(5, calls)
    }

    @Test
    fun freshCallerCancelsStaleMeasurementWithoutWaitingForItsDeadline() = runTest {
        var cancelled = false
        val c = cache {
            if (network == wifi) {
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
            delay(10)
            NetMode.WHITELIST
        }
        val old = async { c.get() }
        runCurrent()
        network = cell
        assertEquals(NetMode.WHITELIST, c.get())
        assertNull(old.await())
        assertTrue(cancelled)
        assertEquals(10L, currentTime)
        assertEquals(NetProbeCache.Verdict(cell, NetMode.WHITELIST), shown)
    }

    @Test
    fun noReaderRequiredToRejectLateResult() = runTest {
        val c = cache { delay(100); NetMode.OPEN }
        val old = async { c.get() }
        runCurrent()
        network = cell
        assertNull(old.await())
        assertNull(shown)
        assertEquals(NetMode.OPEN, c.get())
        assertEquals(2, calls)
    }

    @Test
    fun lateWifiResultCannotReplaceNewWifiAfterAnInterveningHandover() = runTest {
        val c = cache {
            if (calls == 1) withContext(NonCancellable) {
                delay(500)
                NetMode.OFFLINE
            } else NetMode.OPEN
        }
        val first = async { c.get() }
        runCurrent()
        network = cell
        assertEquals(NetMode.OPEN, c.get())
        network = wifi
        assertEquals(NetMode.OPEN, c.get())
        assertNull(first.await())
        assertEquals(NetProbeCache.Verdict(wifi, NetMode.OPEN), shown)
    }

    @Test
    fun oneCallerCanLeaveWithoutCancellingAnotherCallersProbe() = runTest {
        val c = cache { delay(100); NetMode.OPEN }
        val home = async { c.get() }
        val guard = async { c.get() }
        runCurrent()
        home.cancelAndJoin()
        assertTrue(home.isCancelled)
        assertEquals(NetMode.OPEN, guard.await())
        assertEquals(1, calls)
    }

    @Test
    fun lastWaiterCancelsSocketsAndNoOfflineResultIsPublished() = runTest {
        var cancelled = false
        val c = cache {
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        val only = async { c.get() }
        runCurrent()
        only.cancelAndJoin()
        runCurrent()
        assertTrue(cancelled)
        assertNull(shown)
    }
}
