package app.ghostly.desktop

import app.ghostly.core.mihomo.*
import app.ghostly.core.model.*
import app.ghostly.core.vpn.Probe
import java.io.*
import java.net.*
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

class MihomoExactProbeTest {
    private class HttpHop(private val getStatus: Int, private val headStatus: Int): AutoCloseable {
        private val socket = ServerSocket(0,20,InetAddress.getByName("127.0.0.1"))
        val port = socket.localPort
        val methods = java.util.concurrent.CopyOnWriteArrayList<String>()
        init { thread(isDaemon=true) {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                thread(isDaemon=true) { runCatching { client.use { peer ->
                    val input = peer.getInputStream().bufferedReader(Charsets.US_ASCII)
                    val output = peer.getOutputStream()
                    peer.soTimeout = 4000
                    while (true) {
                        val line = input.readLine() ?: break
                        val method = line.substringBefore(' ')
                        while (true) { val h = input.readLine() ?: return@use; if (h.isEmpty()) break }
                        when(method) {
                            "CONNECT" -> output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                            else -> {
                                methods.add(method)
                                val status = if (method == "HEAD") headStatus else getStatus
                                output.write("HTTP/1.1 $status Answer\r\nContent-Length: 0\r\n\r\n".toByteArray())
                            }
                        }
                        output.flush()
                    }
                } } }
            }
        } }
        override fun close() = socket.close()
    }

    private fun row(name: String, port: Int) = Server(name,name,"http",host="127.0.0.1",port=port,mihomo=buildJsonObject {
        put("name",name);put("server","127.0.0.1");put("type","http");put("port",port)
    })
    private fun config(rows: List<Server>, ctl: Int, secret: String) = buildJsonObject {
        put("mode","direct"); put("log-level","silent"); put("geo-auto-update",false)
        put("external-controller","127.0.0.1:$ctl"); put("secret",secret); put("unified-delay",true)
        put("proxies", JsonArray(rows.map { it.mihomo!! }))
        putJsonArray("proxy-groups") { add(buildJsonObject { put("name","Public");put("type","select");putJsonArray("proxies"){ add(rows.first().name);add("REJECT") } }) }
        putJsonArray("rules") { add("MATCH,DIRECT") }
        putJsonObject("dns") { put("enable",false) }; putJsonObject("profile"){ put("store-selected",false) }
    }
    @Test fun smallFixedNumberOfAuthenticatedLanesAndNoRuleRewrite() {
        val rows=(1..30).map { row("row-$it",11000+it) }
        val original=config(rows,30987,"fixture")
        val plan=MihomoProbeChannels.prepare(original,rows)
        assertEquals(2,plan.config["listeners"]!!.jsonArray.size)
        assertEquals(original["rules"],plan.config["rules"])
        assertEquals(original["mode"],plan.config["mode"])
        assertEquals(original["proxy-groups"]!!.jsonArray.first(),plan.config["proxy-groups"]!!.jsonArray.first())
        plan.config["listeners"]!!.jsonArray.map { it.jsonObject }.forEach { l ->
            assertEquals("127.0.0.1",l["listen"]!!.jsonPrimitive.content)
            assertFalse(l["udp"]!!.jsonPrimitive.boolean); assertTrue(l["users"]!!.jsonArray.isNotEmpty())
        }
        assertFalse(plan.owns(rows[0].copy(port=42)))
        val dup=MihomoProbeChannels.prepare(original,listOf(rows[0],rows[0]))
        assertTrue(dup.names.isEmpty())
        assertFalse("DIRECT" in plan.names)
    }
    @Test fun previewKeepsStaticDependenciesHostPinsAndRejectsUnsupportedDynamicPolicies() {
        val inner = row("inner", 12301)
        val outer0 = row("outer", 12302)
        val outer = outer0.copy(mihomo = JsonObject(outer0.mihomo!! + ("dialer-proxy" to JsonPrimitive(inner.name))))
        val all = listOf(inner,outer)
        val provided = JsonObject(config(all,30999,"fixture") + ("hosts" to buildJsonObject { put("inside.invalid","::1") }))
        val profile = Profile("p","P",servers=all,mihomo=provided)
        val plan = assertNotNull(MihomoProbeChannels.preview(profile,listOf(outer),AppSettings(),30998,"fixture"))
        assertTrue(plan.channels.owns(outer)); assertFalse(plan.channels.owns(inner))
        assertEquals(setOf("inner","outer"),plan.channels.config["proxies"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }.toSet())
        assertEquals(provided["hosts"], plan.channels.config["hosts"])
        val dynamic = profile.copy(mihomo=JsonObject(provided + ("proxy-providers" to buildJsonObject { putJsonObject("dynamic") {} })))
        assertNull(MihomoProbeChannels.preview(dynamic,all,AppSettings(),30998,"fixture"))
    }

    @Test fun packagedCoreMeasuresRealGetAndHeadThroughOnlyItsNamedProxy() = runPackaged(false)
    @Test fun packagedCoreMeasuresPlainLinksThroughItsFileProviderWithoutConnecting() = runPackaged(true)

    private fun runPackaged(fileProvider: Boolean) = runBlocking {
        val exe = listOfNotNull(System.getenv("GHOSTLY_TEST_MIHOMO")?.let(::File),
            System.getenv("LOCALAPPDATA")?.let { File(it,"Programs/Ghostly/app/resources/prizrak-core.exe") })
            .firstOrNull { it.isFile } ?: run { org.junit.Assume.assumeTrue("packaged Mihomo fixture unavailable",false);return@runBlocking }
        val dir=Files.createTempDirectory("ghostly-mihomo-latency-test-").toFile()
        val previous=Probe.method
        try {
            HttpHop(204,503).use { a -> HttpHop(503,204).use { b -> HttpHop(200,200).use { trap ->
                val rows=listOf(row("A",a.port),row("B",b.port)).map { s ->
                    if (fileProvider) s.copy(mihomo=null,link="http://127.0.0.1:${s.port}/#${s.name}") else s
                }
                val controller=ServerSocket(0,1,InetAddress.getByName("127.0.0.1")).use { it.localPort }
                val secret=UUID.randomUUID().toString()
                val plan = if (fileProvider) {
                    val profile = Profile("p", "Links", servers=rows)
                    val preview = assertNotNull(MihomoProbeChannels.preview(profile, rows,
                        AppSettings(core=CoreType.MIHOMO,routingMode=RoutingMode.GLOBAL), controller, secret))
                    File(dir, MihomoConfigBuilder.LINKS_FILE).writeText(assertNotNull(preview.links))
                    preview.channels
                } else MihomoProbeChannels.prepare(config(rows,controller,secret),rows)
                val cfg=File(dir,"config.yaml").apply { writeText(plan.config.toString()) }
                val process=ProcessBuilder(exe.absolutePath,"-d",dir.absolutePath,"-f",cfg.absolutePath)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
                val api=MihomoApi(controller,secret,plan)
                try {
                    withTimeout(7000) { while(!api.ready()) { assertTrue(process.isAlive);delay(50) } }
                    val url="http://127.0.0.1:${trap.port}/health"
                    Probe.method=PingMethod.PROXY_GET
                    assertTrue(api.delay(rows[0],url)>0)
                    assertTrue(api.delay(rows[1],url)<0)
                    assertTrue(a.methods.isNotEmpty() && a.methods.all{ it=="GET" })
                    Probe.method=PingMethod.PROXY_HEAD
                    assertTrue(api.delay(rows[0],url)<0)
                    assertTrue(api.delay(rows[1],url)>0)
                    assertTrue("HEAD" in a.methods && "HEAD" in b.methods)
                    assertEquals(Probe.UNAVAILABLE, api.delay(rows[0].copy(port=1111),url))
                    assertTrue(trap.methods.isEmpty(),"The unrelated direct path must receive no HTTP requests")
                    if (!fileProvider) assertEquals("A",api.groups().single { it.name=="Public" }.now)
                    val global = api.groups(includeGlobal=true).single { it.name == "GLOBAL" }
                    assertEquals("DIRECT", global.now)
                    assertTrue(global.members.none { it in plan.privateGroups })
                } finally {
                    api.close();process.destroyForcibly();process.waitFor(3,TimeUnit.SECONDS)
                }
            } } }
        } finally {
            Probe.method=previous
            // Only temporary fixture files, no user configs.
            dir.listFiles()?.filter { it.isFile }?.forEach { it.delete() };dir.delete()
        }
    }
}
