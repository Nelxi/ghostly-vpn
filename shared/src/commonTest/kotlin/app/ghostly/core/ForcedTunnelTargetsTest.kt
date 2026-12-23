package app.ghostly.core

import app.ghostly.core.model.*
import app.ghostly.core.xray.*
import kotlinx.serialization.json.*
import kotlin.test.*

class ForcedTunnelTargetsTest {
    private val ing = Ingress.Proxy(LocalProxy(11001,11002),0)
    private fun j(s:String)=Json.parseToJsonElement(s).jsonObject
    private fun build(rules:String,settings:AppSettings,outs:String=defaultOut,groups:String="[]"):JsonObject {
        val raw=j("""{"outbounds":[$outs],"routing":{"rules":[$rules],"balancers":$groups}}""")
        return XrayConfigBuilder.build(Server("test","test","vless",config=raw),settings,ing)
    }
    private val defaultOut="""{"tag":"provider-A","protocol":"vless"},{"tag":"provider-B","protocol":"trojan"},{"tag":"direct","protocol":"freedom"}"""
    private val forced=AppSettings(proxyDomains=listOf("fixture.example"),splitMode=SplitMode.ONLY_SELECTED,splitApps=setOf("fixture.exe"))
    private fun JsonObject.rules()=get("routing")!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
    private fun JsonObject.text(key:String)=(get(key) as? JsonPrimitive)?.content
    @Test fun projectionsUseFirstRealRoutePerNetworkAndNeverAnotherInbound() {
        val rules="""{"type":"field","network":"udp","outboundTag":"provider-B"},{"type":"field","network":["TCP","udp"],"outboundTag":"provider-A"},
        {"type":"field","inboundTag":["provider-special"],"outboundTag":"direct"}"""
        val original=build(rules,AppSettings())
        val result=build(rules,forced)
        for(field in listOf("process","domain")) {
            val overlay=result.rules().filter { field in it }
            assertEquals(listOf("tcp" to "provider-A","udp" to "provider-B"),overlay.map { it.text("network") to it.text("outboundTag") })
        }
        assertEquals(original.rules(),result.rules().takeLast(original.rules().size))
    }
    @Test fun noGeneralRuleUsesActualFirstOutboundNotAssumedProxy() {
        val result=build("""{"type":"field","inboundTag":["special"],"outboundTag":"provider-B"}""",forced)
        assertEquals("provider-A",result.rules().single { "domain" in it }.text("outboundTag"))
    }
    @Test fun balancerKeepsItsIdentityButUnprovenFallbackIsBlocked() {
        val general="""{"type":"field","network":"tcp,udp","balancerTag":"main"}"""
        fun withFallback(t:String)=build(general,forced,groups="""[{"tag":"main","selector":["provider-"],"fallbackTag":"$t"}]""")
        assertEquals("main",withFallback("provider-B").rules().single { "domain" in it }.text("balancerTag"))
        assertEquals("block",withFallback("direct").rules().single { "domain" in it }.text("outboundTag"))
    }
    @Test fun ambiguousMatchingRuleDoesNotSkipAheadOrTrustMisnamedBlock() {
        val general="""{"type":"field","network":"tcp,udp","outboundTag":"provider-A","balancerTag":"ambiguous"},
        {"type":"field","network":"tcp,udp","outboundTag":"provider-B"}"""
        val outs=defaultOut+""",{"tag":"block","protocol":"freedom"},{"tag":"ghostly-policy-deny","protocol":"dns"}"""
        val result=build(general,forced,outs)
        val name=result.rules().single { "domain" in it }.text("outboundTag")
        val ob=result["outbounds"]!!.jsonArray.map {it.jsonObject}.single {it.text("tag")==name}
        assertEquals("blackhole",ob.text("protocol"))
        assertTrue(build(general,AppSettings(),outs)["outbounds"]!!.jsonArray.none { it.jsonObject.text("tag")==name })
    }
    @Test fun invalidNetworksAndDuplicateStructuralKeysAreNotGeneral() {
        for(invalid in listOf("""{"network":"tcp, udp","outboundTag":"A"}""", """{"network":"tcp","Network":"udp","outboundTag":"A"}""",
            """{"network":[],"outboundTag":"A"}""")) {
            assertNull(firstGeneralNetworkRule(listOf(j(invalid),j("""{"network":"tcp","outboundTag":"next"}""")),"tcp"))
        }
        val rules=listOf(j("""{"sourcePort":"123","outboundTag":"special"}"""),j("""{"network":["TCP","UDP"],"outboundTag":"general"}"""))
        assertEquals("general",firstGeneralNetworkRule(rules,"tcp")?.text("outboundTag"))
    }
}
