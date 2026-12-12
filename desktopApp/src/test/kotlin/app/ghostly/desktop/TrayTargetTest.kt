package app.ghostly.desktop

import app.ghostly.core.vpn.VpnState
import app.ghostly.desktop.TrayTarget.Action
import app.ghostly.i18n.tr
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TrayTargetTest {
    private val active = VpnState.Connected(1, "A")
    private val failed = VpnState.Failed("fixture", nonce = 1)

    @Test
    fun delayedDisconnectCannotRestartOrStopANewerSession() {
        val target = TrayTarget(active, "A")
        assertEquals(Action.DISCONNECT, target.action(active, "A"))
        assertNull(target.action(VpnState.Idle, "A"))
        assertNull(target.action(failed, "A"))
        assertNull(target.action(active.copy(since = 2), "A"))
        assertNull(target.action(active, "B"))
    }

    @Test
    fun delayedRetryDoesNotDisconnectRecoveredVpnOrSwitchSelection() {
        val target = TrayTarget(failed, "A")
        assertEquals(tr("Ещё раз"), target.title)
        assertEquals(Action.CONNECT, target.action(failed, "A"))
        assertNull(target.action(active, "A"))
        assertNull(target.action(failed.copy(nonce = 2), "A"))
        assertNull(TrayTarget(VpnState.Idle, "A").action(VpnState.Idle, "B"))
    }

    @Test
    fun transitionalStatesMatchTheWindowAndNoProfileCannotConnect() {
        val cancel = TrayTarget(VpnState.Connecting, "A")
        assertEquals(tr("Отменить"), cancel.title)
        assertEquals(Action.DISCONNECT, cancel.action(VpnState.Connecting, "A"))
        val wait = TrayTarget(VpnState.Disconnecting, "A")
        assertEquals(tr("Отключаю…"), wait.title)
        assertNull(wait.action(VpnState.Disconnecting, "A"))
        assertNull(TrayTarget(VpnState.Idle, null).action(VpnState.Idle, null))
        assertEquals(Action.CONNECT, TrayTarget(VpnState.Idle, "A").action(VpnState.Idle, "A"))
    }
}
