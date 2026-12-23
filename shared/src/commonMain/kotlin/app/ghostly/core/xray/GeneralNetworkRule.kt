package app.ghostly.core.xray

import kotlinx.serialization.json.*

internal sealed interface GeneralNetworkRoute {
    data class Match(val rule: JsonObject) : GeneralNetworkRoute
    data object Missing : GeneralNetworkRoute
    data object Ambiguous : GeneralNetworkRoute
}

private val generalFields = setOf("type", "network", "ruleTag", "outboundTag", "balancerTag")
private val conditionalFields = setOf(
    "domain", "domains", "ip", "port", "source", "sourceIP", "sourcePort", "localIP", "localPort",
    "inboundTag", "user", "protocol", "attrs", "process", "vlessRoute", "sourceVlessRoute",
)
private fun JsonElement?.nonempty() = when (this) {
    is JsonArray -> isNotEmpty()
    is JsonObject -> isNotEmpty()
    is JsonPrimitive -> this !is JsonNull && content.isNotBlank()
    else -> false
}

/** The first NETWORK-only match in provider order, not an inbound/user exception or the last hint.
 * The bundled Xray's NetworkList accepts an array or comma-separated string and lowercases tokens;
 * it does not trim whitespace. Unrecognised/malformed general rules must not select a later target. */
internal fun generalNetworkRoute(rules: List<JsonObject>, network: String): GeneralNetworkRoute {
    if (network !in setOf("tcp", "udp")) return GeneralNetworkRoute.Ambiguous
    for (r in rules) {
        if (r.keys.distinctBy { it.lowercase() }.size != r.size) return GeneralNetworkRoute.Ambiguous
        if (r.any { (key,value) -> key in conditionalFields && value.nonempty() }) continue
        if (r.keys.any { it !in generalFields }) return GeneralNetworkRoute.Ambiguous
        if ("type" in r && (r["type"] as? JsonPrimitive)?.content != "field") return GeneralNetworkRoute.Ambiguous
        val networks = when (val v = r["network"]) {
            is JsonArray -> v.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: return GeneralNetworkRoute.Ambiguous }
            is JsonPrimitive -> v.takeIf { it.isString }?.content?.split(',') ?: return GeneralNetworkRoute.Ambiguous
            else -> return GeneralNetworkRoute.Ambiguous // no effective matching field
        }.map { it.lowercase() }
        if (networks.isEmpty() || networks.any { it !in setOf("tcp","udp","unix") }) return GeneralNetworkRoute.Ambiguous
        if (network !in networks) continue
        val target = listOf("outboundTag", "balancerTag").singleOrNull { it in r } ?: return GeneralNetworkRoute.Ambiguous
        if ((r[target] as? JsonPrimitive)?.takeIf { it.isString }?.content.isNullOrBlank()) return GeneralNetworkRoute.Ambiguous
        return GeneralNetworkRoute.Match(r)
    }
    return GeneralNetworkRoute.Missing
}

internal fun firstGeneralNetworkRule(rules: List<JsonObject>, network: String): JsonObject? =
    (generalNetworkRoute(rules, network) as? GeneralNetworkRoute.Match)?.rule
