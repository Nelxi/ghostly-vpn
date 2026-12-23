package app.ghostly.core.xray

import kotlinx.serialization.json.*

/** A user-selected domain/process must follow a provable tunnel, not another inbound's exception. */
internal class ForcedTunnelTargets(val targets: List<JsonObject>, val extraBlock: JsonObject?)

internal fun forcedTunnelTargets(routing: JsonObject?, outbounds: List<JsonObject>, protocols: Set<String>): ForcedTunnelTargets {
    fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
    val rules = (routing?.get("rules") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
    val groups = (routing?.get("balancers") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
    // The core's decoder is case-insensitive. Don't certify canonical fields if a second spelling
    // could override the same protocol, name, rule list, or group at parse time.
    fun JsonObject.canonical(vararg keys: String) = this.keys.all { key ->
        keys.none { it.equals(key, ignoreCase = true) && it != key }
    }
    val rawTags = outbounds.flatMap { ob -> ob.filterKeys { it.equals("tag", true) }.values.mapNotNull {
        (it as? JsonPrimitive)?.content
    } }
    val rawCounts = rawTags.groupingBy { it }.eachCount()
    val tags = outbounds.groupBy { it.text("tag") }
    val canonical = (routing == null || routing.canonical("rules","balancers","script")) &&
        outbounds.all { it.canonical("tag","protocol") } && groups.all { it.canonical("tag","selector","fallbackTag") }
    fun outbound(tag: String) = tags[tag]?.singleOrNull()?.takeIf { it.canonical("protocol","tag") && rawCounts[tag] == 1 }
    fun tunnel(ob: JsonObject?) = ob?.text("protocol") in protocols
    fun safeEnd(ob: JsonObject?) = tunnel(ob) || ob?.text("protocol") == "blackhole"
    fun safeGroup(tag: String): Boolean {
        val group = groups.singleOrNull { it.text("tag") == tag } ?: return false
        val s = (group["selector"] as? JsonArray)?.map {
            (it as? JsonPrimitive)?.takeIf { v -> v.isString && v.content.isNotEmpty() }?.content ?: return false
        }?.takeIf { it.isNotEmpty() } ?: return false
        val members = outbounds.filter { ob -> ob.text("tag")?.let { name -> s.any { name.startsWith(it) } } == true }
        if (members.isEmpty() || members.any { !tunnel(it) }) return false
        // On failed selection without fallbackTag Xray uses its first (default) handler.
        val fallback = if ("fallbackTag" in group) group.text("fallbackTag")?.let(::outbound) else outbounds.firstOrNull()
        return safeEnd(fallback)
    }
    fun choose(net: String): Pair<String, String>? {
        if (!canonical || routing?.keys?.any { it.equals("script", true) } == true) return null
        return when (val match = generalNetworkRoute(rules, net)) {
            GeneralNetworkRoute.Ambiguous -> null
            GeneralNetworkRoute.Missing -> {
                val first = outbounds.firstOrNull() ?: return null
                val name = first.text("tag") ?: return null
                if (outbound(name) === first && tunnel(first)) "outboundTag" to name else null
            }
            is GeneralNetworkRoute.Match -> {
                val rule = match.rule
                rule.text("outboundTag")?.takeIf { safeEnd(outbound(it)) }?.let { "outboundTag" to it }
                    ?: rule.text("balancerTag")?.takeIf(::safeGroup)?.let { "balancerTag" to it }
            }
        }
    }
    val selections = listOf("tcp","udp").map { it to choose(it) }
    var extra: JsonObject? = null
    val deny = if (selections.any { it.second == null }) {
        outbounds.firstNotNullOfOrNull { ob -> ob.text("tag")?.takeIf { outbound(it) === ob && ob.text("protocol") == "blackhole" } }
            ?: generateSequence("ghostly-policy-deny") { "$it-" }.first { it !in rawCounts }.also { tag ->
                extra = buildJsonObject { put("tag", tag); put("protocol", "blackhole") }
            }
    } else null
    val targets = selections.map { (net, sel) -> net to (sel ?: ("outboundTag" to checkNotNull(deny))) }
    val same = targets[0].second == targets[1].second
    return ForcedTunnelTargets(targets.take(if (same) 1 else 2).map { (net, target) ->
        buildJsonObject {
            if (!same) put("network", net)
            put(target.first, target.second)
        }
    }, extra)
}
