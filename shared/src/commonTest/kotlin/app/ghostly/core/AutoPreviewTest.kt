package app.ghostly.core

import app.ghostly.core.sub.SubscriptionParser
import app.ghostly.core.xray.XrayConfigBuilder
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AutoPreviewTest {
    private val fixture = """
        {"remarks":"Auto","inbounds":[{"protocol":"tun"}],"api":{"tag":"foreign"},
         "outbounds":[
            {"tag":"lte","protocol":"hysteria","settings":{"version":2,"address":"lte.invalid","port":443}},
            {"tag":"main-a","protocol":"vless","meta":{"name":"main"}},
            {"tag":"direct","protocol":"freedom"},
            {"tag":"loop","protocol":"loopback","settings":{"inboundTag":"reserve"}}],
         "routing":{"rules":[
            {"type":"field","inboundTag":["reserve"],"balancerTag":"backup"},
            {"type":"field","domain":["example.org"],"outboundTag":"direct"},
            {"type":"field","network":"tcp,udp","balancerTag":"best"},
            {"type":"field","network":"tcp,udp","balancerTag":"compat"}],
            "balancers":[
                {"tag":"best","selector":["main-"],"strategy":{"type":"leastLoad","settings":{
                    "expected":1,"costs":[{"match":"main-a","value":0.45}]}},"fallbackTag":"loop"},
                {"tag":"backup","selector":["lte"],"strategy":{"type":"leastPing"},"fallbackTag":"lte"},
                {"tag":"compat","selector":["main-"],"strategy":{"type":"leastPing"},"fallbackTag":"main-a"}]},
         "burstObservatory":{"subjectSelector":["main-","lte"],"pingConfig":{
            "destination":"http://cp.cloudflare.com/generate_204","timeout":"2s","sampling":2,"interval":"45s"}}}
    """.trimIndent()

    private fun server(json: String) = SubscriptionParser.parse(json, emptyMap(), "test").servers.single()

    @Test
    fun ownedProbeAndTerminalBlockCanMeasureAManualGroupWithoutDirectFallback() {
        val manual = fixture.replace("http://cp.cloudflare.com/generate_204", "https://ghostlyvpn.com/route-check/v1")
            .replace("\"protocol\":\"loopback\"", "\"protocol\":\"blackhole\"")
        val preview = assertNotNull(XrayConfigBuilder.buildAutoPreview(server(manual)))
        assertEquals(listOf("main-a", "loop"), preview.config.getValue("outbounds").jsonArray.map {
            it.jsonObject.getValue("tag").jsonPrimitive.content
        })
        assertNull(XrayConfigBuilder.buildAutoPreview(server(manual.replace("\"protocol\":\"blackhole\"", "\"protocol\":\"freedom\""))))
    }

    @Test
    fun isolatedPreviewUsesRealBalancerAndLoopbackInsteadOfFirstServerOrHint() {
        val auto = server(fixture)
        assertTrue(auto.isAuto)
        assertNull(XrayConfigBuilder.buildPing(auto))
        val preview = assertNotNull(XrayConfigBuilder.buildAutoPreview(auto))
        assertTrue(preview.warmupMs in 2001L..3000L)
        val route = preview.config.getValue("routing").jsonObject
        val rules = route.getValue("rules").jsonArray.map { it.jsonObject }
        assertEquals(listOf("best", "backup"), rules.map { it.getValue("balancerTag").jsonPrimitive.content })
        assertEquals(listOf(preview.inboundTag, "reserve"), rules.map { it.getValue("inboundTag").jsonArray.single().jsonPrimitive.content })
        val original = auto.config!!.getValue("routing").jsonObject.getValue("balancers").jsonArray
        assertEquals(original.take(2), route.getValue("balancers").jsonArray.toList())
        assertNull(preview.config["inbounds"])
        assertNull(preview.config["api"])
        val outbounds = preview.config.getValue("outbounds").jsonArray.map { it.jsonObject }
        assertTrue(outbounds.none { "meta" in it || it["protocol"]?.jsonPrimitive?.content == "freedom" })
        assertEquals(3, outbounds.size)
    }

    @Test
    fun invalidOrUnboundedGroupsDoNotProbeAnArbitraryOutbound() {
        for ((key, replacement) in listOf(
            "\"fallbackTag\":\"lte\"" to "\"fallbackTag\":\"loop\"",
            "\"fallbackTag\":\"loop\"" to "\"fallbackTag\":\"direct\"",
            "\"fallbackTag\":\"loop\"" to "\"fallbackTag\":\"missing\"",
            "\"balancerTag\":\"best\"" to "\"outboundTag\":\"direct\"",
            "\"main-\",\"lte\"" to "\"lte\"",
            "\"2s\"" to "\"10s\"",
            "cp.cloudflare.com" to "invalid.example",
            "\"45s\"" to "\"999999h\"",
            "\"protocol\":\"vless\"" to "\"protocol\":\"vless\",\"Protocol\":\"freedom\"",
            "\"fallbackTag\":\"loop\"" to "\"fallbackTag\":\"loop\",\"FallbackTag\":\"direct\"",
            "\"type\":\"leastLoad\"" to "\"type\":\"random\"",
        )) {
            assertTrue(key in fixture)
            assertNull(XrayConfigBuilder.buildAutoPreview(server(fixture.replace(key, replacement))), key)
        }
    }
}
