package app.ghostly.core.xray

import app.ghostly.core.model.AppSettings
import app.ghostly.core.model.DnsPreset
import app.ghostly.core.model.ExtraProxy
import app.ghostly.core.model.ExtraProxyMode
import app.ghostly.core.model.ExtraProxyType
import app.ghostly.core.model.RoutingMode
import app.ghostly.core.model.Server
import app.ghostly.core.model.SplitMode
import app.ghostly.core.vpn.LoopbackAuth
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** User-facing local proxy (SOCKS5 + HTTP), optionally with login/password. */
data class LocalProxy(
    val socksPort: Int,
    val httpPort: Int,
    val listen: String = "127.0.0.1",
    val user: String? = null,
    val pass: String? = null,
)

/** How the core receives traffic. */
sealed interface Ingress {
    /** Extra user-facing proxy next to the tunnel (null = none). */
    val proxy: LocalProxy?

    /**
     * Loopback SOCKS port for the app's own requests (subscription updates, pings) through the
     * tunnel when the direct route is blocked, guarded by [app.ghostly.core.vpn.LoopbackAuth]. 0 = none.
     */
    val appPort: Int
    val probePort: Int

    /** Android/iOS: the OS hands a TUN fd to the core (env `xray.tun.fd`). */
    data class TunFd(val mtu: Int, override val proxy: LocalProxy? = null, override val appPort: Int = 0, override val probePort: Int = 0) : Ingress

    /** Desktop TUN: the core creates the adapter itself and installs routes (needs admin/root). */
    data class TunSystem(val mtu: Int, val name: String, override val proxy: LocalProxy? = null, override val appPort: Int = 0, override val probePort: Int = 0) : Ingress

    /**
     * Desktop "system proxy": [proxy] is what the user sees; [osHttpPort] is a hidden loopback HTTP
     * port without auth that the OS proxy setting points at (Windows/macOS can't send proxy auth).
     */
    data class Proxy(override val proxy: LocalProxy, val osHttpPort: Int, override val appPort: Int = 0, override val probePort: Int = 0) : Ingress
}

/**
 * Builds the final Xray JSON.
 *
 * A provider config (JSON subscription) is kept as-is — its routing, DNS and balancers are tuned by
 * the provider — and only the ingress and the user's switches are applied on top. A link-based
 * server is wrapped into our own template.
 */
object XrayConfigBuilder {

    const val PROXY = "proxy"
    private const val PROBE_IN = "probe-in"
    /** Outbounds that reach a remote server; freedom/blackhole/dns ones can't be measured. */
    private val PING_PROTOCOLS = setOf("vless", "vmess", "trojan", "shadowsocks", "hysteria", "socks", "http", "wireguard")
    const val DIRECT = "direct"
    const val BLOCK = "block"
    const val DNS_OUT = "dns-out"

    /**
     * Ghostly's server domains with fixed addresses (see [dns]). Empty on purpose: the subscription pins
     * them itself (Xray `dns.hosts`, mihomo `hosts`) and those win over these, while an address baked into
     * the app goes stale with the next IP change (de.* kept pointing at a retired German server).
     */
    val OWN_HOSTS: Map<String, String> = emptyMap()
    private const val FRAGMENT = "fragment"

    /** [errorLog]: a file for the core's log (Android, where the core has no stdout to read). */
    fun build(server: Server, settings: AppSettings, ingress: Ingress, errorLog: String? = null): JsonObject {
        val base = server.config ?: template(server, settings)
        val cfg = base.toMutableMap()
        cfg.remove("remarks")
        cfg.remove("meta")

        cfg["log"] = buildJsonObject {
            put("loglevel", settings.logLevel)
            if (errorLog != null) { put("error", errorLog); put("access", "none") }
        }
        val extras = extraProxies(settings, ingress)
        cfg["inbounds"] = JsonArray(inbounds(ingress, settings) + extras.map { extraInbound(it, settings) })

        var outbounds = (cfg["outbounds"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.map { stripMeta(it) }
        outbounds = ensureService(outbounds)
        outbounds = outbounds + extras.flatMap { x ->
            listOfNotNull(JsonObject(stripMeta(x.outbound!!) + ("tag" to JsonPrimitive(extraTag(x)))),
                x.split?.let { ExtraSocksRoutes.companionOutbound(it, extraTag(x)) })
        }
        outbounds = applyMux(outbounds, settings)
        outbounds = applyFragment(outbounds, settings)
        outbounds = applyFastOpen(outbounds, settings)
        val providerRouting = cfg["routing"] as? JsonObject
        val forced = if (settings.proxyDomains.isNotEmpty() ||
            (settings.splitMode == SplitMode.ONLY_SELECTED && desktopProcesses(settings).isNotEmpty())) {
            forcedTunnelTargets(providerRouting, outbounds, PING_PROTOCOLS)
        } else null
        forced?.extraBlock?.let { outbounds = outbounds + it }
        cfg["outbounds"] = JsonArray(outbounds)

        val routes = routing(providerRouting, settings, fromProvider = server.config != null, extras = extras, forced = forced)
        val probeRoute = if (ingress.probePort > 0) probeRule(server, routes, outbounds) else null
        if (probeRoute != null) {
            val probeInbound = pingInbound(ingress.probePort, PROBE_IN)
            cfg["inbounds"] = JsonArray((cfg["inbounds"] as JsonArray) + probeInbound)
            cfg["routing"] = JsonObject(routes + ("rules" to JsonArray(listOf(probeRoute) + (routes["rules"] as JsonArray))))
        } else {
            cfg["routing"] = routes
        }
        cfg["dns"] = dns(cfg["dns"] as? JsonObject, settings)

        cfg["stats"] = JsonObject(emptyMap())
        val policy = (cfg["policy"] as? JsonObject).orEmpty()
        val system = (policy["system"] as? JsonObject).orEmpty()
        cfg["policy"] = JsonObject(policy + ("system" to JsonObject(system + mapOf(
            "statsOutboundUplink" to JsonPrimitive(true), "statsOutboundDownlink" to JsonPrimitive(true),
        ))))
        return JsonObject(cfg)
    }

    /**
     * Config for measuring one server's latency: the proxy outbound first (the core dials through the
     * first outbound when there is no routing), plus whatever it chains through (dialerProxy).
     */
    fun buildPing(server: Server): JsonObject? {
        if (isBalanced(server)) return null
        val outbounds: List<JsonObject> = when {
            server.outbound != null -> listOf(server.outbound)
            server.config != null -> {
                val all = (server.config["outbounds"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                val main = pingOutbound(all) ?: return null
                listOf(main) + all.filter { it !== main }
            }
            else -> return null
        }
        // A provider may dial a name that only exists in its config's dns.hosts (Ghostly's second door:
        // "de.invalid" -> the node and the RU entry, raced by happyEyeballs). Without those hosts the ping
        // can't resolve it and a working server shows «нет».
        val hosts = ((server.config?.get("dns") as? JsonObject)?.get("hosts") as? JsonObject)?.takeIf { it.isNotEmpty() }
        return buildJsonObject {
            putJsonObject("log") { put("loglevel", "none") }
            if (hosts != null) putJsonObject("dns") { put("hosts", hosts) }
            put("outbounds", JsonArray(outbounds.map { stripMeta(it) }))
        }
    }

    /** Separate from buildPing: a group must never be treated like one batchable outbound. */
    fun buildAutoPreview(server: Server): AutoPreview? {
        if (!server.isAuto || !server.canPing) return null
        return autoPreview(server.config ?: return null, PING_PROTOCOLS, PROBE_IN)
    }

    private fun isBalanced(server: Server): Boolean = server.isAuto ||
        ((server.config?.get("routing") as? JsonObject)?.get("balancers") as? JsonArray)?.isNotEmpty() == true

    private fun pingOutbound(outbounds: List<JsonObject>): JsonObject? {
        val proxies = outbounds.filter { it["protocol"]?.jsonPrimitive?.contentOrNull in PING_PROTOCOLS }
        return proxies.firstOrNull { tag(it) == PROXY } ?: proxies.singleOrNull()
    }

    /** Only the builder-generated, route-pinned listener counts. Allocating a free port is not a probe. */
    fun installedProbePort(config: JsonObject): Int? =
        (config["inbounds"] as? JsonArray)?.mapNotNull { it as? JsonObject }
            ?.singleOrNull { tag(it) == PROBE_IN }?.get("port")?.jsonPrimitive?.content?.toIntOrNull()

    private fun probeRule(server: Server, routes: JsonObject, outbounds: List<JsonObject>): JsonObject? {
        val routingKey: String
        val target: String
        if (isBalanced(server)) {
            routingKey = "balancerTag"
            val original = server.config?.get("routing") as? JsonObject
            val rules = (original?.get("rules") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            if (original?.keys?.any { it.equals("script", true) } == true) return null
            // Same first general TCP rule as disconnected Auto preview; a later UDP/compatibility
            // hint is not the selected group. Never turn a group result into per-member coverage.
            target = firstGeneralNetworkRule(rules, "tcp")?.get(routingKey)?.jsonPrimitive?.contentOrNull ?: return null
            val balancers = (routes["balancers"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            val balancer = balancers.singleOrNull { tag(it) == target } ?: return null
            val selectors = (balancer["selector"] as? JsonArray)?.map {
                (it as? JsonPrimitive)?.takeIf { p -> p.isString && p.content.isNotBlank() }?.content ?: return null
            } ?: return null
            val members = outbounds.filter { outbound ->
                val name = tag(outbound) ?: return@filter false
                selectors.any { name.startsWith(it) }
            }
            if (members.isEmpty() || members.any { it["protocol"]?.jsonPrimitive?.contentOrNull !in PING_PROTOCOLS }) return null
            val fallback = if ("fallbackTag" in balancer) {
                val name = (balancer["fallbackTag"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
                outbounds.singleOrNull { tag(it) == name } ?: return null
            } else outbounds.firstOrNull() ?: return null
            // Re-entered loopbacks may be intercepted by ordinary split/direct rules. Without a
            // proven private fallback chain, report unavailable. A terminal blackhole fails closed.
            val fp = fallback["protocol"]?.jsonPrimitive?.contentOrNull
            if (fp != "blackhole" && fp !in PING_PROTOCOLS) return null
        } else {
            routingKey = "outboundTag"
            target = pingOutbound(outbounds.filterNot { tag(it)?.startsWith("xp-") == true })?.let(::tag) ?: return null
        }
        return buildJsonObject {
            put("type", "field")
            putJsonArray("inboundTag") { add(JsonPrimitive(PROBE_IN)) }
            put(routingKey, target)
        }
    }

    // ------------------------------------------------------------------ template for share links

    private fun template(server: Server, settings: AppSettings): JsonObject = buildJsonObject {
        putJsonArray("outbounds") {
            add(server.outbound ?: error("server without outbound"))
            add(buildJsonObject { put("tag", DIRECT); put("protocol", "freedom") })
            add(buildJsonObject { put("tag", BLOCK); put("protocol", "blackhole") })
            add(buildJsonObject { put("tag", DNS_OUT); put("protocol", "dns") })
        }
        putJsonObject("routing") {
            put("domainStrategy", "IPIfNonMatch")
            putJsonArray("rules") {
                add(rule(port = "53", outbound = DNS_OUT))
                add(rule(ip = listOf("geoip:private"), outbound = DIRECT))
                if (settings.routingMode == RoutingMode.SMART) {
                    add(rule(domain = listOf("geosite:category-ru", "domain:ru", "domain:xn--p1ai", "domain:su"), outbound = DIRECT))
                    add(rule(ip = listOf("geoip:ru"), outbound = DIRECT))
                }
                add(buildJsonObject { put("type", "field"); put("network", "tcp,udp"); put("outboundTag", PROXY) })
            }
        }
    }

    // ------------------------------------------------------------------ pieces

    private fun inbounds(ingress: Ingress, settings: AppSettings): List<JsonElement> = buildJsonArray {
        val sniffing = buildJsonObject {
            put("enabled", settings.sniffing)
            putJsonArray("destOverride") { listOf("http", "tls", "quic").forEach { add(JsonPrimitive(it)) } }
            // Sniffed domains are used for routing only; the connection still goes to the real IP.
            put("routeOnly", true)
        }
        fun socks(tag: String, listen: String, port: Int, user: String?, pass: String?) = buildJsonObject {
            put("tag", tag)
            put("protocol", "socks")
            put("listen", listen)
            put("port", port)
            putJsonObject("settings") {
                put("udp", true)
                if (user != null && pass != null) {
                    put("auth", "password")
                    putJsonArray("accounts") { add(buildJsonObject { put("user", user); put("pass", pass) }) }
                } else put("auth", "noauth")
            }
            put("sniffing", sniffing)
        }
        fun http(tag: String, listen: String, port: Int, user: String?, pass: String?) = buildJsonObject {
            put("tag", tag)
            put("protocol", "http")
            put("listen", listen)
            put("port", port)
            if (user != null && pass != null) putJsonObject("settings") {
                putJsonArray("accounts") { add(buildJsonObject { put("user", user); put("pass", pass) }) }
            }
            put("sniffing", sniffing)
        }
        when (ingress) {
            is Ingress.TunFd -> add(buildJsonObject {
                put("tag", "tun-in")
                put("port", 0)
                put("protocol", "tun")
                putJsonObject("settings") {
                    put("name", "xray0")
                    put("mtu", ingress.mtu)
                }
                put("sniffing", sniffing)
            })
            is Ingress.TunSystem -> add(buildJsonObject {
                put("tag", "tun-in")
                put("port", 0)
                put("protocol", "tun")
                putJsonObject("settings") {
                    put("name", ingress.name)
                    put("mtu", ingress.mtu)
                    putJsonArray("gateway") { add(JsonPrimitive("172.19.0.1/30")); if (settings.ipv6) add(JsonPrimitive("fdfe:dcba:9876::1/126")) }
                    putJsonArray("dns") { add(JsonPrimitive("172.19.0.2")) }
                    putJsonArray("autoSystemRoutingTable") {
                        add(JsonPrimitive("0.0.0.0/0"))
                        if (settings.ipv6) add(JsonPrimitive("::/0"))
                    }
                }
                put("sniffing", sniffing)
            })
            is Ingress.Proxy -> if (ingress.osHttpPort > 0) add(http("os-http-in", "127.0.0.1", ingress.osHttpPort, null, null))
        }
        ingress.proxy?.let { p ->
            add(socks("socks-in", p.listen, p.socksPort, p.user, p.pass))
            add(http("http-in", p.listen, p.httpPort, p.user, p.pass))
        }
        if (ingress.appPort > 0) add(socks("app-in", "127.0.0.1", ingress.appPort, LoopbackAuth.user, LoopbackAuth.pass))
    }

    // ------------------------------------------------------------------ additional proxies

    private fun extraTag(x: ExtraProxy) = "xp-" + x.id

    /**
     * The additional proxies that can come up with this tunnel: switched on, with a server, on a port
     * nothing else in the config listens on (the core refuses to start on a duplicate port).
     */
    fun extraProxies(settings: AppSettings, ingress: Ingress): List<ExtraProxy> {
        val taken = buildSet {
            ingress.proxy?.let { add(it.socksPort); add(it.httpPort) }
            if (ingress.appPort > 0) add(ingress.appPort)
            if (ingress.probePort > 0) add(ingress.probePort)
            if (ingress is Ingress.Proxy && ingress.osHttpPort > 0) add(ingress.osHttpPort)
        }.toMutableSet()
        return settings.extraProxies.filter { it.mode == ExtraProxyMode.MANUAL && it.ready && taken.add(it.port) }
    }

    private fun extraInbound(x: ExtraProxy, settings: AppSettings): JsonObject = buildJsonObject {
        val account = x.takeIf { it.auth && it.user.isNotBlank() && it.pass.isNotBlank() }
        put("tag", extraTag(x))
        if (x.split != null && settings.sniffing) putJsonObject("sniffing") {
            put("enabled",true)
            put("routeOnly",true)
            putJsonArray("destOverride") { listOf("http","tls","quic").forEach { add(JsonPrimitive(it)) } }
        }
        put("protocol", if (x.type == ExtraProxyType.SOCKS) "socks" else "http")
        put("listen", if (settings.allowLan) "0.0.0.0" else "127.0.0.1")
        put("port", x.port)
        putJsonObject("settings") {
            if (x.type == ExtraProxyType.SOCKS) {
                put("udp", true)
                put("auth", if (account != null) "password" else "noauth")
            }
            if (account != null) putJsonArray("accounts") { add(buildJsonObject { put("user", account.user); put("pass", account.pass) }) }
        }
    }

    /**
     * The outbound that reaches [server] itself, for an additional proxy: a link server's own, or the
     * main proxy of a provider config. Null for a balancer («Авто») — there is no single server in it.
     */
    fun proxyOutbound(server: Server): JsonObject? {
        if (server.isAuto) return null
        server.outbound?.let { return stripMeta(it) }
        val all = (server.config?.get("outbounds") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val main = all.firstOrNull { tag(it) == PROXY } ?: all.firstOrNull { it["protocol"]?.jsonPrimitive?.contentOrNull in PING_PROTOCOLS }
        return main?.let(::stripMeta)
    }

    /** Loopback SOCKS inbound of a throwaway ping core, behind [LoopbackAuth] like `app-in`. */
    fun pingInbound(port: Int, tag: String? = null): JsonObject = buildJsonObject {
        if (tag != null) put("tag", tag)
        put("listen", "127.0.0.1")
        put("port", port)
        put("protocol", "socks")
        putJsonObject("settings") {
            put("udp", false)
            put("auth", "password")
            putJsonArray("accounts") { add(buildJsonObject { put("user", LoopbackAuth.user); put("pass", LoopbackAuth.pass) }) }
        }
    }

    /** The user's local proxy from settings (auth applied when enabled). */
    fun localProxy(settings: AppSettings): LocalProxy = LocalProxy(
        socksPort = settings.socksPort,
        httpPort = settings.httpPort,
        listen = if (settings.allowLan) "0.0.0.0" else "127.0.0.1",
        user = settings.proxyUser.takeIf { settings.proxyAuth && it.isNotBlank() },
        pass = settings.proxyPass.takeIf { settings.proxyAuth && settings.proxyUser.isNotBlank() },
    )

    /** Make sure direct/block/dns-out exist, whatever the provider sent. */
    private fun ensureService(outbounds: List<JsonObject>): List<JsonObject> {
        val tags = outbounds.map { tag(it) }.toSet()
        val extra = buildList {
            if (DIRECT !in tags) add(buildJsonObject { put("tag", DIRECT); put("protocol", "freedom") })
            if (BLOCK !in tags) add(buildJsonObject { put("tag", BLOCK); put("protocol", "blackhole") })
            if (DNS_OUT !in tags) add(buildJsonObject { put("tag", DNS_OUT); put("protocol", "dns") })
        }
        return outbounds + extra
    }

    private fun applyMux(outbounds: List<JsonObject>, settings: AppSettings): List<JsonObject> {
        if (!settings.mux) return outbounds
        return outbounds.map { ob ->
            val protocol = ob["protocol"]?.jsonPrimitive?.contentOrNull
            val net = (ob["streamSettings"] as? JsonObject)?.get("network")?.jsonPrimitive?.contentOrNull ?: "tcp"
            val hasFlow = ob.toString().contains("\"flow\":\"xtls")
            val muxable = protocol in setOf("vless", "vmess", "trojan", "shadowsocks") &&
                net !in setOf("xhttp", "splithttp", "hysteria") && !hasFlow && "mux" !in ob
            if (!muxable) ob
            else JsonObject(ob + ("mux" to buildJsonObject { put("enabled", true); put("concurrency", 8); put("xudpConcurrency", 16) }))
        }
    }

    private fun applyFastOpen(outbounds: List<JsonObject>, settings: AppSettings): List<JsonObject> {
        if (!settings.tcpFastOpen) return outbounds
        return outbounds.map { ob ->
            val protocol = ob["protocol"]?.jsonPrimitive?.contentOrNull
            val stream = ob["streamSettings"] as? JsonObject
            val net = stream?.get("network")?.jsonPrimitive?.contentOrNull
            if (protocol !in setOf("vless", "vmess", "trojan", "shadowsocks") || net in setOf("hysteria", "kcp", "quic")) return@map ob
            val sockopt = (stream?.get("sockopt") as? JsonObject).orEmpty()
            if ("tcpFastOpen" in sockopt) return@map ob
            val newStream = JsonObject(stream.orEmpty() + ("sockopt" to JsonObject(sockopt + ("tcpFastOpen" to JsonPrimitive(true)))))
            JsonObject(ob + ("streamSettings" to newStream))
        }
    }

    /** TLS ClientHello fragmentation against DPI: TLS proxies dial through a fragmenting freedom. */
    private fun applyFragment(outbounds: List<JsonObject>, settings: AppSettings): List<JsonObject> {
        if (!settings.fragment) return outbounds
        var used = false
        val mapped = outbounds.map { ob ->
            val stream = ob["streamSettings"] as? JsonObject ?: return@map ob
            val sec = stream["security"]?.jsonPrimitive?.contentOrNull
            val net = stream["network"]?.jsonPrimitive?.contentOrNull
            val sockopt = stream["sockopt"] as? JsonObject
            if (sec != "tls" || net == "hysteria" || sockopt?.get("dialerProxy") != null) return@map ob
            used = true
            val newSockopt = JsonObject(sockopt.orEmpty() + ("dialerProxy" to JsonPrimitive(FRAGMENT)))
            JsonObject(ob + ("streamSettings" to JsonObject(stream + ("sockopt" to newSockopt))))
        }
        if (!used) return outbounds
        return mapped + buildJsonObject {
            put("tag", FRAGMENT)
            put("protocol", "freedom")
            putJsonObject("settings") {
                putJsonObject("fragment") {
                    put("packets", "tlshello")
                    put("length", "100-200")
                    put("interval", "10-20")
                }
            }
        }
    }

    private fun desktopProcesses(settings: AppSettings) = settings.splitApps.mapNotNull { app ->
        when {
            app in settings.customAppPaths -> app.replace('\\', '/')
            app.endsWith(".exe", ignoreCase = true) || !app.contains(".") -> app
            else -> null
        }
    }

    private fun routing(original: JsonObject?, settings: AppSettings, fromProvider: Boolean, extras: List<ExtraProxy>, forced: ForcedTunnelTargets?): JsonObject {
        val src = original ?: buildJsonObject { }
        var rules = (src["rules"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

        if (settings.routingMode == RoutingMode.GLOBAL && fromProvider) {
            // Drop provider "direct" shortcuts except LAN/DNS, everything else goes through the tunnel.
            rules = rules.filter { r ->
                val out = r["outboundTag"]?.jsonPrimitive?.contentOrNull
                out != DIRECT || r.toString().contains("geoip:private")
            }
        }

        val userRules = buildList {
            fun force(key: String, values: List<String>) {
                val fields = mapOf("type" to JsonPrimitive("field"), key to JsonArray(values.map(::JsonPrimitive)))
                checkNotNull(forced).targets.forEach { target -> add(JsonObject(fields + target)) }
            }
            val procApps = desktopProcesses(settings)
            if (procApps.isNotEmpty()) {
                when (settings.splitMode) {
                    SplitMode.ONLY_SELECTED -> {
                        force("process", procApps)
                        add(buildJsonObject { put("type", "field"); put("network", "tcp,udp"); put("outboundTag", DIRECT) })
                    }
                    SplitMode.BYPASS_SELECTED -> {
                        add(buildJsonObject {
                            put("type", "field")
                            putJsonArray("process") { procApps.forEach { add(JsonPrimitive(it)) } }
                            put("outboundTag", DIRECT)
                        })
                    }
                    SplitMode.OFF -> {}
                }
            }
            if (settings.blockDomains.isNotEmpty()) add(rule(domain = settings.blockDomains.map(::domainRule), outbound = BLOCK))
            if (settings.blockAds) add(rule(domain = listOf("geosite:category-ads-all"), outbound = BLOCK))
            if (settings.blockQuic) add(buildJsonObject {
                put("type", "field"); put("network", "udp"); put("port", "443"); put("outboundTag", BLOCK)
            })
            if (settings.directDomains.isNotEmpty()) add(rule(domain = settings.directDomains.map(::domainRule), outbound = DIRECT))
            if (settings.proxyDomains.isNotEmpty()) {
                force("domain", settings.proxyDomains.map(::domainRule))
            }
        }
        // DNS hijack must stay first so port-53 packets never reach other rules.
        val (dnsRules, rest) = rules.partition { it["port"]?.jsonPrimitive?.contentOrNull == "53" }
        val out = src.toMutableMap()
        if (out["domainStrategy"] == null) out["domainStrategy"] = JsonPrimitive("IPIfNonMatch")
        // Keep each port's provider rules before its own catch-all.
        val extraRules = extras.flatMap { x ->
            ExtraSocksRoutes.scoped(x.split, extraTag(x), extraTag(x), BLOCK) + buildJsonObject {
                put("type", "field")
                putJsonArray("inboundTag") { add(JsonPrimitive(extraTag(x))) }
                put("outboundTag", extraTag(x))
            }
        }
        out["rules"] = JsonArray(extraRules + dnsRules + userRules + rest)
        return JsonObject(out)
    }

    /**
     * DNS: queries of the device are hijacked into the core (port 53 -> dns-out) and answered by these servers.
     * The remote one is reached through the tunnel (routing sends its IP into the proxy), so the TSPU can't
     * swap its answers; Russian domains may go to the "direct" one (+local = sent straight out).
     * A provider's JSON keeps its own DNS while the user hasn't changed any DNS option.
     */
    private fun dns(original: JsonObject?, settings: AppSettings): JsonObject {
        val src = original?.toMutableMap() ?: mutableMapOf()
        val keepProvider = original != null && settings.dnsDefaults && src["servers"] != null
        if (!keepProvider) {
            val remote = when (settings.dns) {
                DnsPreset.PROVIDER -> null
                DnsPreset.CUSTOM -> settings.customDns.trim().takeIf { it.isNotEmpty() }
                else -> settings.dns.address
            } ?: "https://1.1.1.1/dns-query"
            // The provider's own split entries (objects with "domains") stay, e.g. special resolvers for some sites.
            val providerSplit = (src["servers"] as? JsonArray).orEmpty().filter { it is JsonObject && "domains" in it }
            val servers = buildList {
                val direct = settings.directDnsAddress()
                if (settings.routingMode == RoutingMode.SMART && settings.dnsSplitRu && direct != null) add(buildJsonObject {
                    put("address", direct)
                    putJsonArray("domains") {
                        listOf("geosite:category-ru", "domain:ru", "domain:xn--p1ai", "domain:su").forEach { add(JsonPrimitive(it)) }
                    }
                    put("skipFallback", true)
                })
                addAll(providerSplit)
                add(JsonPrimitive(remote))
                // DoH, not plain :53 — a plain lookup by the core itself matches the port-53 hijack
                // rule and goes out through dns-out past the tunnel.
                add(JsonPrimitive("https://8.8.8.8/dns-query"))
            }
            src["servers"] = JsonArray(servers)
        }
        src["queryStrategy"] = JsonPrimitive(settings.dnsStrategy.xray ?: if (settings.ipv6) "UseIP" else "UseIPv4")
        if (!settings.dnsCache) src["disableCache"] = JsonPrimitive(true)
        // Static answers: the user's lines, then Ghostly's own servers (a spoofed or blocked DNS answer
        // must not stop the connect). Provider hosts win over ours, the user's win over everything.
        val hosts = (src["hosts"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
        OWN_HOSTS.forEach { (host, ip) -> if (host !in hosts) hosts[host] = JsonPrimitive(ip) }
        settings.hostsMap().forEach { (host, ip) -> hosts[host] = JsonPrimitive(ip) }
        src["hosts"] = JsonObject(hosts)
        return JsonObject(src)
    }

    // ------------------------------------------------------------------ helpers

    private fun rule(domain: List<String>? = null, ip: List<String>? = null, port: String? = null, outbound: String): JsonObject =
        buildJsonObject {
            put("type", "field")
            domain?.let { d -> putJsonArray("domain") { d.forEach { add(JsonPrimitive(it)) } } }
            ip?.let { i -> putJsonArray("ip") { i.forEach { add(JsonPrimitive(it)) } } }
            port?.let { put("port", it) }
            put("outboundTag", outbound)
        }

    /** "youtube.com" → "domain:youtube.com"; prefixed entries (geosite:, full:, regexp:) pass through. */
    private fun domainRule(entry: String): String {
        val e = entry.trim()
        return if (':' in e) e else "domain:$e"
    }

    private fun tag(ob: JsonObject) = ob["tag"]?.jsonPrimitive?.contentOrNull

    private fun stripMeta(ob: JsonObject): JsonObject = if ("meta" in ob) JsonObject(ob - "meta") else ob

    private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()
}
