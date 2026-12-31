package app.ghostly.core.xray

import app.ghostly.core.connectionKind
import app.ghostly.core.exitCountryFlag
import app.ghostly.core.model.ExtraProxy
import app.ghostly.core.model.Server
import app.ghostly.core.model.ProviderSplit
import kotlinx.serialization.json.*

/** Ephemeral runtime values; in particular this class must not produce a credential-bearing toString. */
class ExtraSocksRoute(val server: Server, val outbound: JsonObject, val tag: String, val user: String, val password: String)

object ExtraSocksRoutes {
    private val protocols = setOf("vless", "vmess", "trojan", "shadowsocks", "hysteria", "socks", "http")
    private fun JsonObject?.str(key: String) = (this?.get(key) as? JsonPrimitive)?.contentOrNull
    private fun refersOutside(e: JsonElement): Boolean = when (e) {
        is JsonObject -> e.any { (k, v) -> k in setOf("proxySettings", "dialerProxy", "outboundTag", "balancerTag", "detour") || refersOutside(v) }
        is JsonArray -> e.any(::refersOutside)
        else -> false
    }

    private const val DE = "de-traffic"
    private val matches = setOf("network", "port", "ip", "domain", "process", "protocol")

    fun split(server: Server): ProviderSplit? {
        val cfg = server.config ?: return null
        if (server.isAuto || server.outbound != null) return null
        val obs = (cfg["outbounds"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: return null
        val target = obs.singleOrNull { it.str("tag") == DE } ?: return null
        if (target.str("protocol") !in setOf("vless","hysteria") || refersOutside(target)) return null
        val rules = (cfg["routing"] as? JsonObject)?.get("rules") as? JsonArray ?: return null
        val selected = rules.mapNotNull { it as? JsonObject }.filter { r ->
            r.str("outboundTag") in setOf(DE, "block") && r.str("type") == "field" &&
                r.keys.any { it in matches } && r.keys.all { it in matches || it == "type" || it == "outboundTag" }
        }
        if (selected.none { it.str("outboundTag") == DE }) return null
        return ProviderSplit(JsonObject(target - "meta"), selected)
    }

    fun companionOutbound(split: ProviderSplit, tag: String) =
        JsonObject(split.outbound + ("tag" to JsonPrimitive("$tag-de")))

    fun scoped(split: ProviderSplit?, tag: String, inbound: String, deny: String, user: String? = null) =
        split?.rules.orEmpty().map { r ->
            buildJsonObject {
                r.forEach { (k,v) -> put(k,v) }
                putJsonArray("inboundTag") { add(inbound) }
                if (user != null) putJsonArray("user") { add(user) }
                put("outboundTag", if (r.str("outboundTag") == DE) "$tag-de" else deny)
            }
        }

    /** Do not flatten chains, change DNS pins, or inherit another profile's choice of outbound. */
    fun project(x: ExtraProxy, s: Server, active: JsonObject): JsonObject? {
        if (s.isAuto || s.mihomo != null || x.autoKind == null || x.autoCountry == null ||
            s.exitCountryFlag() != x.autoCountry || s.connectionKind() != x.autoKind) return null
        val cfg = s.config
        val routing = cfg?.get("routing") as? JsonObject
        if (cfg?.containsKey("reverse") == true || (routing?.get("balancers") as? JsonArray)?.isNotEmpty() == true) return null
        val all = cfg?.get("outbounds") as? JsonArray
        val remote = all?.mapNotNull { it as? JsonObject }?.filter { it.str("protocol") !in setOf("freedom","dns","blackhole") }
        val split = split(s)
        val primary = remote?.filterNot { split != null && it.str("tag") == DE }
        if (all != null && (primary?.size != 1 || primary.single().str("protocol") !in protocols)) return null
        val ob = XrayConfigBuilder.proxyOutbound(s) ?: return null
        if (ob.str("protocol") !in protocols || refersOutside(ob) || cfg?.containsKey("transport") == true) return null
        val dns = cfg?.get("dns") as? JsonObject
        val activeDns = active["dns"] as? JsonObject
        if (dns != null && dns.any { (k,v) -> k != "hosts" && activeDns?.get(k) != v }) return null
        val pins = dns?.get("hosts") as? JsonObject
        val activePins = activeDns?.get("hosts") as? JsonObject
        if (pins != null && pins.any { (k,v) -> activePins?.get(k) != v }) return null
        val names = ServerAddressPin.names(buildJsonObject { put("outbounds", JsonArray(listOfNotNull(ob,split?.outbound))) })
        if (names.isNotEmpty()) {
            val lowerNames = names.map { it.lowercase().trimEnd('.') }.toSet()
            // Active-only aliases must not silently redirect another provider's candidate. For
            // wildcard selectors, don't guess Xray matching precedence: require the identical mapping.
            if (activePins.orEmpty().any { (key,value) ->
                    val n = key.lowercase().removePrefix("full:").trimEnd('.')
                    (n in lowerNames || ':' in n || '*' in n) && pins?.get(key) != value
                }) return null
            if (names.any { n -> n.endsWith(".invalid", true) && pins?.keys?.none { it.removePrefix("full:").equals(n,true) } != false }) return null
            // Alias -> alias can inherit a different subsequent answer in the active config.
            if (pins.orEmpty().any { (_,value) ->
                    val values = (value as? JsonArray)?.toList() ?: listOf(value)
                    values.any { v -> (v as? JsonPrimitive)?.content?.let(ServerAddressPin::isDomain) != false }
                }) return null
        }
        return ob
    }

    /** Called before the ordinary hostname-pinning pass; never mutate the original routing table. */
    fun install(base: JsonObject, port: Int, prefix: String, routes: List<ExtraSocksRoute>): JsonObject? {
        if (routes.isEmpty()) return base
        val ins = base["inbounds"] as? JsonArray ?: return null
        val obs = base["outbounds"] as? JsonArray ?: return null
        val rt = base["routing"] as? JsonObject ?: return null
        val oldRules = rt["rules"] as? JsonArray ?: return null
        val ib = prefix + "-in"
        val deny = prefix + "-deny"
        val splits = routes.associate { it.tag to split(it.server) }
        val newTags = routes.map { it.tag } + splits.filterValues { it != null }.keys.map { "$it-de" } + listOf(ib, deny)
        if (newTags.distinct().size != newTags.size || routes.distinctBy { it.user }.size != routes.size) return null
        val existing = (ins + obs).mapNotNull { (it as? JsonObject).str("tag") }.toSet()
        if (newTags.any { it in existing }) return null
        // Never introduce new members into a provider's existing balancer or observatory selector.
        val selectors = ((rt["balancers"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.get("selector") as? JsonArray } +
            listOfNotNull((base["observatory"] as? JsonObject)?.get("subjectSelector") as? JsonArray,
                (base["burstObservatory"] as? JsonObject)?.get("subjectSelector") as? JsonArray)).flatten()
        if (selectors.any { p -> (p as? JsonPrimitive)?.content?.let { k -> newTags.any { it.startsWith(k) } } != false }) return null
        val inbound = buildJsonObject {
            put("tag",ib); put("listen","127.0.0.1"); put("port",port); put("protocol","socks")
            putJsonObject("settings") {
                put("udp",true); put("ip","127.0.0.1"); put("auth","password")
                put("accounts", JsonArray(routes.map { r -> buildJsonObject { put("user",r.user); put("pass",r.password) } }))
            }
        }
        fun rule(target: String, user: String? = null) = buildJsonObject {
            put("type","field"); putJsonArray("inboundTag") { add(ib) }
            if (user != null) putJsonArray("user") { add(user) }
            put("outboundTag",target)
        }
        val safeRules = routes.flatMap { scoped(splits[it.tag], it.tag, ib, deny, it.user) + rule(it.tag,it.user) } + rule(deny)
        val out = routes.flatMap { route ->
            listOfNotNull(JsonObject(route.outbound + ("tag" to JsonPrimitive(route.tag))),
                splits[route.tag]?.let { companionOutbound(it,route.tag) })
        } +
            buildJsonObject { put("tag", deny); put("protocol","blackhole") }
        return JsonObject(base + mapOf("inbounds" to JsonArray(ins + inbound), "outbounds" to JsonArray(obs + out),
            "routing" to JsonObject(rt + ("rules" to JsonArray(safeRules + oldRules)))))
    }
}
