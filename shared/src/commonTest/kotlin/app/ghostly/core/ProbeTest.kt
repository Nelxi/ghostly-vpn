package app.ghostly.core

import app.ghostly.core.model.Server
import app.ghostly.core.vpn.Probe
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class ProbeTest {
    @Test
    fun parsesPingOutput() {
        assertEquals(45, Probe.parsePingOutput("Ответ от 1.2.3.4: число байт=32 время=45мс TTL=55"))
        assertEquals(1, Probe.parsePingOutput("Reply from 1.2.3.4: bytes=32 time<1ms TTL=128"))
        assertEquals(23, Probe.parsePingOutput("64 bytes from 1.2.3.4: icmp_seq=1 ttl=55 time=23.4 ms"))
        assertEquals(-1, Probe.parsePingOutput("Request timed out."))
    }

    @Test
    fun retriesOnlyFailedServersAndKeepsMissingMeasurementsUnknown() = runTest {
        val servers = listOf("good", "retry", "missing", "dead").map { id ->
            Server(id = id, name = id, protocol = "vless")
        }
        val calls = mutableListOf<Pair<String, List<String>>>()
        val results = mutableListOf<Pair<String, Long?>>()
        Probe.measureServers(servers, Probe.DEFAULT_URL, { batch, url, done ->
            calls += url to batch.map { it.id }
            if (url == Probe.DEFAULT_URL) {
                done("good", 28)
                done("retry", -1)
                done("missing", Probe.UNAVAILABLE)
                done("dead", -1)
            } else if (url == Probe.FALLBACK_URL) {
                done("retry", 36)
                done("dead", -1)
            } else {
                done("dead", -1)
            }
        }) { id, ms -> results += id to ms }

        assertEquals(listOf(
            Probe.DEFAULT_URL to listOf("good", "retry", "missing", "dead"),
            Probe.FALLBACK_URL to listOf("retry", "dead"),
            Probe.OWNED_URL to listOf("dead"),
        ), calls)
        assertEquals(listOf("good" to 28L, "retry" to 36L, "missing" to null, "dead" to -1L), results)
    }

    @Test
    fun customAndUnavailableTargetsAreNotRetried() = runTest {
        val calls = mutableListOf<String>()
        val custom = "https://probe.example/check"
        assertEquals(-1L, Probe.measure(custom) { calls += it; -1 })
        assertEquals(null, Probe.measure(Probe.DEFAULT_URL) { calls += it; null })
        assertEquals(listOf(custom, Probe.DEFAULT_URL), calls)
    }

    @Test
    fun selectingCloudflareStillRetriesIndependentTargets() = runTest {
        val calls = mutableListOf<String>()
        val result = Probe.measure(Probe.FALLBACK_URL) {
            calls += it
            if (it == Probe.OWNED_URL) 44L else -1L
        }
        assertEquals(44L, result)
        assertEquals(listOf(Probe.FALLBACK_URL, Probe.DEFAULT_URL, Probe.OWNED_URL), calls)
    }
}
