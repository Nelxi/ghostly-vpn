package app.ghostly.core

import app.ghostly.core.model.*
import app.ghostly.core.vpn.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ExtraSocksSupervisorTest {
    private fun server(id: String, name: String = "🇫🇮 $id", transport: String = "tcp", route: String = "direct") =
        Server(id, name, "vless", transport, "tls", host = "${id}.invalid", port = 443, config = buildJsonObject {
            putJsonObject("meta") { put("routeMode", route) }
            putJsonArray("outbounds") { add(buildJsonObject {
                put("tag", "proxy"); put("protocol", "vless")
                putJsonObject("streamSettings") { put("network", transport); put("security", "tls") }
                putJsonObject("settings") { put("address", "${id}.invalid"); put("port", 443) }
            }) }
        })
    private fun proxy(id: String, anchor: Server) = ExtraProxy(id = id, port = if (id == "x") 11080 else 11081, profileId = "p",
        serverName = anchor.name, mode = ExtraProxyMode.FAILOVER, autoCountry = anchor.exitCountryFlag(), autoKind = anchor.connectionKind())

    private class Plane : ExtraSocksControl {
        override val session = MutableStateFlow<ExtraSocksSession?>(null)
        val allowed = mutableMapOf<String, Set<String>>()
        val revisions = mutableMapOf<String, Long>()
        val winners = mutableMapOf<String, String?>()
        val probes = mutableListOf<Pair<String, String>>()
        val accepted = mutableListOf<Pair<String, String?>>()
        var measurement: suspend (String, String) -> Long = { _, _ -> 17 }
        override fun restrict(generation: Long, proxyId: String, revision: Long, allowedIds: Set<String>): Boolean {
            if (session.value?.generation != generation || revision < (revisions[proxyId] ?: 0)) return false
            revisions[proxyId] = revision
            allowed[proxyId] = allowedIds
            if (winners[proxyId] !in allowedIds) winners[proxyId] = null
            return true
        }
        override suspend fun probe(generation: Long, proxyId: String, revision: Long, serverId: String, url: String): Long {
            if (session.value?.generation != generation || revisions[proxyId] != revision || serverId !in allowed[proxyId].orEmpty()) return Probe.UNAVAILABLE
            probes += proxyId to serverId
            return measurement(proxyId, serverId)
        }
        override fun select(generation: Long, proxyId: String, revision: Long, serverId: String?): Boolean {
            if (session.value?.generation != generation || revisions[proxyId] != revision || (serverId != null && serverId !in allowed[proxyId].orEmpty())) return false
            accepted += proxyId to serverId
            winners[proxyId] = serverId
            return true
        }
    }

    @Test fun explicitAutoBindingResolvesRestoredIdOnlyInsideItsOwnProfileAndRefusesAmbiguity() {
        val foreign = server("same", "DE foreign")
        val own = server("same", "FI own")
        val profiles = listOf(Profile("other", "Other", servers = listOf(foreign)), Profile("p", "Own", servers = listOf(own)))
        val x = proxy("x", a)
        assertSame(own, x.explicitAutoTarget(profiles, "same"))
        assertNull(x.explicitAutoTarget(profiles.take(1), "same"))
        assertNull(x.explicitAutoTarget(profiles + profiles.last(), "same"))
        assertNull(x.explicitAutoTarget(listOf(profiles.last().copy(servers = listOf(own, own))), "same"))
    }

    private val a = server("a")
    private val b = server("b")
    private val c = server("c")
    private val x = proxy("x", a)
    private val y = proxy("y", c)
    private inner class Fixture(t: TestScope) {
        val plane = Plane()
        var settings = AppSettings(core = CoreType.XRAY, extraProxies = listOf(x, y), pingUrl = "https://probe.invalid/health")
        var profiles = listOf(Profile("p", "profile", servers = listOf(a, b, c)))
        val manager = ExtraSocksSupervisor(t.backgroundScope, plane, true, { settings }, { profiles }, { emptyMap() }, { t.testScheduler.currentTime })
        fun launchSession(generation: Long = 1) {
            plane.session.value = ExtraSocksSession(generation, mapOf("x" to profiles[0].servers, "y" to profiles[0].servers),
                configured = settings.extraProxies.associateBy { it.id })
            manager.refresh()
        }
    }

    @Test fun healthyAnchorStaysEvenIfAnotherCandidateIsFasterThenOnlyFailedProxyMoves() = runTest {
        val f = Fixture(this)
        var aAlive = true
        f.plane.measurement = { id, server -> when {
            id == "x" && server == "a" -> if (aAlive) 85 else -1
            server == "b" -> 5
            else -> 60
        } }
        f.launchSession(); runCurrent()
        assertEquals(mapOf<String,String?>("x" to "a", "y" to "c"), f.plane.winners.toMap())
        advanceTimeBy(20_001); runCurrent()
        assertFalse(("x" to "b") in f.plane.probes)
        aAlive = false
        advanceTimeBy(20_001); runCurrent()
        assertEquals("a", f.plane.winners["x"], "one timeout is not a switch")
        advanceTimeBy(6_101); runCurrent()
        assertEquals("b", f.plane.winners["x"])
        assertEquals("c", f.plane.winners["y"])
        assertEquals("🇫🇮 b", f.manager.status.value["x"]?.serverName)
        val before = f.plane.accepted.size
        aAlive = true
        advanceTimeBy(20_001); runCurrent()
        assertTrue(f.plane.accepted.drop(before).none { it == "x" to "a" }, "do not oscillate back")
    }

    @Test fun removalRotationAndCountryChangeRevokeNowAndNewKeysWaitForCoreGeneration() = runTest {
        val f = Fixture(this)
        f.launchSession(); runCurrent()
        assertEquals("a", f.plane.winners["x"])
        val oldRevision = f.plane.revisions.getValue("x")
        val rotated = a.copy(config = server("rotated").config)
        val moved = b.copy(name = "🇳🇱 b")
        f.profiles = listOf(f.profiles.single().copy(servers = listOf(rotated, moved)))
        f.manager.refresh()
        assertNull(f.plane.winners["x"], "revocation must not wait for coroutine scheduling")
        assertTrue(f.plane.allowed["x"].orEmpty().isEmpty())
        assertFalse(f.plane.select(1, "x", oldRevision, "a"))
        runCurrent()
        assertEquals(ExtraSocksPhase.RECONNECT_REQUIRED, f.manager.status.value["x"]?.phase)
        f.launchSession(2); runCurrent()
        assertEquals(setOf("a"), f.plane.allowed["x"])
        assertEquals("a", f.plane.winners["x"])
        assertFalse(f.plane.select(1, "x", oldRevision, "a"))
    }

    @Test fun noHealthyEndpointClosesNewConnectionsAndRetriesAfterBackoff() = runTest {
        val f = Fixture(this)
        f.plane.measurement = { _, _ -> -1 }
        f.launchSession(); advanceTimeBy(300); runCurrent()
        assertNull(f.plane.winners["x"])
        assertEquals(ExtraSocksPhase.NO_HEALTHY, f.manager.status.value["x"]?.phase)
        val count = f.plane.probes.size
        f.plane.measurement = { _, _ -> 12 }
        advanceTimeBy(59_000); runCurrent()
        assertEquals(count, f.plane.probes.size)
        advanceTimeBy(1_500); runCurrent()
        assertEquals(ExtraSocksPhase.ACTIVE, f.manager.status.value["x"]?.phase)
    }

    @Test fun lateMeasurementNeverReopensRemovedOrChangedListener() = runTest {
        val f = Fixture(this)
        val late = CompletableDeferred<Long>()
        f.plane.measurement = { id, _ -> if (id == "x") withContext(NonCancellable) { late.await() } else 1 }
        f.launchSession(); runCurrent()
        f.settings = f.settings.copy(extraProxies = listOf(x.copy(auth = true, user = "test", pass = "different"), y))
        f.manager.refresh()
        late.complete(1); runCurrent()
        assertNull(f.plane.winners["x"])
        assertTrue(f.plane.accepted.none { it.first == "x" && it.second != null })
        assertEquals(ExtraSocksPhase.RECONNECT_REQUIRED, f.manager.status.value["x"]?.phase)
        assertEquals("c", f.plane.winners["y"])
        f.settings = f.settings.copy(allowLan = true); f.manager.refresh(); runCurrent()
        assertEquals(ExtraSocksReason.LOOPBACK_ONLY, f.manager.status.value["x"]?.reason)
        assertNull(f.plane.winners["y"])
    }

    @Test fun constraintsNeverBroadenWhenAnchorDisappearsAndManualDefaultSurvivesPersistence() {
        val otherTransport = server("ws", transport = "ws")
        val msk = server("msk", "🇷🇺 🤝 🇫🇮", route = "moscow")
        val mskB = server("mskB", "🇷🇺 🤝 🇫🇮 2", route = "moscow")
        val other = server("other", "🇩🇪")
        val pool = listOf(Profile("p", "own", servers = listOf(b, otherTransport, msk, mskB, other)), Profile("elsewhere", "other", servers = listOf(a)))
        assertEquals(listOf("b"), x.permittedServers(pool).map { it.id })
        assertEquals(listOf("msk", "mskB"), proxy("z", msk).permittedServers(pool).map { it.id })
        val legacy = Json.decodeFromString(ExtraProxy.serializer(), """{"id":"x","port":11080}""")
        assertEquals(ExtraProxyMode.MANUAL, legacy.mode)
        val wire = Json.encodeToString(ExtraProxy.serializer(), x.copy(autoCandidates = listOf(a), outbound = a.config))
        assertFalse("a.invalid" in wire)
        val reloaded = Json.decodeFromString(ExtraProxy.serializer(), wire)
        assertTrue(reloaded.autoCandidates.isEmpty())
        assertNull(reloaded.outbound)
        assertEquals(x.autoKind, reloaded.autoKind)
    }
    @Test fun unsupportedAuthTransportAndMalformedRowsFailClosedWithoutChangingTheManualKey() {
        val settings = AppSettings(core = CoreType.XRAY)
        assertEquals(ExtraSocksReason.SOCKS_ONLY, extraAutoUnsupported(x.copy(type = ExtraProxyType.HTTP), settings, true, true))
        assertEquals(ExtraSocksReason.INVALID_AUTH, extraAutoUnsupported(x.copy(auth = true, user = "test"), settings, true, true))
        assertEquals(ExtraSocksReason.WINDOWS_XRAY_ONLY, extraAutoUnsupported(x, settings.copy(core = CoreType.MIHOMO), true, true))
        assertEquals(ExtraSocksReason.LOOPBACK_ONLY, extraAutoUnsupported(x, settings.copy(allowLan = true), true, true))
        val bad = a.copy(config = buildJsonObject { putJsonArray("outbounds") { add(buildJsonObject {
            putJsonObject("tag") { put("invalid", 1) }; put("protocol", "vless")
        }) } })
        val direct = a.copy(outbound = buildJsonObject { put("tag", "proxy"); put("protocol", "freedom") })
        assertNull(bad.autoCandidateKind())
        assertNull(direct.autoCandidateKind())
        val auto = settings.copy(extraProxies = listOf(x))
        val withPrivateProjection = auto.copy(extraProxies = listOf(x.copy(autoCandidates = listOf(a, b))))
        assertEquals(auto.tunnelSettings(), withPrivateProjection.tunnelSettings())
        assertNotEquals(auto.tunnelSettings(), auto.copy(extraProxies = listOf(x.copy(port = 12001))).tunnelSettings())
    }

    @Test fun newlyAddedRouteWaitsForStartupButTheExistingStreamStaysAuthorised() = runTest {
        val f = Fixture(this)
        f.launchSession(); runCurrent()
        val before = f.plane.revisions.getValue("x")
        val addition = server("added")
        f.profiles = listOf(f.profiles.single().copy(servers = listOf(a, b, c, addition)))
        f.manager.refresh(); runCurrent()
        assertTrue(addition.id !in f.plane.allowed["x"].orEmpty())
        assertEquals("a", f.plane.winners["x"])
        assertEquals(before, f.plane.revisions["x"], "an uninstalled addition must not restart a working check")
        f.launchSession(2); runCurrent()
        assertTrue(addition.id in f.plane.allowed["x"].orEmpty())
    }

}
