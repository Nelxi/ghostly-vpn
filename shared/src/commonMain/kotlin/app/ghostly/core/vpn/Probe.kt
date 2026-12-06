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

    @Volatile var method: PingMethod = PingMethod.PROXY_GET

    /** HTTP method for probes through the proxy: HEAD only when the user picked it. */
    val httpMethod: String get() = if (method == PingMethod.PROXY_HEAD) "HEAD" else "GET"

    fun expectedStatus(url: String): Int? = if (url == DEFAULT_URL || url == FALLBACK_URL) 204 else null

    /** Retry the built-in target against an independent host. Custom URLs are used as supplied. */
    suspend fun measure(url: String, request: suspend (String) -> Long?): Long? {
        val ms = request(url)
        return if (ms != null && ms != UNAVAILABLE && ms <= 0 && url == DEFAULT_URL) request(FALLBACK_URL) else ms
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
            try {
                request(batch, target) { id, ms ->
                    if (ms != UNAVAILABLE) {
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
        val failed = servers.filter { first[it.id]?.let { ms -> ms <= 0 } == true }
        val retry = if (url == DEFAULT_URL && failed.isNotEmpty()) attempt(failed, FALLBACK_URL) else emptyMap()
        servers.forEach { server ->
            if ((first[server.id] ?: 0) <= 0) {
                val ms = retry[server.id] ?: first[server.id]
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
