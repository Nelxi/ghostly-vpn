package app.ghostly.core.mihomo

import app.ghostly.core.model.Server
import app.ghostly.core.model.Profile
import app.ghostly.core.model.AppSettings
import app.ghostly.core.vpn.Probe
import app.ghostly.core.vpn.UnifiedDelay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlinx.serialization.json.*
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID

/** An authenticated, named test channel. Never changes the user's current selector or follows MATCH/DIRECT. */
class MihomoProbeChannels private constructor(
    val config: JsonObject, private val installed: Map<String, Server>, private val channels: List<Lane>,
    private val password: String, private val sourceProvider: String?, private val fileOrder: List<String>,
    private val source: Profile?,
) : MihomoScopedProbe {
    private class Lane(val group: String, val port: Int)
    private val available = Channel<Lane>(capacity = maxOf(1, channels.size)).apply { channels.forEach { trySend(it) } }
    override val names get() = installed.keys
    override val privateGroups = channels.map { it.group }.toSet()
    override fun owns(server: Server) = installed[server.name] == server
    override fun ownsProfile(profile: Profile): Boolean = source != null && source.id == profile.id &&
        source.mihomo == profile.mihomo && (source.mihomo != null || source.servers == profile.servers)

    override suspend fun measure(client: MihomoApi, name: String, url: String, method: String): Long {
        if (name !in installed || channels.isEmpty() || method !in setOf("GET", "HEAD")) return Probe.UNAVAILABLE
        val lane = available.receive()
        try {
            if (sourceProvider != null) {
                val actual = client.providerProxies(sourceProvider)
                val index = fileOrder.indexOf(name)
                if (actual.size != fileOrder.size || index < 0 || actual[index] != name || actual.count { it == name } != 1) return Probe.UNAVAILABLE
            }
            if (!client.select(lane.group, name)) return Probe.UNAVAILABLE
            return withContext(Dispatchers.IO) {
                val socket = Socket()
                suspendCancellableCoroutine { result ->
                    // A coroutine cancellation or service handover also interrupts a blocked read.
                    result.invokeOnCancellation { runCatching { socket.close() } }
                    val ms = socket.use { throughLane(it, lane.port, url, method) }
                    if (result.isActive) result.resume(ms)
                }
            }
        } finally {
            // The group is private, but do not leave a usable target on an idle lane. A dead
            // core cannot expose it; the next use always selects its own exact name first.
            try {
                withContext(NonCancellable) { withTimeoutOrNull(1_000) { client.select(lane.group, "REJECT") } }
            } finally {
                available.trySend(lane)
            }
        }
    }

    /** Credentials are ephemeral, independent of the REST token and the user's proxy accounts. The
     * only offered SOCKS method is username/password; a wrong/missing listener isn't a dead server. */
    private fun throughLane(socket: Socket, port: Int, url: String, method: String): Long {
        val out: java.io.OutputStream
        val input: DataInputStream
        try {
            socket.connect(InetSocketAddress("127.0.0.1", port), 1_500)
            socket.soTimeout = 1_500
            out = socket.getOutputStream()
            input = DataInputStream(socket.getInputStream())
            out.write(byteArrayOf(5, 1, 2))
            out.flush()
            if (input.readUnsignedByte() != 5 || input.readUnsignedByte() != 2) return Probe.UNAVAILABLE
            val u = USER.toByteArray(Charsets.US_ASCII)
            val p = password.toByteArray(Charsets.US_ASCII)
            out.write(byteArrayOf(1, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p)
            out.flush()
            if (input.readUnsignedByte() != 1 || input.readUnsignedByte() != 0) return Probe.UNAVAILABLE
        } catch (_: java.io.IOException) {
            return Probe.UNAVAILABLE
        }
        return UnifiedDelay.viaConnection(socket, url, method) { host, targetPort ->
            require(targetPort in 1..65535)
            val name = host.removePrefix("[").removeSuffix("]")
            val address = if (':' in name) {
                require('%' !in name)
                val bytes = InetAddress.getByName(name).address
                require(bytes.size == 16)
                byteArrayOf(4) + bytes
            } else {
                // Do not resolve probe hostnames on the system network.
                val bytes = java.net.IDN.toASCII(name).toByteArray(Charsets.US_ASCII)
                require(bytes.size in 1..255)
                byteArrayOf(3, bytes.size.toByte()) + bytes
            }
            out.write(byteArrayOf(5, 1, 0) + address + byteArrayOf((targetPort ushr 8).toByte(), targetPort.toByte()))
            out.flush()
            require(input.readUnsignedByte() == 5 && input.readUnsignedByte() == 0 && input.readUnsignedByte() == 0)
            val length = when (input.readUnsignedByte()) {
                1 -> 4
                4 -> 16
                3 -> input.readUnsignedByte()
                else -> error("Invalid SOCKS address")
            }
            input.readFully(ByteArray(length + 2))
        }
    }

    companion object {
        private const val USER = "ghostly-probe"
        private const val PREFIX = "ghostly-latency-private-"
        private val reserved = setOf("GLOBAL", "DIRECT", "COMPATIBLE", "PASS", "PASS-RULE", "REJECT", "REJECT-DROP", "DNS")
        private val types = setOf("http", "socks5", "ss", "ssr", "vmess", "vless", "trojan", "hysteria", "hysteria2", "hy2", "tuic", "wireguard", "ssh", "snell", "anytls", "mieru", "trusttunnel", "masque", "sudoku")
        /** Two lanes maximum per active core, even for thousands of servers. Existing provider config is not re-routed. */
        fun prepare(base: JsonObject, servers: List<Server>, provider: String? = null, source: Profile? = null): MihomoProbeChannels {
            val groups = (base["proxy-groups"] as? JsonArray).orEmpty()
            val originalListeners = (base["listeners"] as? JsonArray).orEmpty()
            val listeners = originalListeners.filterIsInstance<JsonObject>()
            val proxies = (base["proxies"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            val raw = proxies.groupBy { it.text("name") }
            val candidates = servers.groupBy { it.name }.mapNotNull { (name, list) ->
                val row = list.singleOrNull() ?: return@mapNotNull null
                if (name.isBlank() || name in reserved || name.startsWith(PREFIX) || row.isAuto || !row.canPing) return@mapNotNull null
                if (provider == null) {
                    val ob = row.mihomo ?: return@mapNotNull null
                    if (raw[name]?.singleOrNull() != ob || ob.text("type")?.lowercase() !in types) return@mapNotNull null
                } else if (row.link == null || row.config != null || row.mihomo != null || row.protocol.lowercase() !in types + setOf("shadowsocks", "socks")) return@mapNotNull null
                name to row
            }.toMap()
            val pass = UUID.randomUUID().toString()
            val empty = { MihomoProbeChannels(base, emptyMap(), emptyList(), pass, provider, emptyList(), source) }
            if (candidates.isEmpty() || base.toString().contains(PREFIX)) return empty()
            if ((base["skip-auth-prefixes"] as? JsonArray)?.isNotEmpty() == true) return empty()
            if (provider != null && provider !in (base["proxy-providers"] as? JsonObject).orEmpty()) return empty()
            val used = listOf("port", "socks-port", "mixed-port", "redir-port", "tproxy-port").mapNotNull { base.text(it)?.toIntOrNull() }.toSet() +
                listeners.mapNotNull { it.text("port")?.toIntOrNull() } + listOfNotNull(base.text("external-controller")?.substringAfterLast(':')?.toIntOrNull())
            val held = mutableListOf<ServerSocket>()
            val lanes = try {
                (0 until minOf(2, candidates.size)).map { i ->
                    var port: Int
                    do {
                        val socket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
                        held += socket; port = socket.localPort
                    } while (port in used)
                    Lane(PREFIX + i, port)
                }
            } catch (_: java.io.IOException) { return empty() } finally { held.forEach { runCatching { it.close() } } }
            val privateGroups = lanes.map { lane -> buildJsonObject {
                put("name", lane.group); put("type", "select"); put("hidden", true)
                putJsonArray("proxies") { add("REJECT"); if (provider == null) candidates.keys.forEach { add(it) } }
                if (provider != null) putJsonArray("use") { add(provider) }
            } }
            val privateListeners = lanes.map { lane -> buildJsonObject {
                put("name", lane.group + "-in"); put("listen", "127.0.0.1"); put("type", "socks")
                put("port", lane.port); put("udp", false); put("proxy", lane.group)
                putJsonArray("users") { add(buildJsonObject { put("username", USER); put("password", pass) }) }
            } }
            val result = JsonObject(base + mapOf(
                "proxy-groups" to JsonArray(groups + privateGroups), "listeners" to JsonArray(originalListeners + privateListeners),
                "skip-auth-prefixes" to JsonArray(emptyList())
            ))
            val fileOrder = if (provider == null) emptyList() else MihomoConfigBuilder.orderedLinks(servers).map { it.name }
            return MihomoProbeChannels(result, candidates, lanes, pass, provider, fileOrder, source)
        }
        class Preview(val channels: MihomoProbeChannels, val links: String?)
        /** Build only the local file or static peers, with the effective host/DNS policy. Never take
         * remote providers, dashboards, subscriptions, TUN devices or public listeners into a probe. */
        fun preview(profile: Profile, requested: List<Server>, settings: AppSettings, controller: Int, secret: String): Preview? {
            val seed = requested.firstOrNull() ?: return null
            // Arbitrary remote providers, rule-sets and custom DNS routes cannot be replicated by
            // an isolated thumbnail without changing or fetching another subscription. Test the running core instead.
            val cfg = profile.mihomo
            if (cfg != null && (listOf("rule-providers", "proxy-providers", "sub-rules").any {
                    (cfg[it] as? JsonObject)?.isNotEmpty() == true
                } || (cfg["dns"] as? JsonObject)?.text("respect-rules") == "true")) return null
            val base = MihomoConfigBuilder.build(seed, profile, settings, MihomoIngress(controller, secret))
            val links = base.links
            val provider = if (links == null) null else MihomoConfigBuilder.LINKS_PROVIDER
            val static = (base.config["proxies"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            val byName = static.groupBy { it.text("name") }
            val dependencies = linkedMapOf<String, JsonObject>()
            // An uninstalled group/provider used as dialer is not equivalent to direct. Leave its row unmeasured.
            fun chain(name: String, seen: Set<String>): List<JsonObject>? {
                if (name in seen || seen.size > 32) return null
                val p = byName[name]?.singleOrNull() ?: return null
                if (p.text("type")?.lowercase() !in types) return null
                val dep = p.text("dialer-proxy")?.takeIf { it.isNotBlank() }
                return if (dep == null || dep == "DIRECT") listOf(p) else chain(dep, seen + name)?.plus(p)
            }
            val rows = if (links != null) MihomoConfigBuilder.orderedLinks(profile.servers) else requested.filter { row ->
                val path = chain(row.name, emptySet()) ?: return@filter false
                path.forEach { dependencies[it.text("name")!!] = it }; true
            }
            if (rows.isEmpty()) return null
            val config = buildJsonObject {
                put("log-level", "silent"); put("mode", "rule"); put("geo-auto-update", false)
                put("external-controller", "127.0.0.1:$controller"); put("secret", secret)
                put("allow-lan", false); put("unified-delay", true)
                for (key in listOf("hosts", "ipv6", "dns", "geodata-mode")) base.config[key]?.let { value ->
                    put(key, if (key == "dns" && value is JsonObject) JsonObject(value - "listen") else value)
                }
                if (provider == null) put("proxies", JsonArray(dependencies.values.toList())) else putJsonObject("proxy-providers") {
                    putJsonObject(provider) { put("type", "file"); put("path", MihomoConfigBuilder.LINKS_FILE) }
                }
                // Only health-check traffic enters via SpecialProxy; this rule does not select its route.
                putJsonArray("rules") { add("MATCH,DIRECT") }
            }
            return Preview(prepare(config, rows, provider, profile), links)
        }
        private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    }
}
