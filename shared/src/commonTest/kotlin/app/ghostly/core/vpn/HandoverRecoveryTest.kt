package app.ghostly.core.vpn

import app.ghostly.core.vpn.HandoverRecovery.Action.*
import kotlin.test.Test
import kotlin.test.assertEquals

class HandoverRecoveryTest {
    private val wifi = ProbeNetwork(NetType.WIFI, 20)
    private val mobile = ProbeNetwork(NetType.CELLULAR, 21)
    private val unknown = ProbeNetwork(NetType.UNKNOWN)
    private val guard = HandoverRecovery()

    private fun step(path: ProbeNetwork?, ms: Long = -1, online: Boolean = true) =
        guard.observe(path?.let { HandoverLink(it, online) }, ms)

    @Test
    fun onlyAWorkingTunnelCanArmOneRebindPerHandover() {
        repeat(3) { assertEquals(NORMAL, step(wifi)) }
        assertEquals(NORMAL, step(wifi, 15))
        repeat(3) { assertEquals(NORMAL, step(wifi)) }
        assertEquals(RETRY, step(unknown))
        assertEquals(RETRY, step(mobile))
        assertEquals(REBIND, step(mobile))
        repeat(4) { assertEquals(NORMAL, step(mobile)) }
        assertEquals(NORMAL, step(mobile, 3))
        assertEquals(RETRY, step(wifi))
        assertEquals(REBIND, step(wifi))
    }

    @Test
    fun missingInternetUnmeasuredAndChangedPathsCannotConfirmEachOther() {
        step(wifi, 1)
        assertEquals(RETRY, step(mobile))
        assertEquals(RETRY, step(mobile, online = false))
        assertEquals(RETRY, step(mobile))
        assertEquals(NORMAL, step(mobile, Probe.UNAVAILABLE))
        assertEquals(RETRY, step(mobile))
        guard.invalidateSample()
        assertEquals(RETRY, step(mobile))
        val next = mobile.copy(handle = 25)
        assertEquals(RETRY, step(next))
        assertEquals(REBIND, step(next))
    }

    @Test
    fun disableAndSelfHealingCancelPendingRebindWithoutNewDirectTraffic() {
        step(wifi, 1)
        assertEquals(RETRY, step(mobile))
        assertEquals(NORMAL, step(mobile, 3))
        assertEquals(NORMAL, step(mobile))
        assertEquals(RETRY, step(wifi))
        assertEquals(NORMAL, step(null))
        assertEquals(NORMAL, step(wifi))
    }

    @Test
    fun confirmedOutageCanReturnOnOriginalInterface() {
        step(wifi, 1)
        assertEquals(RETRY, step(unknown))
        assertEquals(RETRY, step(wifi))
        assertEquals(REBIND, step(wifi))
    }

    @Test
    fun twoRapidChangesDoNotTriggerDuplicateRebinds() {
        step(wifi, 1)
        assertEquals(RETRY, step(mobile))
        val next = mobile.copy(handle = 25)
        assertEquals(RETRY, step(next))
        assertEquals(REBIND, step(next))
        repeat(3) { assertEquals(NORMAL, step(next)) }
    }

    @Test
    fun failedDetourCanReturnToTheOriginalHandleWithoutAnUnknownSample() {
        step(wifi, 1)
        assertEquals(RETRY, step(mobile))
        assertEquals(RETRY, step(wifi))
        assertEquals(REBIND, step(wifi))
        repeat(3) { assertEquals(NORMAL, step(wifi)) }
    }

    @Test
    fun staleQueuedDecisionCannotConsumeTheOnlyRebind() {
        val latest = wifi.copy(handle = 44)
        step(wifi, 1)
        assertEquals(RETRY, step(mobile))
        assertEquals(REBIND, step(mobile))
        guard.rebindSkipped()
        assertEquals(RETRY, step(latest))
        assertEquals(REBIND, step(latest))
        repeat(3) { assertEquals(NORMAL, step(latest)) }
    }
}
