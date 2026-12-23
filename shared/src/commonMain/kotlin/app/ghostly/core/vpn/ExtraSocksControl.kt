package app.ghostly.core.vpn

import app.ghostly.core.model.ExtraProxy
import app.ghostly.core.model.Server
import kotlinx.coroutines.flow.StateFlow

enum class ExtraSocksReason {
    WINDOWS_XRAY_ONLY, SOCKS_ONLY, LOOPBACK_ONLY, SELECT_SERVER, UNKNOWN_COUNTRY, INVALID_AUTH,
    INVALID_PORT, UNSUPPORTED_CONFIG, PORT_BUSY,
}
enum class ExtraSocksPhase { WAITING, CHECKING, ACTIVE, NO_CANDIDATES, NO_HEALTHY, RECONNECT_REQUIRED, UNAVAILABLE }
data class ExtraSocksStatus(val phase: ExtraSocksPhase, val serverName: String? = null, val reason: ExtraSocksReason? = null)

/** In-memory snapshot of the exact servers the current child actually installed; never log or persist. */
class ExtraSocksSession(
    val generation: Long,
    val installed: Map<String, List<Server>>,
    val unavailable: Map<String, ExtraSocksReason> = emptyMap(),
    /** Listener policy used at startup, without candidate/outbound secrets. Never log credentials. */
    val configured: Map<String, ExtraProxy> = emptyMap(),
)

/** Data-plane control within the desktop process, not a network API. A new generation starts blocked. */
interface ExtraSocksControl {
    val session: StateFlow<ExtraSocksSession?>
    /** Atomically narrow to installed members. Reject late generations/revisions; revoke removed flows. */
    fun restrict(generation: Long, proxyId: String, revision: Long, allowedIds: Set<String>): Boolean
    /** Measure that exact authorised route. No new core, direct fallback, or change to the active route. */
    suspend fun probe(generation: Long, proxyId: String, revision: Long, serverId: String, url: String): Long
    /** Winner for NEW associations only. Null blocks; an old generation/revision must not mutate state. */
    fun select(generation: Long, proxyId: String, revision: Long, serverId: String?): Boolean
}
