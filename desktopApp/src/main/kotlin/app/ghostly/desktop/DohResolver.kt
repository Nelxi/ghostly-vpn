package app.ghostly.desktop

import app.ghostly.core.xray.ServerAddressPin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap

/**
 * Resolves the servers' names over DNS-over-HTTPS, straight to the resolvers' IP addresses (no lookup needed
 * to reach them), before the core starts: see [ServerAddressPin] for why the core's own lookup can't be trusted.
 * A name that can't be resolved is left as it is, and the core looks it up the old way.
 */
internal object DohResolver {

    private val ENDPOINTS = listOf(
        "https://1.1.1.1/dns-query?",
        "https://8.8.8.8/resolve?",
        "https://1.0.0.1/dns-query?",
    )
    private const val STALE_MS = 86_400_000L
    private const val REQUEST_MS = 2_500L
    private val http: HttpClient by lazy {
        HttpClient.newBuilder().connectTimeout(Duration.ofMillis(REQUEST_MS)).followRedirects(HttpClient.Redirect.NEVER).build()
    }
    private val resolver = Resolver()

    suspend fun pin(config: JsonObject): JsonObject = resolver.pin(config)

    internal enum class Family { V4, V6, BOTH }
    internal data class Answer(val ip: String?, val ttl: Long)
    private data class CacheKey(val host: String, val family: Family)
    internal class Resolver(
        private val now: () -> Long = System::currentTimeMillis,
        private val lookup: suspend (String, String, Family) -> Answer? = ::query,
        private val endpoints: List<String> = ENDPOINTS,
        private val budgetMs: Long = 6_000L,
        private val staggerMs: Long = REQUEST_MS / 2,
    ) {
        private class Entry(val ip: String?, val freshUntil: Long, val staleUntil: Long)
        private val cache = ConcurrentHashMap<CacheKey, Entry>()
        private val permits = Semaphore(8)

        /** Keep the provider's host mappings, including multi-address aliases, intact. */
        suspend fun pin(config: JsonObject): JsonObject {
            val dns = config["dns"] as? JsonObject
            if (("dns" in config && dns == null) || (dns?.containsKey("queryStrategy") == true && dns["queryStrategy"] !is JsonPrimitive) ||
                (dns?.containsKey("hosts") == true && dns["hosts"] !is JsonObject)) return config
            val family = when ((dns?.get("queryStrategy") as? JsonPrimitive)?.contentOrNull?.lowercase()) {
                null, "useip" -> Family.BOTH
                "useipv4" -> Family.V4
                "useipv6" -> Family.V6
                else -> return config
            }
            val caching = (dns?.get("disableCache") as? JsonPrimitive)?.contentOrNull != "true"
            val hosts = (dns?.get("hosts") as? JsonObject)?.keys.orEmpty()
                .map { it.lowercase().removePrefix("full:").trimEnd('.') }.toSet()
            // Pattern and suffix aliases must keep their original Xray matching/precedence.
            if (hosts.any { ':' in it || '*' in it }) return config
            val excluded = mutableSetOf<String>()
            for (ob in (config["outbounds"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()) {
                val sock = (ob["streamSettings"] as? JsonObject)?.get("sockopt") as? JsonObject
                if (sock?.containsKey("domainStrategy") == true || sock?.containsKey("happyEyeballs") == true ||
                    ob.containsKey("targetStrategy") || ob.containsKey("sendThrough")) {
                    excluded += ServerAddressPin.names(JsonObject(mapOf("outbounds" to JsonArray(listOf(ob)))))
                }
            }
            val names = ServerAddressPin.names(config).filterNot {
                val key = it.lowercase().trimEnd('.')
                key in hosts || key.endsWith(".invalid") || it in excluded
            }
            if (names.isEmpty()) return config
            val ips = ConcurrentHashMap<String, String>()
            val observed = ConcurrentHashMap.newKeySet<String>()
            withTimeoutOrNull(budgetMs) {
                for (name in names) launch {
                    val key = CacheKey(name.lowercase().trimEnd('.'), family)
                    val cached = if (caching) cache[key] else null
                    val at = now()
                    if (cached != null && at < cached.freshUntil && at < cached.staleUntil) {
                        return@launch
                    }
                    val (ip, ttl) = firstAnswer(name, family) ?: return@launch
                    currentCoroutineContext().ensureActive()
                    val received = now()
                    if (caching && ttl > 0) {
                        val lifetime = ttl.coerceAtMost(STALE_MS / 1000) * 1000
                        cache[key] = Entry(ip, received + lifetime, received + if (family == Family.BOTH || ip == null) lifetime else STALE_MS)
                    } else {
                        cache.remove(key)
                    }
                    observed += name
                    if (ip != null) ips[name] = ip
                }
            }
            // Recheck at the end of the round, including when a very slow peer hit the deadline.
            val at = now()
            for (name in names) {
                if (name in observed) continue
                val key = CacheKey(name.lowercase().trimEnd('.'), family)
                val cached = (if (caching) cache[key] else null) ?: continue
                if (at >= cached.staleUntil) cache.remove(key, cached)
                else cached.ip?.let { ips.putIfAbsent(name, it) }
            }
            currentCoroutineContext().ensureActive()
            return ServerAddressPin.apply(config, ips)
        }

        /** Start the next resolver immediately on failure, or after a head start on a slow reply. */
        private suspend fun firstAnswer(name: String, family: Family): Answer? = coroutineScope {
            val replies = Channel<Answer?>(endpoints.size)
            val attempts = launch {
                for (base in endpoints) {
                    val job = async {
                        val answer = try {
                            permits.withPermit { lookup(base, name, family) }?.takeIf { it.ip == null || isPublic(it.ip) }
                        } catch (e: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            null
                        } catch (_: IOException) {
                            null
                        } catch (_: IllegalArgumentException) {
                            null
                        }
                        replies.send(answer)
                        answer
                    }
                    if (withTimeoutOrNull(staggerMs) { job.await() } != null) break
                }
            }
            try {
                repeat(endpoints.size) {
                    replies.receive()?.let { return@coroutineScope it }
                }
                null
            } finally {
                attempts.cancel()
            }
        }
    }

    /** A single provider must return both complete RRsets for dual-stack; order isn't proof of reachability. */
    private suspend fun query(base: String, name: String, family: Family): Answer? = coroutineScope {
        val types = when (family) { Family.V4 -> listOf(1); Family.V6 -> listOf(28); Family.BOTH -> listOf(1, 28) }
        val requests = types.map { type -> async { records(base, name, type) } }
        val results = requests.map { it.await() ?: return@coroutineScope null }
        val records = results.flatMap { it.first }
        val ttl = results.minOf { it.second }
        Answer(records.distinct().singleOrNull(), ttl)
    }

    private suspend fun records(base: String, name: String, type: Int): Pair<List<String>, Long>? {
        val query = "type=" + (if (type == 1) "A" else "AAAA") + "&name=" + URLEncoder.encode(name, Charsets.UTF_8)
        val req = HttpRequest.newBuilder(URI.create(base + query))
            .header("accept", "application/dns-json")
            .timeout(Duration.ofMillis(REQUEST_MS))
            .GET().build()
        val res = suspendCancellableCoroutine<HttpResponse<String>> { continuation ->
            val request = http.sendAsync(req, HttpResponse.BodyHandlers.ofString())
            continuation.invokeOnCancellation { request.cancel(true) }
            request.whenComplete { response, failure ->
                if (failure == null) continuation.resumeWith(Result.success(response))
                else continuation.resumeWith(Result.failure(if (failure is CompletionException) failure.cause ?: failure else failure))
            }
        }
        if (res.statusCode() != 200) return null
        val reply = Json.parseToJsonElement(res.body()).jsonObject
        if (reply["Status"]?.jsonPrimitive?.int != 0) return null
        if ((reply["TC"] as? JsonPrimitive)?.content == "true") return null
        val answers = (reply["Answer"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        val rr = answers.filter { (it["type"] as? JsonPrimitive)?.intOrNull == type }
        val ips = rr.map { (it["data"] as? JsonPrimitive)?.contentOrNull ?: return null }
        if (ips.any { !isPublic(it) || (':' in it) != (type == 28) }) return null
        // NODATA without a negative-cache lifetime: don't cache a decision based on an absent family.
        val ttl = answers.minOfOrNull { (it["TTL"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L } ?: 0L
        return ips to if (rr.isEmpty()) 0L else ttl
    }

    /** Fake-IP pools, loopback and private ranges are what hijackers answer with: never pin those. */
    internal fun isPublic(ip: String): Boolean {
        if (':' in ip) {
            // Numeric input only: no reverse/name resolution or scoped/interface-specific pins.
            if (ip.any { it !in "0123456789abcdefABCDEF:" }) return false
            val raw = try { java.net.InetAddress.getByName(ip).address } catch (_: java.net.UnknownHostException) { return false }
            if (raw.size != 16 || (raw[0].toInt() and 0xe0) != 0x20) return false
            val a = (raw[0].toInt() and 255) * 256 + (raw[1].toInt() and 255)
            val b = (raw[2].toInt() and 255) * 256 + (raw[3].toInt() and 255)
            return a != 0x2002 && !(a == 0x2001 && (b < 0x200 || b == 0xdb8)) &&
                !(a == 0x3fff && (b and 0xf000) == 0)
        }
        val p = ip.split('.').map { it.toIntOrNull() ?: return false }
        if (p.size != 4 || p.any { it !in 0..255 } || p.joinToString(".") != ip) return false
        val (a, b) = p
        return when {
            a == 0 || a == 10 || a == 127 || a >= 224 -> false
            a == 100 && b in 64..127 -> false
            a == 169 && b == 254 -> false
            a == 172 && b in 16..31 -> false
            a == 192 && b == 168 -> false
            a == 198 && b in 18..19 -> false
            else -> true
        }
    }
}
