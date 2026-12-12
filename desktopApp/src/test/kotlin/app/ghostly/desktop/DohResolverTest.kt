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
        return Json.parseToJsonElement("""{"outbounds":[$outbounds]}""").jsonObject
    }

    private fun addresses(config: JsonObject) = config.getValue("outbounds").jsonArray.map {
        it.jsonObject.getValue("settings").jsonObject.getValue("vnext").jsonArray.single()
            .jsonObject.getValue("address").jsonPrimitive.content
    }

    @Test
    fun expiresFromReceiptAndDoesNotServePastStaleUntilOnTimeout() = runBlocking {
        var clock = 0L
        var calls = 0
        val resolver = DohResolver.Resolver(
            now = { clock }, budgetMs = 100, staggerMs = 10,
            lookup = { _, _ ->
                calls++
                if (calls == 1) {
                    clock = 500
                    "9.9.9.9" to 1L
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
            lookup = { _, host ->
                when {
                    clock == 0L -> "9.9.9.9" to Long.MAX_VALUE
                    host == "good.example" -> "1.1.1.1" to 0L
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
        val resolver = DohResolver.Resolver(lookup = { _, _ ->
            if (first) "1.1.1.1" to 0L else "127.0.0.1" to 300L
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
        val resolver = DohResolver.Resolver(lookup = { _, _ -> error("Do not query a static pin") })
        assertEquals(input, resolver.pin(input))
    }

    @Test
    fun slowPrimaryDoesNotBlockBackupOrOverwriteItsAnswer() = runBlocking {
        var calls = 0
        var cancelled = false
        val resolver = DohResolver.Resolver(staggerMs = 20, lookup = { _, _ ->
            if (++calls == 1) {
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            } else "9.9.9.9" to 60L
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
        val resolver = DohResolver.Resolver(staggerMs = 2_500, lookup = { _, _ ->
            if (++calls == 1) throw IOException("resolver down")
            "1.1.1.1" to 60L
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
            val resolver = DohResolver.Resolver(endpoints = listOf("http://127.0.0.1:" + server.address.port + "/?name="))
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
