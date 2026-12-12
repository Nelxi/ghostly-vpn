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
        "https://1.1.1.1/dns-query?type=A&name=",
        "https://8.8.8.8/resolve?type=A&name=",
        "https://1.0.0.1/dns-query?type=A&name=",
    )
    private const val STALE_MS = 86_400_000L
    private const val REQUEST_MS = 2_500L
    private val http: HttpClient by lazy {
        HttpClient.newBuilder().connectTimeout(Duration.ofMillis(REQUEST_MS)).followRedirects(HttpClient.Redirect.NEVER).build()
    }
    private val resolver = Resolver()

    suspend fun pin(config: JsonObject): JsonObject = resolver.pin(config)

    internal class Resolver(
        private val now: () -> Long = System::currentTimeMillis,
        private val lookup: suspend (String, String) -> Pair<String, Long>? = ::query,
        private val endpoints: List<String> = ENDPOINTS,
        private val budgetMs: Long = 6_000L,
        private val staggerMs: Long = REQUEST_MS / 2,
    ) {
        private class Entry(val ip: String, val freshUntil: Long, val staleUntil: Long)
        private val cache = ConcurrentHashMap<String, Entry>()
        private val permits = Semaphore(8)

        /** Keep the provider's host mappings, including multi-address aliases, intact. */
        suspend fun pin(config: JsonObject): JsonObject {
            val hosts = ((config["dns"] as? JsonObject)?.get("hosts") as? JsonObject)?.keys.orEmpty()
                .map { it.lowercase().removePrefix("full:").trimEnd('.') }.toSet()
            val names = ServerAddressPin.names(config).filterNot {
                val key = it.lowercase().trimEnd('.')
                key in hosts || key.endsWith(".invalid")
            }
            if (names.isEmpty()) return config
            val ips = ConcurrentHashMap<String, String>()
            withTimeoutOrNull(budgetMs) {
                for (name in names) launch {
                    val cached = cache[name]
                    val at = now()
                    if (cached != null && at < cached.freshUntil && at < cached.staleUntil) {
                        return@launch
                    }
                    val (ip, ttl) = firstAnswer(name) ?: return@launch
                    currentCoroutineContext().ensureActive()
                    val received = now()
                    if (ttl > 0) {
                        val lifetime = ttl.coerceAtMost(STALE_MS / 1000) * 1000
                        cache[name] = Entry(ip, received + lifetime, received + STALE_MS)
                    } else {
                        cache.remove(name)
                    }
                    ips[name] = ip
                }
            }
            // Recheck at the end of the round, including when a very slow peer hit the deadline.
            val at = now()
            for (name in names) {
                val cached = cache[name] ?: continue
                if (at >= cached.staleUntil) cache.remove(name, cached)
                else ips.putIfAbsent(name, cached.ip)
            }
            currentCoroutineContext().ensureActive()
            return ServerAddressPin.apply(config, ips)
        }

        /** Start the next resolver immediately on failure, or after a head start on a slow reply. */
        private suspend fun firstAnswer(name: String): Pair<String, Long>? = coroutineScope {
            val replies = Channel<Pair<String, Long>?>(endpoints.size)
            val attempts = launch {
                for (base in endpoints) {
                    val job = async {
                        val answer = try {
                            permits.withPermit { lookup(base, name) }?.takeIf { isPublic(it.first) }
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

    private suspend fun query(base: String, name: String): Pair<String, Long>? {
        val req = HttpRequest.newBuilder(URI.create(base + URLEncoder.encode(name, Charsets.UTF_8)))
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
        val answers = reply["Answer"] as? JsonArray ?: return null
        return answers.map { it.jsonObject }
            .filter { it["type"]?.jsonPrimitive?.int == 1 }
            .mapNotNull { a ->
                val ip = a["data"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val ttl = a["TTL"]?.jsonPrimitive?.content?.toLongOrNull() ?: 300L
                (ip to ttl).takeIf { isPublic(ip) }
            }
            .firstOrNull()
    }

    /** Fake-IP pools, loopback and private ranges are what hijackers answer with: never pin those. */
    internal fun isPublic(ip: String): Boolean {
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
