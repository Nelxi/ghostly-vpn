package app.ghostly.desktop

import app.ghostly.core.model.*
import app.ghostly.core.vpn.*
import app.ghostly.core.xray.*
import kotlinx.serialization.json.*
import java.net.ServerSocket
import kotlin.test.*

class ExtraSocksPreparationTest {
    private fun j(s:String)=Json.parseToJsonElement(s).jsonObject
    private val dial=j("""{"tag":"proxy","protocol":"vless","settings":{"vnext":[{"address":"entry.invalid","port":443}]}}""")
    private val dns=j("""{"hosts":{"entry.invalid":["192.0.2.1","192.0.2.2"]}}""")
    private val s=Server("a","🇫🇮 A","vless",config=buildJsonObject {put("outbounds",JsonArray(listOf(dial)));put("dns",dns)})
    private val x=ExtraProxy("one",port=15123,profileId="p",autoCountry="🇫🇮",autoKind=ExtraProxyKind("vless","tcp","none","",false,false),mode=ExtraProxyMode.FAILOVER,autoCandidates=listOf(s))
    private val base=j("""{"inbounds":[],"outbounds":[{"tag":"block","protocol":"freedom"}],"routing":{"rules":[{"network":"tcp,udp","outboundTag":"block"}]}}""")
    private val active=JsonObject(base+("dns" to dns))
    @Test fun noManualOrForeignCandidateCanBeCoercedIntoAuto() {
        val ingress=Ingress.Proxy(LocalProxy(11001,11002),0)
        val mistaken=x.copy(outbound=dial)
        assertTrue(XrayConfigBuilder.extraProxies(AppSettings(extraProxies=listOf(mistaken)),ingress).isEmpty())
        assertEquals(1,XrayConfigBuilder.extraProxies(AppSettings(extraProxies=listOf(mistaken.copy(mode=ExtraProxyMode.MANUAL))),ingress).size)
        assertNull(ExtraSocksManager().prepare(active,AppSettings()))
        assertNull(ExtraSocksRoutes.project(x,s,base))
        assertNotNull(ExtraSocksRoutes.project(x,s,active))
        assertNull(ExtraSocksRoutes.project(x,s.copy(name="🇵🇱 A"),active))
        val dep=JsonObject(dial+("proxySettings" to j("""{"tag":"dependency"}""")))
        assertNull(ExtraSocksRoutes.project(x,s.copy(config=null,outbound=dep),active))
    }
    @Test fun unrecognisedUserNeverFallsIntoMainRouting() {
        val route=ExtraSocksRoute(s,dial,"qa-route","random-account","fixture-password")
        val cfg=ExtraSocksRoutes.install(active,13240,"qa",listOf(route))!!
        val rt=cfg["routing"]!!.jsonObject["rules"]!!.jsonArray
        assertEquals(listOf("qa-in"),rt.first().jsonObject["inboundTag"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("random-account",rt.first().jsonObject["user"]!!.jsonArray.single().jsonPrimitive.content)
        assertEquals("qa-deny",rt[1].jsonObject["outboundTag"]!!.jsonPrimitive.content)
        assertEquals("blackhole",cfg["outbounds"]!!.jsonArray.last().jsonObject["protocol"]!!.jsonPrimitive.content)
        assertEquals(active["routing"]!!.jsonObject["rules"]!!.jsonArray.single(),rt[2])
        assertNull(cfg["api"])
    }
    @Test fun invalidSettingsAndBusyListenerNeverFallBackToNoAuth() {
        if(hostOs!=HostOs.WINDOWS) return
        val m=ExtraSocksManager()
        ServerSocket(0,1,ExtraSocksWire.loop).use { held ->
            fun reason(v:ExtraProxy,settings:AppSettings=AppSettings()) = m.prepare(active,settings.copy(extraProxies=listOf(v)))!!.use {
                assertTrue(it.fronts.isEmpty());assertEquals(active,it.config);it.unavailable[v.id]
            }
            assertEquals(ExtraSocksReason.PORT_BUSY,reason(x.copy(port=held.localPort)))
            assertEquals(ExtraSocksReason.INVALID_AUTH,reason(x.copy(auth=true,user="valid",pass="")))
            assertEquals(ExtraSocksReason.INVALID_AUTH,reason(x.copy(auth=true,user="valid",pass="a".repeat(256))))
            assertEquals(ExtraSocksReason.LOOPBACK_ONLY,reason(x,AppSettings(allowLan=true)))
            assertEquals(ExtraSocksReason.SOCKS_ONLY,reason(x.copy(type=ExtraProxyType.HTTP)))
        }
    }
}
