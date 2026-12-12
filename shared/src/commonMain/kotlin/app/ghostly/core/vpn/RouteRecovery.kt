package app.ghostly.core.vpn

import app.ghostly.core.model.Server
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Only a failed traffic check on a running core starts this path, never a local TUN error. */
internal object RouteRecovery {
    private const val MAX_SWITCHES = 3

    fun eligible(state: VpnState, selected: Server?, switches: Int): Boolean =
        state is VpnState.Connected && selected != null && state.serverId == selected.id &&
            !selected.isAuto && switches < MAX_SWITCHES

    fun failed(ms: Long): Boolean = ms != Probe.UNAVAILABLE && ms <= 0

    /** Probe one batch while the primary gets another chance. Stale results never change selection. */
    suspend fun confirm(
        budgetMs: Long,
        current: () -> Boolean,
        recheck: suspend () -> Long,
        reserve: suspend () -> Server?,
    ): Server? = coroutineScope {
        if (!current()) return@coroutineScope null
        val candidate = async { withTimeoutOrNull(budgetMs) { reserve() } }
        try {
            delay(ConnectRetry.delayMs(1))
            if (!current() || !failed(recheck()) || !current()) return@coroutineScope null
            candidate.await()?.takeIf { current() }
        } finally {
            candidate.cancel()
        }
    }
}
