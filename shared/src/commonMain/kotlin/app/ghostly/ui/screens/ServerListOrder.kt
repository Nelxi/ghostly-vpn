package app.ghostly.ui.screens

import app.ghostly.core.model.Ping
import app.ghostly.core.model.Server
import app.ghostly.ui.ServerSection
import app.ghostly.ui.countryFlag
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// Stable sorts: equal names or equal delays keep the provider's order. Compute each key only once.
internal fun List<Server>.orderedByName(): List<Server> =
    map { it to it.name.lowercase() }.sortedBy { it.second }.map { it.first }

internal fun List<Server>.orderedByPing(pings: Map<String, Ping>): List<Server> =
    map { it to (pings[it.id]?.takeIf(Ping::ok)?.ms ?: Long.MAX_VALUE) }
        .sortedWith(compareBy({ !it.first.topLevelAuto() }, { it.second }))
        .map { it.first }

private fun Server.topLevelAuto(): Boolean = isAuto &&
    (((config?.get("meta") as? JsonObject)?.get("routeRow") as? JsonPrimitive)?.contentOrNull).isNullOrBlank()

internal class ServerBlock(val section: ServerSection?, val servers: List<Server>)

private class Pools {
    val regular = mutableListOf<Server>()
    val lte = mutableListOf<Server>()
}

/**
 * Emit one lazy interval per section. The first occurrence of a flag sets its position,
 * regular before LTE within the flag. Unflagged servers lead but never get a header.
 */
internal fun List<Server>.countryBlocks(grouped: Boolean): List<ServerBlock> {
    if (isEmpty()) return emptyList()
    if (!grouped || size == 1) return listOf(ServerBlock(null, this))

    val countries = linkedMapOf<String?, Pools>(null to Pools())
    var sections = 0
    for (server in this) {
        val flag = server.countryFlag()
        val pools = countries.getOrPut(flag) { Pools() }
        val rows = if (server.isWhitelist) pools.lte else pools.regular
        if (flag != null && rows.isEmpty()) sections++
        rows.add(server)
    }
    // A single named section (even alongside unflagged rows) retains the original flat order.
    if (sections < 2) return listOf(ServerBlock(null, this))
    return buildList {
        for ((flag, pools) in countries) {
            if (pools.regular.isNotEmpty()) add(ServerBlock(flag?.let { ServerSection(it, false) }, pools.regular))
            if (pools.lte.isNotEmpty()) add(ServerBlock(flag?.let { ServerSection(it, true) }, pools.lte))
        }
    }
}
