package app.ghostly.desktop

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DohResolverTest {
    private fun config(vararg names: String): JsonObject {
        val outbounds = names.joinToString(",") {
            """{"protocol":"vless","settings":{"vnext":[{"address":"$it"}]},"streamSettings":{"security":"tls","network":"ws"}}"""
        }
        return Json.parseToJsonElement("""{"dns":{"queryStrategy":"UseIPv4"},"outbounds":[$outbounds]}""").jsonObject
    }

    private fun addresses(config: JsonObject) = config.getValue("outbounds").jsonArray.map {
        it.jsonObject.getValue("settings").jsonObject.getValue("vnext").jsonArray.single()
            .jsonObject.getValue("address").jsonPrimitive.content
    }

    @Test
    fun dualStackSetsAreNotCollapsedAndCacheIsScopedToStrategy() = runBlocking {
        var clock = 0L
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val multipleA = java.util.concurrent.atomic.AtomicBoolean(false)
        val failure6 = java.util.concurrent.atomic.AtomicBoolean(false)
        val gatedType = java.util.concurrent.atomic.AtomicInteger(1)
        val firstSent = java.util.concurrent.atomic.AtomicReference(CountDownLatch(1))
        val sendOrder = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val workers = java.util.concurrent.Executors.newFixedThreadPool(2)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = workers
        server.createContext("/") { exchange ->
            calls.incrementAndGet()
            val v6 = exchange.requestURI.rawQuery.contains("type=AAAA&")
            val ips = if (v6) listOf("2606:4700:4700::1111") else if (multipleA.get()) listOf("9.9.9.9", "8.8.8.8") else listOf("9.9.9.9")
            val rr = ips.joinToString(",") { ip -> """{"type":${if (v6) 28 else 1},"TTL":4,"data":"$ip"}""" }
            val type = if (v6) 28 else 1
            if (gatedType.get() == type) firstSent.get().await(2, TimeUnit.SECONDS)
            val body = """{"Status":0,"Answer":[$rr]}""".encodeToByteArray()
            sendOrder.add(type)
            exchange.sendResponseHeaders(if (v6 && failure6.get()) 503 else 200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
            if (gatedType.get() != type) firstSent.get().countDown()
        }
        server.start()
        try {
            val r = DohResolver.Resolver(now = { clock }, endpoints = listOf("http://127.0.0.1:${server.address.port}/?"))
            fun policy(s: String) = JsonObject(config("node.example") + ("dns" to Json.parseToJsonElement("""{"queryStrategy":"$s"}""")))
            val both = policy("UseIP")
            assertEquals(both, r.pin(both))
            assertEquals(2, calls.get())
            assertEquals(both, r.pin(both))
            assertEquals(2, calls.get()) // ambiguity itself is cached
            assertEquals(listOf(28, 1), sendOrder.toList())
            clock = 5_000; firstSent.set(CountDownLatch(1)); gatedType.set(28); sendOrder.clear()
            assertEquals(both, r.pin(both))
            assertEquals(listOf(1, 28), sendOrder.toList())
            gatedType.set(0)
            assertEquals(listOf("2606:4700:4700::1111"), addresses(r.pin(policy("UseIPv6"))))
            assertEquals(listOf("9.9.9.9"), addresses(r.pin(policy("UseIPv4"))))
            clock = 10_000
            multipleA.set(true)
            val onlyA = policy("UseIPv4")
            assertEquals(onlyA, r.pin(onlyA)) // do not reuse a stale singleton after positive multi-address evidence
            assertEquals(7, calls.get())
            multipleA.set(false); failure6.set(true)
            assertEquals(both, r.pin(both)) // failed AAAA is not proof A is the only address
            assertEquals(9, calls.get())
        } finally { server.stop(0); workers.shutdownNow() }
    }

    @Test
    fun disabledDnsCacheNeverServesAnEarlierAddress() = runBlocking {
        var calls = 0
        val resolver = DohResolver.Resolver(lookup = { _, _, family ->
            assertEquals(DohResolver.Family.V4, family)
            DohResolver.Answer(if (++calls == 1) "9.9.9.9" else "1.1.1.1", 300L)
        })
        val input = JsonObject(config("node.example") + ("dns" to Json.parseToJsonElement("""{"disableCache":true,"queryStrategy":"UseIPv4"}""")))
        assertEquals(listOf("9.9.9.9"), addresses(resolver.pin(input)))
        assertEquals(listOf("1.1.1.1"), addresses(resolver.pin(input)))
        assertEquals(2, calls)
    }

    @Test
    fun literalAndExplicitPolicyNeverGoToDns() = runBlocking {
        val r = DohResolver.Resolver(lookup = { _, _, _ -> error("no lookup") })
        val literals = config("1.2.3.4", "2606:4700:4700::1111", "::1")
        assertEquals(literals, r.pin(literals))
        for (extra in listOf(
            """"dns":{"queryStrategy":"FutureStrategy"}""",
            """"dns":{"queryStrategy":["UseIPv4"]}""",
            """"dns":{"hosts":{"domain:example":["::1","127.0.0.1"]}}""",
        )) {
            val c = Json.parseToJsonElement("""{$extra,"outbounds":[{"protocol":"vless","settings":{"vnext":[{"address":"node.example"}]}}]}""").jsonObject
            assertEquals(c, r.pin(c))
        }
        val outbound = Json.parseToJsonElement("""{"outbounds":[{"protocol":"vless","settings":{"vnext":[{"address":"node.example"}]},"streamSettings":{"sockopt":{"domainStrategy":"UseIPv6"}}}]}""").jsonObject
        assertEquals(outbound, r.pin(outbound))
        for (bad in listOf("::1","fe80::1%12","2001:db8::1","fc00::1","::ffff:127.0.0.1","host:443","2002::1")) assertFalse(DohResolver.isPublic(bad))
    }

    @Test
    fun expiresFromReceiptAndDoesNotServePastStaleUntilOnTimeout() = runBlocking {
        var clock = 0L
        var calls = 0
        val resolver = DohResolver.Resolver(
            now = { clock }, budgetMs = 100, staggerMs = 10,
            lookup = { _, _, _ ->
                calls++
                if (calls == 1) {
                    clock = 500
                    DohResolver.Answer("9.9.9.9", 1L)
                } else awaitCancellation()
            },
        )
        val input = config("node.example")
        val pinned = resolver.pin(input)
        clock = 1_499
        assertEquals(pinned, resolver.pin(input))
        assertEquals(1, calls)
        clock = 1_500
        assertEquals(pinned, resolver.pin(input))
        assertTrue(calls > 1)
        clock = 86_400_500
        assertEquals(input, resolver.pin(input))
    }

    @Test
    fun timeoutKeepsSuccessfulPeerAndNeverRevivesExpiredPin() = runBlocking {
        var clock = 0L
        val resolver = DohResolver.Resolver(
            now = { clock }, budgetMs = 150, staggerMs = 20,
            lookup = { _, host, _ ->
                when {
                    clock == 0L -> DohResolver.Answer("9.9.9.9", Long.MAX_VALUE)
                    host == "good.example" -> DohResolver.Answer("1.1.1.1", 0L)
                    else -> awaitCancellation()
                }
            },
        )
        resolver.pin(config("old.example"))
        clock = 86_400_001
        val result = resolver.pin(config("old.example", "good.example"))
        assertEquals(listOf("old.example", "1.1.1.1"), addresses(result))
    }

    @Test
    fun zeroTtlDoesNotPopulateFallbackAndBadAnswersAreRejected() = runBlocking {
        var first = true
        val resolver = DohResolver.Resolver(lookup = { _, _, _ ->
            if (first) DohResolver.Answer("1.1.1.1", 0L) else DohResolver.Answer("127.0.0.1", 300L)
        })
        val input = config("node.example")
        assertEquals(listOf("1.1.1.1"), addresses(resolver.pin(input)))
        first = false
        assertEquals(input, resolver.pin(input))
        assertFalse(DohResolver.isPublic("8.8.a.8.8"))
        assertFalse(DohResolver.isPublic("198.18.6.1"))
        assertFalse(DohResolver.isPublic("8.8.8.08"))
    }

    @Test
    fun providerPinsAndSyntheticNamesAreNotQueried() = runBlocking {
        val input = Json.parseToJsonElement(
            """{"dns":{"hosts":{"Node.Example":["8.8.8.8","9.9.9.9"],"full:other.example":"1.0.0.1"}},
                "outbounds":[{"protocol":"vless","settings":{"vnext":[
                    {"address":"node.example"},{"address":"other.example"},{"address":"door.invalid"}]}}]}""",
        ).jsonObject
        val resolver = DohResolver.Resolver(lookup = { _, _, _ -> error("Do not query a static pin") })
        assertEquals(input, resolver.pin(input))
    }

    @Test
    fun slowPrimaryDoesNotBlockBackupOrOverwriteItsAnswer() = runBlocking {
        var calls = 0
        var cancelled = false
        val resolver = DohResolver.Resolver(staggerMs = 20, lookup = { _, _, _ ->
            if (++calls == 1) {
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            } else DohResolver.Answer("9.9.9.9", 60L)
        })
        val input = config("node.example")
        val result = withTimeout(1_000) { resolver.pin(input) }
        assertEquals(2, calls)
        assertTrue(cancelled)
        assertEquals(listOf("9.9.9.9"), addresses(result))
        assertEquals(result, resolver.pin(input))
        assertEquals(2, calls)
        val stream = result.getValue("outbounds").jsonArray.single().jsonObject.getValue("streamSettings").jsonObject
        assertEquals("node.example", stream.getValue("tlsSettings").jsonObject.getValue("serverName").jsonPrimitive.content)
        assertEquals("node.example", stream.getValue("wsSettings").jsonObject.getValue("host").jsonPrimitive.content)
    }

    @Test
    fun immediateFailureDoesNotWaitForStagger() = runBlocking {
        var calls = 0
        val resolver = DohResolver.Resolver(staggerMs = 2_500, lookup = { _, _, _ ->
            if (++calls == 1) throw IOException("resolver down")
            DohResolver.Answer("1.1.1.1", 60L)
        })
        val result = withTimeout(1_000) { resolver.pin(config("node.example")) }
        assertEquals(listOf("1.1.1.1"), addresses(result))
        assertEquals(2, calls)
    }

    @Test
    fun callerCancellationStopsRealHttpAndDoesNotReturnTheOriginalConfig() = runBlocking {
        val seen = CompletableDeferred<Unit>()
        val hold = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            seen.complete(Unit)
            hold.await(5, TimeUnit.SECONDS)
            exchange.close()
        }
        server.start()
        try {
            val resolver = DohResolver.Resolver(endpoints = listOf("http://127.0.0.1:" + server.address.port + "/?"))
            var published = false
            val job = async {
                resolver.pin(config("node.example"))
                published = true
            }
            withTimeout(3_000) { seen.await() }
            withTimeout(1_000) { job.cancelAndJoin() }
            assertTrue(job.isCancelled)
            assertFalse(published)
        } finally {
            hold.countDown()
            server.stop(0)
        }
    }
}
