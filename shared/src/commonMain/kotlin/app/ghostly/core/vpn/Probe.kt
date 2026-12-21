package app.ghostly.core.vpn

import app.ghostly.core.model.PingMethod
import app.ghostly.core.model.Server
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlin.concurrent.Volatile

/**
 * How HTTP latency probes through a core are made, shared by every backend (server pings, the
 * connection guard). Set by the controller from [app.ghostly.core.model.AppSettings.pingMethod].
 */
object Probe {
    /** The probe could not run, so there is no measurement to display. */
    const val UNAVAILABLE = Long.MIN_VALUE
    const val DEFAULT_URL = "https://www.gstatic.com/generate_204"
    internal const val FALLBACK_URL = "https://cp.cloudflare.com/generate_204"
    internal const val OWNED_URL = "https://ghostlyvpn.com/route-check/v1"
    private val builtInTargets = listOf(DEFAULT_URL, FALLBACK_URL, OWNED_URL)

    @Volatile var method: PingMethod = PingMethod.PROXY_GET

    /** HTTP method for probes through the proxy: HEAD only when the user picked it. */
    val httpMethod: String get() = if (method == PingMethod.PROXY_HEAD) "HEAD" else "GET"

    fun expectedStatus(url: String): Int? = if (url in builtInTargets) 204 else null

    private fun targets(url: String): List<String> =
        if (url in builtInTargets) listOf(url) + builtInTargets.filterNot { it == url } else listOf(url)

    /** Retry the built-in target against an independent host. Custom URLs are used as supplied. */
    suspend fun measure(url: String, request: suspend (String) -> Long?): Long? {
        var last: Long? = null
        for (target in targets(url)) {
            last = request(target)
            if (last == null || last == UNAVAILABLE || last > 0) return last
        }
        return last
    }

    /** Publish successes immediately and retry only servers whose first measurement failed. */
    suspend fun measureServers(
        servers: List<Server>,
        url: String,
        request: suspend (List<Server>, String, (String, Long) -> Unit) -> Unit,
        result: (String, Long?) -> Unit,
    ) {
        suspend fun attempt(batch: List<Server>, target: String): Map<String, Long> {
            val results = MutableStateFlow<Map<String, Long>>(emptyMap())
            val ids = batch.map { it.id }.toSet()
            try {
                request(batch, target) { id, ms ->
                    if (id in ids && ms != UNAVAILABLE) {
                        results.update { it + (id to ms) }
                        if (ms > 0) result(id, ms)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Some backends can stop before reporting every server.
            }
            return results.value
        }

        val first = attempt(servers, url)
        val latest = first.toMutableMap()
        for (target in targets(url).drop(1)) {
            val failed = servers.filter { latest[it.id]?.let { ms -> ms <= 0 } == true }
            if (failed.isEmpty()) break
            latest.putAll(attempt(failed, target))
        }
        servers.forEach { server ->
            if ((first[server.id] ?: 0) <= 0) {
                val ms = latest[server.id]
                if (ms == null || ms <= 0) result(server.id, ms)
            }
        }
    }

    private val TIME = Regex("""(?:time|время|temps|zeit)\s*[=<]\s*([0-9]+(?:[.,][0-9]+)?)""", RegexOption.IGNORE_CASE)

    /** Round-trip in ms from one line of `ping` output (any locale we know), or -1. */
    fun parsePingOutput(out: String): Long {
        val m = TIME.find(out) ?: return -1
        val ms = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return -1
        return ms.toLong().coerceAtLeast(1)
    }
}
