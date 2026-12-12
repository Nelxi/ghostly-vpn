package app.ghostly.core.vpn

/** OS observation only. Validation is not a substitute for HTTP through the running core. */
data class HandoverLink(val network: ProbeNetwork, val validated: Boolean)

/** One guard/session. A listening core is not evidence that the route ever worked. */
internal class HandoverRecovery {
    enum class Action { NORMAL, RETRY, REBIND }

    private var healthy: ProbeNetwork? = null
    private var lostPath = false
    private var suspect: ProbeNetwork? = null

    // A queued decision can go stale before acquiring the tunnel lock.
    private var rebindIssued = false

    fun rebindSkipped() {
        rebindIssued = false
    }

    fun invalidateSample() {
        suspect = null
    }

    /** Rebind once after two real failures on the same reachable replacement path. */
    fun observe(link: HandoverLink?, ms: Long): Action {
        val path = link?.network
        val previous = suspect
        suspect = null
        if (path == null || ms > 0) {
            healthy = path?.takeUnless { it.type == NetType.UNKNOWN }
            lostPath = false
            rebindIssued = false
            return Action.NORMAL
        }
        if (healthy == null || rebindIssued || !RouteRecovery.failed(ms)) return Action.NORMAL
        // A failed observation on another path also counts when no UNKNOWN sample was seen.
        if (path != healthy) lostPath = true
        if (!lostPath) return Action.NORMAL
        if (path.type == NetType.UNKNOWN || !link.validated) return Action.RETRY
        if (previous != path) {
            suspect = path
            return Action.RETRY
        }
        rebindIssued = true // only a skipped start or another successful route can arm recovery again
        return Action.REBIND
    }
}
