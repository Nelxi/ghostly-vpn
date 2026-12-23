package app.ghostly.core

import app.ghostly.core.model.ExtraProxy
import app.ghostly.core.model.ExtraProxyKind
import app.ghostly.core.model.Profile
import app.ghostly.core.model.Server
import app.ghostly.core.xray.XrayConfigBuilder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Country changes preserve the actual connection type; absence is not permission to change it. */
internal fun extraProxyCountryTarget(current: Server, candidates: List<Server>): Server? {
    val kind = current.connectionKind(strict = false)
    return candidates.firstOrNull { it.connectionKind(strict = false) == kind }
}

private fun JsonObject?.text(key: String): String? = (this?.get(key) as? JsonPrimitive)?.content

internal fun Server.connectionKind(strict: Boolean = true): ExtraProxyKind {
    val outbound = XrayConfigBuilder.proxyOutbound(this)
    val stream = outbound?.get("streamSettings") as? JsonObject
    val settings = outbound?.get("settings") as? JsonObject
    val peer = (settings?.get("vnext") as? JsonArray)?.firstOrNull() as? JsonObject
    val users = (peer?.get("users") ?: settings?.get("users")) as? JsonArray
    val user = users?.firstOrNull() as? JsonObject
    val network = (stream.text("network") ?: transport ?: "tcp").lowercase()
    return ExtraProxyKind(
        protocol = (outbound.text("protocol") ?: protocol).lowercase(),
        network = if (network == "raw") "tcp" else network,
        security = (stream.text("security") ?: security ?: "none").lowercase(),
        flow = (user.text("flow") ?: (if (strict) settings.text("flow") else null)).orEmpty().lowercase(),
        whitelist = isWhitelist,
        reserve = isPublicReserve,
        routeFamily = if (strict) (config?.get("meta") as? JsonObject).text("routeMode")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: (if (name.trimStart().startsWith("🇷🇺 🤝 ")) "cascade" else "direct") else "direct",
    )
}

/** The exit shown by the server list, not the ingress flag of a managed cascade. */
fun Server.exitCountryFlag(): String? =
    if ((config?.get("meta") as? JsonObject).text("routeMode") == "moscow" || name.trimStart().startsWith("🇷🇺 🤝 "))
        countryFlags.findAll(name).lastOrNull()?.value else countryFlags.find(name)?.value

private val countryFlags = Regex("""[\x{1F1E6}-\x{1F1FF}]{2}""")

/** Malformed or service outbounds must not take down the main tunnel or be offered as a candidate. */
internal fun Server.autoCandidateKind(): ExtraProxyKind? {
    if (isAuto || mihomo != null) return null
    return try {
        val outbound = XrayConfigBuilder.proxyOutbound(this)
        if (outbound.text("protocol")?.lowercase() in remoteProtocols) connectionKind() else null
    } catch (_: IllegalArgumentException) { null } catch (_: ClassCastException) { null }
}

private val remoteProtocols = setOf("vless", "vmess", "trojan", "shadowsocks", "hysteria", "socks", "http", "wireguard")

/** Explicit auto binding is scoped before lookup; a duplicate restored ID cannot mask another provider. */
internal fun ExtraProxy.explicitAutoTarget(profiles: List<Profile>, id: String): Server? =
    profiles.singleOrNull { it.id == profileId }?.servers?.singleOrNull { it.id == id }
        ?.takeIf { it.autoCandidateKind() != null }

/** Never widen country, transport, pool or provider when an anchored row disappears. */
internal fun ExtraProxy.permittedServers(profiles: List<Profile>): List<Server> {
    val profile = profiles.singleOrNull { it.id == profileId } ?: return emptyList()
    val kind = autoKind ?: return emptyList()
    val country = autoCountry ?: return emptyList()
    return profile.servers.filter {
        it.exitCountryFlag() == country && it.autoCandidateKind() == kind
    }.let { pool ->
        // No conflicting duplicate IDs may be addressed by policy or by an internal SOCKS account.
        val counts = pool.groupingBy { it.id }.eachCount()
        pool.filter { it.id.isNotBlank() && counts[it.id] == 1 }
    }
}
