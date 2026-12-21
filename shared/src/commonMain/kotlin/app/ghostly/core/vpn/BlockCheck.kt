package app.ghostly.core.vpn

import app.ghostly.core.model.Server
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import app.ghostly.i18n.tr

/**
 * Observations from an independent direct check after a failed proxy probe.
 * These results identify a failed stage, not its cause or the party responsible.
 */
@Serializable
enum class BlockVerdict(private val shortRu: String, private val titleRu: String) {
    /** A direct check answered; this is not a successful authenticated proxy probe. */
    REACHABLE("нет", "Сервер отвечает на прямую проверку — пинг через прокси не прошёл"),
    /** No TCP to host:port while another internet endpoint answers. */
    IP_BLOCKED("TCP", "Не удалось установить TCP-соединение с сервером"),
    /** TCP opens, the TLS handshake is reset or never finishes. */
    TLS_BLOCKED("TLS", "Не удалось завершить проверочное TLS-соединение"),
    /** TLS completed, but the independent HTTP check did not finish. */
    HTTP_FAILED("HTTP", "TLS установлен, но проверочный HTTP-запрос не завершён"),
    /** An independent response stopped after a limited amount of data. */
    TSPU_16KB("Обрыв", "Передача проверочного ответа оборвалась после начала загрузки"),
    /** No internet at all: nothing to say about the server. */
    OFFLINE("нет", "Нет интернета");

    val short: String get() = tr(shortRu)
    val title: String get() = tr(titleRu)
}

/** What the direct check connects to: the server's address and the SNI it presents (null = no TLS). */
data class BlockTarget(val host: String, val port: Int, val sni: String?)

object BlockCheck {
    private val UDP = setOf("hysteria", "hysteria2", "tuic", "wireguard")

    /** Direct check target of a server; null when it can't be checked (UDP, balancer, no host). */
    fun target(server: Server): BlockTarget? {
        val host = server.host ?: return null
        // A white-list entry is not a direct server: its host is the CDN edge, and the edge
        // answers the plain `GET /` probe differently from the tunnel paths (bot protection / site
        // routing). That produced a false "DPI" verdict on Wi-Fi while the LTE tunnel itself worked.
        if (server.isAuto || server.isWhitelist || server.port <= 0 || server.protocol in UDP) return null
        // A name from the config's own dns.hosts (".invalid", several IPs raced by the core): nothing to
        // connect to directly, so no verdict instead of a false «IP блок».
        if (host.endsWith(".invalid")) return null
        val outbound = server.outbound ?: (server.config?.get("outbounds") as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.firstOrNull { (it["tag"] as? JsonPrimitive)?.content == "proxy" }
        val stream = outbound?.get("streamSettings") as? JsonObject
        // An unauthenticated TLS request to REALITY tests its camouflage destination,
        // not the authenticated proxy. Its failure cannot diagnose the proxy's TLS.
        if (server.security == "reality" || (stream?.get("security") as? JsonPrimitive)?.content == "reality") {
            return BlockTarget(host, server.port, null)
        }
        val sni = listOf("realitySettings", "tlsSettings").firstNotNullOfOrNull { key ->
            ((stream?.get(key) as? JsonObject)?.get("serverName") as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
        } ?: listOf("servername", "sni").firstNotNullOfOrNull { key ->
            (server.mihomo?.get(key) as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
        }
        val tls = server.security == "tls" || server.security == "reality" || sni != null
        return BlockTarget(host, server.port, if (tls) (sni ?: host) else null)
    }
}
