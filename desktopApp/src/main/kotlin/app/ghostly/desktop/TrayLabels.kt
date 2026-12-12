package app.ghostly.desktop

import app.ghostly.core.GhostlyController
import app.ghostly.core.vpn.VpnState
import app.ghostly.i18n.tr
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.launch

internal data class TrayLabels(
    val open: String,
    val toggle: String,
    val exit: String,
    val tooltip: String,
    val onToggle: (() -> Unit)? = null,
)

/** Commands belong to the session and selection shown when the menu opened, not when AWT unblocks. */
internal class TrayTarget(private val state: VpnState, private val serverId: String?) {
    enum class Action { CONNECT, DISCONNECT }

    val title = when (state) {
        VpnState.Idle -> tr("Подключить")
        VpnState.Connecting -> tr("Отменить")
        is VpnState.Connected -> tr("Отключить")
        VpnState.Disconnecting -> tr("Отключаю…")
        is VpnState.Failed -> tr("Ещё раз")
    }

    val tooltip = when (state) {
        VpnState.Idle -> "Ghostly"
        VpnState.Connecting -> "Ghostly: " + tr("Подключаюсь…")
        is VpnState.Connected -> tr("Ghostly — защищено")
        VpnState.Disconnecting -> "Ghostly: " + tr("Отключаюсь…")
        is VpnState.Failed -> "Ghostly: " + tr("Не удалось подключиться")
    }

    fun action(current: VpnState, selected: String?): Action? {
        if (state != current || serverId != selected) return null
        return when (state) {
            VpnState.Idle, is VpnState.Failed -> if (serverId != null) Action.CONNECT else null
            VpnState.Connecting, is VpnState.Connected -> Action.DISCONNECT
            VpnState.Disconnecting -> null
        }
    }
}

internal fun trayLabels(c: GhostlyController, state: VpnState, serverId: String?): TrayLabels {
    val target = TrayTarget(state, serverId)
    val pending = AtomicBoolean()
    fun submit() {
        if (!pending.compareAndSet(false, true)) return
        c.scope.launch {
            when (target.action(c.state.value, c.selectedServer()?.id)) {
                TrayTarget.Action.CONNECT -> c.connect()
                TrayTarget.Action.DISCONNECT -> c.disconnect()
                null -> Unit
            }
        }.invokeOnCompletion { pending.set(false) }
    }
    val action = if (target.action(state, serverId) == null) null else ::submit
    return TrayLabels(tr("Открыть Ghostly"), target.title, tr("Выход"), target.tooltip, action)
}
