package app.ghostly.core

import app.ghostly.core.mihomo.MihomoPick
import app.ghostly.core.mihomo.confirmPicks
import app.ghostly.core.model.*
import app.ghostly.core.sub.SubscriptionParser
import app.ghostly.core.sub.reconcileRoutes
import app.ghostly.core.xray.Ingress
import app.ghostly.core.xray.XrayConfigBuilder
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class RouteParityTest {
    private fun rows(vararg pair: Pair<String, String>): List<Server> = SubscriptionParser.parse(
        pair.joinToString("\n") { (label, host) -> "vless://00000000-0000-4000-8000-000000000001@$host.example:443?security=tls#$label" },
        emptyMap(), "p").servers
    private fun profile(vararg p: Pair<String, String>) = Profile("p", "Synthetic", servers = rows(*p))
    private fun fresh(p: Profile, vararg pairs: Pair<String, String>): List<Server> {
        var next = 0
        return p.reconcileRoutes(rows(*pairs), false) { "p:new-${next++}" }
    }
    @Test fun reorderAndInsertionRetainPersistedIdentities() {
        val old = profile("🇳🇱 North" to "a", "🇩🇪 West" to "b")
        val n = fresh(old, "🇫🇮 New" to "c", "🇩🇪 West" to "b", "🇳🇱 North" to "a")
        assertEquals(listOf("p:new-0","p:1","p:0"), n.map { it.id })
        assertEquals("a.example", n.single { it.id == old.servers.first().id }.host)
    }
    @Test fun removalDoesNotTransferSelectionAndRenameOnlyKeepsExactEndpoint() {
        val old = profile("🇳🇱 A" to "a", "🇩🇪 B" to "b")
        val n = fresh(old, "🇩🇪 Renamed" to "b", "🇳🇱 New" to "c")
        assertFalse(n.any { it.id == old.servers.first().id })
        assertEquals("p:1", n.first().id)
    }
    @Test fun uniqueRotationStaysBoundButDifferentCountryOrRelayNeverDoes() {
        val old = profile("🇳🇱 A" to "a")
        assertEquals("p:0", fresh(old, "🇳🇱 A" to "new-address").single().id)
        assertNotEquals("p:0", fresh(old, "🇩🇪 A" to "a").single().id)
        assertNotEquals("p:0", fresh(old, "🇷🇺 🤝 🇳🇱 A" to "a").single().id)
        assertNotEquals("p:0", fresh(old, "🇷🇺 🤝 🇳🇱 A" to "new-address").single().id)
    }
    @Test fun duplicateNamesAndSameTransportInDifferentFormatsAreNotIdentities() {
        val old = profile("🇳🇱 A" to "a", "🇳🇱 A" to "b")
        assertTrue(fresh(old, "🇳🇱 A" to "c", "🇳🇱 A" to "d").none { it.id in setOf("p:0","p:1") })
        val foreign = old.reconcileRoutes(old.servers, true, generateSequence(1) { it + 1 }.iterator().let { i -> { "p:yaml-${i.next()}" } })
        assertTrue(foreign.none { it.id in setOf("p:0","p:1") })
    }
    @Test fun legacyStashCollisionCannotBindAnotherFormatsSelectedId() {
        val p = profile("🇳🇱 North" to "a")
        val asYaml = p.servers.first().copy(mihomo = buildJsonObject { put("name", "proxy"); put("type", "vless") }, link=null, outbound=null)
        val mixed = p.copy(stash = ProfileContent(listOf(asYaml), JsonObject(emptyMap())))
        assertEquals("new-id", mixed.reconcileRoutes(listOf(asYaml), true) { "new-id" }.single().id)
        val distinct = mixed.copy(stash=ProfileContent(listOf(asYaml.copy(id="yaml-id")),JsonObject(emptyMap())))
        assertEquals("yaml-id", distinct.reconcileRoutes(listOf(asYaml), true).single().id)
    }
    @Test fun yamlCredentialRotationPreservesTheRowButAnAddedDialerDoesNot() {
        fun yaml(address:String, hop:String?=null) = Server("p:0","🇩🇪 Example","vless", mihomo=buildJsonObject {
            put("name","🇩🇪 Example");put("type","vless");put("server",address);put("uuid",address)
            if (hop != null) put("dialer-proxy",hop)
        })
        val p=Profile("p","Provider",servers=listOf(yaml("first")),mihomo=JsonObject(emptyMap()))
        assertEquals("p:0", p.reconcileRoutes(listOf(yaml("next")),true).single().id)
        assertNotEquals("p:0", p.reconcileRoutes(listOf(yaml("next","via-other")),true).single().id)
    }
    @Test fun providerOnlyYamlKeepsItsWholeProfilePlaceholder() {
        val r = Server("p:all", "Group", MIHOMO_PROFILE)
        val p = Profile("p","Provider",servers = listOf(r), mihomo = JsonObject(emptyMap()))
        assertEquals(r.id, p.reconcileRoutes(listOf(r.copy(name="Changed")),true).single().id)
    }
    @Test fun mergePolicyIsNonDestructiveAndIdempotent() {
        val base = JsonX.parseToJsonElement("""{"inbounds":[],"outbounds":[{"protocol":"vless","tag":"proxy"}],
            "policy":{"levels":{"0":{"bufferSize":64,"connIdle":45}},"future":{"custom":7},
            "system":{"statsInboundDownlink":true,"statsOutboundUplink":false,"opaque":17}}}""").jsonObject
        val s = SubscriptionParser.serverFromConfig(base, "p:1")!!
        fun build(input: Server) = XrayConfigBuilder.build(input, AppSettings(), Ingress.TunSystem(1500,"test"))
        val result = build(s)
        val p = result["policy"]!!.jsonObject
        assertEquals(base["policy"]!!.jsonObject["levels"], p["levels"])
        assertEquals(base["policy"]!!.jsonObject["future"], p["future"])
        assertEquals(JsonPrimitive(17),p["system"]!!.jsonObject["opaque"])
        for (f in listOf("statsInboundDownlink","statsOutboundDownlink","statsOutboundUplink")) assertEquals(JsonPrimitive(true),p["system"]!!.jsonObject[f])
        assertEquals(JsonPrimitive(false),base["policy"]!!.jsonObject["system"]!!.jsonObject["statsOutboundUplink"])
        assertEquals(p, build(s.copy(config=result))["policy"])
    }
    @Test fun selectorPreflightReadbackAndValidPaths() = runTest {
        val picks = listOf(MihomoPick("Route", "Selector"), MihomoPick("Selector", provider="local", providerIndex=0, expectedName="A"))
        var setCalls = 0
        var closes = 0
        val applied = mutableMapOf<String,String>()
        suspend fun run(names: List<String>, fail: Boolean=false, stale: Boolean=false): Boolean = confirmPicks(picks, { names },
            { g,n -> setCalls++; applied[g]=n; !fail }, { g -> if (stale) "old" else applied[g] }, { closes++ })
        assertFalse(confirmPicks(listOf(MihomoPick("Route", provider="local", providerIndex=0, expectedName="A", uniqueLabel=false)),
            { listOf("A","A-1") }, { _,_ -> error("ambiguous request must not mutate") }, { null }, {}))
        assertFalse(run(emptyList()))
        assertFalse(run(listOf("A","A")))
        assertEquals(0,setCalls)
        assertFalse(run(listOf("A"),fail=true))
        assertFalse(run(listOf("A"),stale=true))
        assertEquals(0,closes)
        assertTrue(run(listOf("A")))
        assertEquals(1,closes)
        assertEquals("A",applied["Selector"])
        assertTrue(confirmPicks(emptyList(), { error("no lookup") }, { _,_ -> error("no mutation") }, { null }, { error("no close") }))
    }
}
