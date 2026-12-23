package app.ghostly.desktop

import app.ghostly.core.model.AppSettings
import app.ghostly.core.model.Server
import app.ghostly.core.xray.Ingress
import app.ghostly.core.xray.LocalProxy
import app.ghostly.core.xray.XrayConfigBuilder
import kotlinx.serialization.json.*
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** A single synthetic data request, answered by a loopback-only fake SOCKS peer. Neither peer can forward. */
class ForcedTunnelRoutingCoreTest {
    private val lo get() = ExtraSocksWire.loop

    private inner class Peer(private val mark: Int) : Closeable {
        private val ss = ServerSocket(0, 4, lo)
        val port = ss.localPort
        init {
            Thread.startVirtualThread {
                runCatching { while (!ss.isClosed) {
                    ss.accept().use { socket ->
                        socket.soTimeout = 2_500
                        val i = DataInputStream(socket.getInputStream())
                        val o = socket.getOutputStream()
                        check(i.readUnsignedByte() == 5); i.readNBytes(i.readUnsignedByte())
                        o.write(byteArrayOf(5, 0))
                        check(ExtraSocksWire.frame(socket)[1] == 1.toByte())
                        o.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0))
                        check(i.readUnsignedByte() == 42)
                        o.write(mark)
                    }
                } }
            }
        }
        override fun close() = ss.close()
    }

    @Test fun forcedDomainUsesPrimaryPeerInsteadOfAnUnrelatedInboundException() {
        val binary = System.getenv("GHOSTLY_TEST_XRAY")
        org.junit.Assume.assumeTrue("Set GHOSTLY_TEST_XRAY to the bundled Windows xray.exe",
            hostOs == HostOs.WINDOWS && !binary.isNullOrBlank())
        val exe = File(binary!!).canonicalFile
        val tmp = Files.createTempDirectory("ghostly-forced-routing-qa").toFile()
        try {
            Peer(65).use { primary -> Peer(66).use { special ->
                val reserved = mutableSetOf(primary.port, special.port)
                fun port() = generateSequence { ServerSocket(0, 1, lo).use { it.localPort } }.first { reserved.add(it) }
                val ingress = Ingress.Proxy(LocalProxy(port(), port()), 0)
                val provider = Json.parseToJsonElement("""{"log":{"loglevel":"none"},"dns":{"servers":["127.0.0.1"]},
                    "outbounds":[{"tag":"provider-primary","protocol":"socks","settings":{"servers":[{"address":"127.0.0.1","port":${primary.port}}]}},
                    {"tag":"provider-special","protocol":"socks","settings":{"servers":[{"address":"127.0.0.1","port":${special.port}}]}}],
                    "routing":{"domainStrategy":"AsIs","rules":[{"type":"field","network":"tcp,udp","outboundTag":"provider-primary"},
                    {"type":"field","inboundTag":["other-inbound"],"outboundTag":"provider-special"}]}}""").jsonObject
                val host = "fixture.invalid"
                val cfg = XrayConfigBuilder.build(Server("test","Local synthetic","socks",config=provider),
                    AppSettings(sniffing=false, logLevel="none", proxyDomains=listOf(host)), ingress)
                val p = ProcessBuilder(exe.absolutePath,"run","-c","stdin:").directory(tmp)
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
                try {
                    p.outputStream.bufferedWriter().use { it.write(cfg.toString()) }
                    assertTrue(DesktopXrayBackend.waitForPort(ingress.proxy.socksPort,5_000) { p.isAlive })
                    ExtraSocksWire.socket().use { socket ->
                        socket.soTimeout=2_500; socket.connect(InetSocketAddress(lo,ingress.proxy.socksPort))
                        val i=DataInputStream(socket.getInputStream());val o=socket.getOutputStream()
                        o.write(byteArrayOf(5,1,0));assertEquals(5,i.readUnsignedByte());assertEquals(0,i.readUnsignedByte())
                        ExtraSocksWire.connectTo(socket,host,8080)
                        o.write(42)
                        assertEquals(65,i.readUnsignedByte(),"Explicit user routing must use the same general tunnel peer, not the unrelated inbound's peer.")
                    }
                } finally { p.destroyForcibly();p.waitFor(3,TimeUnit.SECONDS) }
            } }
        } finally { tmp.delete() }
    }
}
