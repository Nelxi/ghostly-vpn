package app.ghostly.core

import app.ghostly.core.model.Server
import app.ghostly.core.xray.XrayConfigBuilder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Country changes preserve the actual connection type; absence is not permission to change it. */
internal fun extraProxyCountryTarget(current: Server, candidates: List<Server>): Server? {
    val kind = current.connectionKind()
    return candidates.firstOrNull { it.connectionKind() == kind }
}

private data class ConnectionKind(
    val protocol: String,
    val network: String,
    val security: String,
    val flow: String,
    val whitelist: Boolean,
    val reserve: Boolean,
)

private fun JsonObject?.text(key: String): String? = (this?.get(key) as? JsonPrimitive)?.content

private fun Server.connectionKind(): ConnectionKind {
    val outbound = XrayConfigBuilder.proxyOutbound(this)
    val stream = outbound?.get("streamSettings") as? JsonObject
    val settings = outbound?.get("settings") as? JsonObject
    val peer = (settings?.get("vnext") as? JsonArray)?.firstOrNull() as? JsonObject
    val users = (peer?.get("users") ?: settings?.get("users")) as? JsonArray
    val user = users?.firstOrNull() as? JsonObject
    val network = (stream.text("network") ?: transport ?: "tcp").lowercase()
    return ConnectionKind(
        protocol = (outbound.text("protocol") ?: protocol).lowercase(),
        network = if (network == "raw") "tcp" else network,
        security = (stream.text("security") ?: security ?: "none").lowercase(),
        flow = user.text("flow").orEmpty().lowercase(),
        whitelist = isWhitelist,
        reserve = isPublicReserve,
    )
}
