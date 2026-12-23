package app.ghostly.core.mihomo

import app.ghostly.core.JsonX
import app.ghostly.core.model.Server
import app.ghostly.core.model.Profile
import app.ghostly.core.vpn.Probe
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.URLProtocol
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.http.appendPathSegments
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** A proxy group as the UI shows it: a selector (pick by hand) or an automatic one (url-test, fallback…). */
data class ProxyGroupInfo(
    val name: String,
    /** Selector, URLTest, Fallback, LoadBalance, Relay… (mihomo names). */
    val type: String,
    val now: String?,
    val members: List<String>,
    /** Last measured delay per member, ms; 0 = timeout/failed, absent = never tested. */
    val delays: Map<String, Int>,
    /** Member is a group itself (nested selectors). */
    val nestedGroups: Set<String>,
) {
    val selectable: Boolean get() = type.equals("Selector", ignoreCase = true)
}

/** A scoped measurement of the actual requested HTTP method and status, never a native HEAD estimate. */
interface MihomoScopedProbe {
    val names: Set<String>
    val privateGroups: Set<String>
    fun owns(server: Server): Boolean
    fun ownsProfile(profile: Profile): Boolean
    suspend fun measure(client: MihomoApi, name: String, url: String, method: String): Long
}

/** mihomo's REST controller (the same API Clash dashboards use), on loopback with a secret. */
class MihomoApi(val port: Int, private val secret: String, private val scoped: MihomoScopedProbe? = null) {
    private data class Reading(val url: String, val method: String, val delay: Long)
    private val verified = MutableStateFlow<Map<String, Reading>>(emptyMap())

    private val client = HttpClient { expectSuccess = false }

    /** Diagnostics sink: platforms that keep a core log route select results into it. */
    var log: (String) -> Unit = {}

    private fun HttpRequestBuilder.endpoint(vararg segments: String, query: Map<String, String> = emptyMap()) {
        url {
            protocol = URLProtocol.HTTP
            host = "127.0.0.1"
            this.port = this@MihomoApi.port
            appendPathSegments(*segments)
            query.forEach { (k, v) -> parameters.append(k, v) }
        }
        header("Authorization", "Bearer $secret")
    }

    suspend fun version(): String? = runCatching {
        withTimeoutOrNull(1500) {
            val r = client.get { endpoint("version") }
            if (!r.status.isSuccess()) return@withTimeoutOrNull null
            JsonX.parseToJsonElement(r.bodyAsText()).jsonObject["version"]?.jsonPrimitive?.contentOrNull ?: "mihomo"
        }
    }.getOrNull()

    suspend fun ready(): Boolean = version() != null

    /** Groups in config order (GLOBAL lists them that way), hidden ones and GLOBAL itself left out. */
    suspend fun groups(includeGlobal: Boolean = false, probeUrl: String? = null): List<ProxyGroupInfo> {
        // A refused or blocked request must not escape: callers run in plain launches (a crash, not an empty list).
        val body = runCatching { withTimeoutOrNull(4000) { client.get { endpoint("proxies") }.bodyAsText() } }
            .getOrNull() ?: return emptyList()
        val all = JsonX.parseToJsonElement(body).jsonObject["proxies"] as? JsonObject ?: return emptyList()
        fun delayOf(name: String): Int? {
            val reading = verified.value[name] ?: return null
            return if (reading.url == probeUrl && reading.method == Probe.httpMethod) reading.delay.coerceAtLeast(0).toInt() else null
        }
        val groupTypes = setOf("selector", "urltest", "fallback", "loadbalance", "relay", "smart")
        fun isGroup(name: String) = ((all[name] as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull?.lowercase()) in groupTypes
        val order = ((all["GLOBAL"] as? JsonObject)?.get("all") as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }
        val names = (order + all.keys).distinct().filter { isGroup(it) && (includeGlobal || it != "GLOBAL") }
        return names.mapNotNull { name ->
            val g = all[name] as? JsonObject ?: return@mapNotNull null
            if (g["hidden"]?.jsonPrimitive?.contentOrNull == "true") return@mapNotNull null
            val members = (g["all"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }
                .filterNot { it in scoped?.privateGroups.orEmpty() }
            ProxyGroupInfo(
                name = name,
                type = g["type"]?.jsonPrimitive?.contentOrNull ?: "Selector",
                now = g["now"]?.jsonPrimitive?.contentOrNull,
                members = members,
                delays = members.mapNotNull { m -> delayOf(m)?.let { m to it } }.toMap(),
                nestedGroups = members.filter(::isGroup).toSet(),
            )
        }
    }

    suspend fun select(group: String, name: String): Boolean = runCatching {
        val r = client.put {
            endpoint("proxies", group)
            contentType(ContentType.Application.Json)
            setBody(JsonObject(mapOf("name" to JsonPrimitive(name))).toString())
        }
        if (!r.status.isSuccess()) log("select \"$group\" → \"$name\": ${r.status} ${r.bodyAsText().take(200)}")
        r.status.isSuccess()
    }.getOrElse { log("select \"$group\" → \"$name\": ${it.message}"); false }

    /** Native /delay and /group/delay use HEAD and can report positive milliseconds after HTTP 503.
     * Only measurements from a known installed row are shown. Group requests never move user selectors. */
    suspend fun testGroup(group: String, url: String): Map<String, Int> {
        val scope = scoped ?: return emptyMap()
        val defs = groups().associateBy { it.name }
        val visited = mutableSetOf<String>()
        val rows = mutableSetOf<String>()
        fun walk(name: String) {
            if (!visited.add(name)) return
            val g = defs[name]
            if (g == null) { if (name in scope.names) rows += name }
            else g.members.forEach(::walk)
        }
        walk(group)
        val method = Probe.httpMethod
        // Bounded workers, including a large profile. The private core listeners are shared with individual pings.
        rows.chunked(2).forEach { pair ->
            coroutineScope { pair.forEach { name -> launch { measure(name, url, method) } } }
        }
        return rows.mapNotNull { name ->
            val r = verified.value[name]
            if (r != null && r.url == url && r.method == method) name to r.delay.coerceAtLeast(0).toInt() else null
        }.toMap()
    }

    fun ownsProfile(profile: Profile): Boolean = scoped?.ownsProfile(profile) == true

    /** A profile update can reuse a display name; reject results for configurations absent from this core. */
    suspend fun delay(server: Server, url: String): Long {
        if (scoped?.owns(server) != true) return Probe.UNAVAILABLE
        return measure(server.name, url, Probe.httpMethod)
    }

    private suspend fun measure(name: String, url: String, method: String): Long {
        val delay = try {
            scoped?.measure(this, name, url, method) ?: Probe.UNAVAILABLE
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Probe.UNAVAILABLE
        }
        if (delay != Probe.UNAVAILABLE) verified.update { it + (name to Reading(url, method, delay)) }
        else verified.update { it - name }
        return delay
    }

    /** Proxy names of a proxy-provider, in file order. */
    suspend fun providerProxies(provider: String): List<String> = runCatching {
        val r = client.get { endpoint("providers", "proxies", provider) }
        (JsonX.parseToJsonElement(r.bodyAsText()).jsonObject["proxies"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull }
    }.getOrDefault(emptyList())

    /** Applies picks from [MihomoConfigBuilder]; provider picks are resolved to names first. */
    suspend fun applyPicks(picks: List<MihomoPick>): Boolean = confirmPicks(
        picks, ::providerProxies, ::select, selected = { group ->
            runCatching {
                val r = client.get { endpoint("proxies", group) }
                if (!r.status.isSuccess()) null else
                    JsonX.parseToJsonElement(r.bodyAsText()).jsonObject["now"]?.jsonPrimitive?.contentOrNull
            }.getOrNull()
        }, close = ::closeConnections,
    )

    /** Drops live connections so they reconnect through the newly selected proxy. */
    suspend fun closeConnections() {
        runCatching { client.delete { endpoint("connections") } }
    }

    /** Up/down bytes per second, one pair a second, while the core runs. */
    fun traffic(): Flow<Pair<Long, Long>> = flow {
        client.prepareGet { endpoint("traffic") }.execute { r ->
            val ch = r.bodyAsChannel()
            while (true) {
                val line = ch.readUTF8Line() ?: break
                if (line.isBlank()) continue
                val o = runCatching { JsonX.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                emit((o["up"]?.jsonPrimitive?.longOrNull ?: 0L) to (o["down"]?.jsonPrimitive?.longOrNull ?: 0L))
            }
        }
    }

    fun close() = client.close()

    private fun JsonArray?.orEmpty(): List<kotlinx.serialization.json.JsonElement> = this ?: emptyList()
}
