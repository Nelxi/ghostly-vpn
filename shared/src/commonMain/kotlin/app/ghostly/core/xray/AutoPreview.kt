package app.ghostly.core.xray

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** A short-lived, in-memory Xray delay test. Never log the config or use it for the user's tunnel. */
class AutoPreview internal constructor(val config: JsonObject, val warmupMs: Long, val inboundTag: String)

private fun JsonElement?.text() = (this as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
private fun JsonElement?.strings(): List<String>? = (this as? JsonArray)?.map { it.text() ?: return null }
private fun JsonElement?.objects(): List<JsonObject>? = (this as? JsonArray)?.map { it as? JsonObject ?: return null }
private fun List<JsonObject>.indexedByTag(): Map<String, JsonObject>? {
    val index = associateBy { it["tag"].text() ?: return null }
    return index.takeIf { it.size == size }
}

private val routeKeys = setOf("type", "network", "ruleTag", "balancerTag", "outboundTag")
private fun JsonObject.catchesTcp(): Boolean =
    "network" !in this || this["network"].text()?.split(',')?.any { it.trim() == "tcp" } == true

// Never turn a provider's custom URL into a background request from every member of the group.
private val checks = setOf(
    "http://cp.cloudflare.com/generate_204", "https://cp.cloudflare.com/generate_204",
    "https://www.gstatic.com/generate_204", "https://connectivitycheck.gstatic.com/generate_204",
    "https://ghostlyvpn.com/route-check/v1",
)
private val duration = Regex("""([0-9]{1,4})(ms|s)""")
private val interval = Regex("""[1-9][0-9]{0,3}[smh]""")

private fun warmup(ping: JsonObject): Long? {
    if (ping.keys.any { it !in setOf("destination", "httpMethod", "timeout", "sampling", "interval") }) return null
    if ("destination" in ping && ping["destination"].text() !in checks) return null
    if ("httpMethod" in ping && ping["httpMethod"].text() !in setOf("HEAD", "GET")) return null
    if ("interval" in ping && !interval.matches(ping["interval"].text() ?: return null)) return null
    if ("sampling" in ping && (ping["sampling"] as? JsonPrimitive)?.intOrNull !in 1..10) return null
    val timeout = if ("timeout" in ping) {
        val (n, unit) = duration.matchEntire(ping["timeout"].text() ?: return null)?.destructured ?: return null
        n.toLong() * if (unit == "s") 1_000 else 1
    } else 5_000L
    // Burst starts one parallel round immediately. Before the round completes a perfectly healthy
    // primary can appear dead and Xray can send the first connection through the last fallback.
    return timeout.takeIf { it in 1..5_000L }?.plus(350L)
}

private val unsupported = setOf("dialerproxy", "proxysettings", "script", "webhook", "reverse", "proxyprotocol")
private fun JsonElement.standalone(depth: Int = 0): Boolean = depth < 24 && when (this) {
    is JsonObject -> {
        // Xray's JSON decoder also accepts case-insensitive field names. Never validate one
        // spelling and then let a second spelling override the protocol or fallback in the core.
        val seen = mutableSetOf<String>()
        all { (key, value) ->
            val field = key.lowercase()
            seen.add(field) && field !in unsupported && value.standalone(depth + 1)
        }
    }
    is JsonArray -> all { it.standalone(depth + 1) }
    else -> true
}

/**
 * Project only the general Auto path into a private probe. Xray, not the UI, applies the subscription's
 * leastLoad costs, RTT cutoffs, prefix selectors and ordered loopback tiers. A special media rule or a
 * later compatibility hint for an already running core must not become the main balancer.
 */
internal fun autoPreview(base: JsonObject, protocols: Set<String>, probe: String): AutoPreview? {
    val routing = base["routing"] as? JsonObject ?: return null
    if (routing.keys.any { it.equals("script", ignoreCase = true) } || "observatory" in base) return null
    val rules = routing["rules"].objects() ?: return null
    val groups = routing["balancers"].objects()?.indexedByTag() ?: return null
    val all = base["outbounds"].objects()?.indexedByTag() ?: return null
    val burst = base["burstObservatory"] as? JsonObject ?: return null
    val ping = burst["pingConfig"] as? JsonObject ?: return null
    val wait = warmup(ping) ?: return null
    val observed = burst["subjectSelector"].strings() ?: return null
    if (all.size !in 1..128 || groups.size !in 1..32 || rules.size > 256 || observed.size !in 1..128) return null

    val main = rules.firstOrNull { rule -> rule.keys.all { it in routeKeys } && rule.catchesTcp() } ?: return null
    val outbounds = linkedSetOf<String>()
    val balancers = linkedMapOf<String, JsonObject>()
    val routes = linkedMapOf<String, String>()
    var inbound = probe
    var next = main
    while (true) {
        val target = next["balancerTag"].text() ?: return null
        if ("outboundTag" in next || inbound in routes || target in balancers) return null
        val group = groups[target] ?: return null
        val strategy = group["strategy"] as? JsonObject ?: return null
        if (strategy["type"].text() !in setOf("leastLoad", "leastPing") || !group.standalone()) return null
        val selectors = group["selector"].strings() ?: return null
        if (selectors.size !in 1..128) return null
        val members = all.keys.filter { name -> selectors.any { name.startsWith(it) } }
        if (members.isEmpty() || members.any { name ->
                all.getValue(name)["protocol"].text() !in protocols || observed.none { name.startsWith(it) }
            }) return null

        routes[inbound] = target
        balancers[target] = group
        outbounds.addAll(members)
        val fallback = group["fallbackTag"].text() ?: return null
        val outbound = all[fallback] ?: return null
        outbounds += fallback
        // A terminal block is a fail-closed manual country, never a direct-network fallback.
        if (outbound["protocol"].text() in protocols || outbound["protocol"].text() == "blackhole") break
        if (outbound["protocol"].text() != "loopback") return null
        inbound = (outbound["settings"] as? JsonObject)?.get("inboundTag").text() ?: return null
        next = rules.takeWhile { it !== main }.firstOrNull { inbound in it["inboundTag"].strings().orEmpty() }
            ?: return null
        if (!next.catchesTcp() || next.keys.any { it != "inboundTag" && it !in routeKeys }) return null
    }

    val selected = all.filterKeys { it in outbounds }.values.map {
        JsonObject(it - "meta").takeIf { ob -> ob.standalone() } ?: return null
    }
    for (name in outbounds) {
        if (all.getValue(name)["protocol"].text() == "loopback" && observed.any { name.startsWith(it) }) return null
    }
    val dns = base["dns"] as? JsonObject
    val config = buildJsonObject {
        putJsonObject("log") { put("loglevel", "none") }
        val hosts = dns?.get("hosts") as? JsonObject
        if (!hosts.isNullOrEmpty()) putJsonObject("dns") { put("hosts", hosts) }
        put("outbounds", JsonArray(selected))
        putJsonObject("routing") {
            put("balancers", JsonArray(balancers.values.toList()))
            put("rules", JsonArray(routes.map { (source, target) ->
                buildJsonObject {
                    put("type", "field")
                    putJsonArray("inboundTag") { add(JsonPrimitive(source)) }
                    put("balancerTag", target)
                }
            }))
        }
        putJsonObject("burstObservatory") {
            put("subjectSelector", JsonArray(observed.map(::JsonPrimitive)))
            put("pingConfig", ping)
        }
    }
    return AutoPreview(config, wait, probe)
}
