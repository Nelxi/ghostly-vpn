package app.ghostly.core

import app.ghostly.core.model.AppSettings
import app.ghostly.core.sub.SubscriptionParser
import app.ghostly.core.xray.Ingress
import app.ghostly.core.xray.XrayConfigBuilder
import kotlinx.serialization.json.*
import kotlin.test.*

class PinnedRouteHealthTest {
    private fun build(routes: String, fallback: String = "node-a"): JsonObject {
        val profile = """[{"remarks":"Auto","outbounds":[
            {"tag":"direct","protocol":"freedom"},{"tag":"node-a","protocol":"vless"},{"tag":"node-b","protocol":"vless"}],
            "routing":{"rules":[$routes],"balancers":[
            {"tag":"first","selector":["node-a"],"fallbackTag":"$fallback"},
            {"tag":"late","selector":["node-b"],"fallbackTag":"node-b"}]}}]"""
        val parsed = SubscriptionParser.parse(profile, emptyMap(), "synthetic").servers.single()
        return XrayConfigBuilder.build(parsed, AppSettings(directDomains = listOf("probe.invalid")),
            Ingress.TunFd(1500, appPort = 12344, probePort = 12345))
    }
    private val tcp = """{"type":"field","network":"tcp","balancerTag":"first"}"""
    @Test fun activeProbePinsGroupRatherThanLastUdpHintOrUserSplit() {
        val cfg = build("""$tcp,{"type":"field","network":"udp","balancerTag":"late"}""")
        assertEquals(12345, XrayConfigBuilder.installedProbePort(cfg))
        val rules = cfg.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val pin = rules.first()
        assertEquals("probe-in", pin.getValue("inboundTag").jsonArray.single().jsonPrimitive.content)
        assertEquals("first", pin.getValue("balancerTag").jsonPrimitive.content)
        assertTrue(rules.drop(1).any { it["outboundTag"]?.jsonPrimitive?.content == "direct" &&
            it["domain"].toString().contains("probe.invalid") })
    }
    @Test fun ambiguousOrDirectFallbackHasNoHealthListener() {
        for (cfg in listOf(build("""{"network":"tcp","outboundTag":"direct"},$tcp"""),
                           build(tcp, "direct"), build(tcp, "not-present"))) {
            assertNull(XrayConfigBuilder.installedProbePort(cfg))
            assertTrue(cfg.getValue("inbounds").jsonArray.any { it.jsonObject["port"]?.jsonPrimitive?.intOrNull == 12344 })
        }
    }
}
