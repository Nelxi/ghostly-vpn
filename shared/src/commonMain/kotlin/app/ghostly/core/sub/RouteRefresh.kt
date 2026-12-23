package app.ghostly.core.sub

import app.ghostly.core.autoCandidateKind
import app.ghostly.core.exitCountryFlag
import app.ghostly.core.model.Profile
import app.ghostly.core.model.Server
import kotlinx.serialization.json.JsonObject
import kotlin.uuid.Uuid

/** Compare only in memory. Never log or persist these keys: they include protected profile material. */
private data class ExactRoute(val country: String?, val family: String?, val pool: String?, val cfg: Any, val form: String)
private fun Server.exactRoute(): ExactRoute? {
    val country = exitCountryFlag()
    val family = if (name.trimStart().startsWith("🇷🇺 🤝 ")) "cascade" else null
    return when {
        config != null -> ExactRoute(country, family, pool, JsonObject(config - "remarks"), "xray")
        mihomo != null -> ExactRoute(country, family, pool, JsonObject(mihomo - "name"), "mihomo")
        link != null -> ExactRoute(country, family, pool, link.substringBefore('#'), "link")
        else -> null
    }
}
private data class Rotation(val label: String, val exit: String, val kind: Any, val form: String)
private fun Server.rotation(): Rotation? {
    // A name alone is not an identity. Never rotate to another country, relay, flow or transport.
    if (name.isBlank() || isAuto) return null
    val exit = exitCountryFlag() ?: return null
    if (mihomo != null) {
        // Keep dialer-proxy, TLS/REALITY, transport, pool and every unknown option. Ignore ONLY the
        // server address and credentials that a subscription routinely rotates, never the route shape.
        val shape = JsonObject(mihomo - setOf("server", "port", "uuid", "password"))
        return Rotation(name.trim(), exit, pool to shape, "mihomo")
    }
    val kind = autoCandidateKind() ?: return null
    // A multi-hop config can change its intermediate route without changing the displayed outbound.
    val chain = config?.get("outbounds") as? kotlinx.serialization.json.JsonArray
    if (chain != null && chain.filterIsInstance<JsonObject>().count {
        (it["protocol"] as? kotlinx.serialization.json.JsonPrimitive)?.content !in setOf("freedom","blackhole","dns")
    } != 1) return null
    return Rotation(name.trim(), exit, kind, if (config != null) "xray" else "link")
}

/** Keep persisted IDs attached to routes, not array offsets. No change to stored profile schema. */
internal fun Profile.reconcileRoutes(fetched: List<Server>, yaml: Boolean, allocate: () -> String = { "$id:r-${Uuid.random()}" }): List<Server> {
    val same = (mihomo != null) == yaml
    val old = if (same) servers else stash?.takeIf { (it.mihomo != null) == yaml }?.servers.orEmpty()
    val reserved = (servers + stash?.servers.orEmpty()).mapTo(mutableSetOf()) { it.id }
    val otherActiveIds = if (same) emptySet() else servers.mapTo(mutableSetOf()) { it.id }
    val matches = mutableMapOf<Int, String>()
    val used = mutableSetOf<String>()
    fun uniqueBy(key: (Server) -> Any?) {
        val prior = old.indices.mapNotNull { i -> key(old[i])?.let { it to i } }.groupBy({ it.first }, { it.second })
        val next = fetched.indices.mapNotNull { i -> key(fetched[i])?.let { it to i } }.groupBy({ it.first }, { it.second })
        for ((k, indices) in next) {
            val i = indices.singleOrNull() ?: continue
            if (i in matches) continue
            val previous = prior[k]?.singleOrNull()?.let { old[it] } ?: continue
            if (previous.id !in otherActiveIds && used.add(previous.id)) matches[i] = previous.id
        }
    }
    uniqueBy { it.exactRoute() }
    uniqueBy { it.rotation() }
    // A provider-only YAML profile has one intentional pseudo-row, no independent server membership.
    if (old.size == 1 && fetched.size == 1 && old.single().protocol == app.ghostly.core.model.MIHOMO_PROFILE &&
        fetched.single().protocol == app.ghostly.core.model.MIHOMO_PROFILE && old.single().id !in otherActiveIds) matches[0] = old.single().id
    return fetched.mapIndexed { i, s ->
        val kept = matches[i] ?: generateSequence(allocate).first { reserved.add(it) }
        s.copy(id = kept)
    }
}
