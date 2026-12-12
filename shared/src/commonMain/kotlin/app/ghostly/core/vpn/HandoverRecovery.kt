package app.ghostly.core.vpn

/** OS observation only. Validation is not a substitute for HTTP through the running core. */
data class HandoverLink(val network: ProbeNetwork, val validated: Boolean)

/** One guard/session. A listening core is not evidence that the route ever worked. */
internal class HandoverRecovery {
    enum class Action { NORMAL, RETRY, REBIND }

    private var healthy: ProbeNetwork? = null
    private var lostPath = false
    private var suspect: ProbeNetwork? = null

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
            return Action.NORMAL
        }
        if (healthy == null || !RouteRecovery.failed(ms)) return Action.NORMAL
        if (path.type == NetType.UNKNOWN) {
            lostPath = true
            return Action.RETRY
        }
        if (!lostPath && healthy == path) return Action.NORMAL
        if (!link.validated) return Action.RETRY
        if (previous != path) {
            suspect = path
            return Action.RETRY
        }
        healthy = null // never loop a broken server; another successful route must arm recovery again
        return Action.REBIND
    }
}
