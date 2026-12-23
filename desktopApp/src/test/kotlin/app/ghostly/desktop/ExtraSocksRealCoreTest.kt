package app.ghostly.desktop

import app.ghostly.core.model.*
import app.ghostly.core.vpn.Probe
import app.ghostly.core.xray.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import java.io.*
import java.net.*
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/** Offline acceptance: one explicitly provided bundled binary, no platform backend, OS proxy, TUN or network DNS. */
class ExtraSocksRealCoreTest {
    private val lo get()=ExtraSocksWire.loop
    private fun port()=ServerSocket(0,1,lo).use { it.localPort }
    private fun obj(s:String)=Json.parseToJsonElement(s).jsonObject
    private fun server(id:String,port:Int)=Server(id,"🇫🇮 "+id,"socks",outbound=obj("""
        {"tag":"proxy","protocol":"socks","settings":{"servers":[{"address":"127.0.0.1","port":$port}]}}
    """))
    /** A local protocol peer, not an unrestricted forwarding proxy: it ONLY answers with its marker. */
    private inner class Echo(val letter:String,val socks:Boolean=true):Closeable {
        val tcp=ServerSocket(0,8,lo);val port=tcp.localPort
        val udp=DatagramSocket(port,lo);val hits=AtomicInteger()
        val hold=java.util.concurrent.CountDownLatch(1)
        init {
            Thread.startVirtualThread {
                runCatching { while(!tcp.isClosed) {
                    val s=tcp.accept()
                    Thread.startVirtualThread {
                        runCatching { s.use {
                            val out=s.getOutputStream(); val bytes=DataInputStream(s.getInputStream())
                            if (socks) {
                                check(bytes.readUnsignedByte()==5);bytes.readNBytes(bytes.readUnsignedByte())
                                out.write(byteArrayOf(5,0))
                                val req=ExtraSocksWire.frame(s)
                                out.write(byteArrayOf(5,0,0,1,127,0,0,1,(port ushr 8).toByte(),port.toByte()))
                                if(req[1].toInt()==3) { while(bytes.read()!=-1) {} ;return@use }
                                check(req[1].toInt()==1)
                            }
                            val input=bytes.bufferedReader()
                            while(true) {
                                val line=input.readLine() ?: break
                                hits.incrementAndGet()
                                if(line.startsWith("GET ") || line.startsWith("HEAD ")) {
                                    while(!input.readLine().isNullOrEmpty()) {}
                                    if(" /hold " in line) {hold.countDown();while(input.read()!=-1) {};break}
                                    if(" /bad " in line) {out.write("HTTP/1.1 503 Service Unavailable\r\nConnection: close\r\n\r\n".encodeToByteArray());break}
                                    out.write("HTTP/1.1 204 No Content\r\nConnection: keep-alive\r\n\r\n".encodeToByteArray())
                                } else out.write(("$letter:"+line+"\n").encodeToByteArray())
                            }
                        } }
                    }
                } }
            }
            Thread.startVirtualThread {
                runCatching { while(!udp.isClosed) {
                    val p=DatagramPacket(ByteArray(4096),4096);udp.receive(p);hits.incrementAndGet()
                    val off=if(!socks) 0 else when(p.data[3].toInt()) {
                        1 -> 10;4 -> 22;3 -> 7+(p.data[4].toInt() and 255);else -> error("address")
                    }
                    val data=p.data.copyOfRange(0,off)+("$letter:"+p.data.decodeToString(off,p.length)).encodeToByteArray()
                    udp.send(DatagramPacket(data,data.size,p.socketAddress))
                } }
            }
        }
        override fun close(){tcp.close();udp.close()}
    }

    private fun front(port:Int, password:String?):Socket {
        val s=ExtraSocksWire.socket()
        try {
            s.connect(InetSocketAddress(lo,port),2_000);s.soTimeout=3_000
            val i=DataInputStream(s.getInputStream());val o=s.getOutputStream()
            if(password==null) {
                o.write(byteArrayOf(5,1,0));check(i.readUnsignedByte()==5 && i.readUnsignedByte()==0);return s
            }
            o.write(byteArrayOf(5,1,2))
            check(i.readUnsignedByte()==5 && i.readUnsignedByte()==2)
            val u="tester".encodeToByteArray();val p=password.encodeToByteArray()
            o.write(byteArrayOf(1,u.size.toByte())+u+byteArrayOf(p.size.toByte())+p)
            check(i.readUnsignedByte()==1 && i.readUnsignedByte()==0)
            return s
        } catch(t:Throwable) {s.close();throw t}
    }
    private fun req(cmd:Int,port:Int)=byteArrayOf(5,cmd.toByte(),0,1,127,0,0,1,(port ushr 8).toByte(),port.toByte())
    private fun request(s:Socket,cmd:Int,p:Int):ByteArray { s.getOutputStream().write(req(cmd,p));return ExtraSocksWire.frame(s) }
    private fun tell(s:Socket,word:String):String? {
        s.getOutputStream().write((word+"\n").encodeToByteArray())
        return s.getInputStream().bufferedReader().readLine()
    }

    @Test fun onePinnedCoreRoutesTcpUdpAndProbesAndRevokes()=runBlocking {
        val binary=System.getenv("GHOSTLY_TEST_XRAY")
        org.junit.Assume.assumeTrue("Set GHOSTLY_TEST_XRAY to the bundled Windows xray.exe",hostOs==HostOs.WINDOWS && !binary.isNullOrBlank())
        val exe=File(binary!!).canonicalFile;assertTrue(exe.isFile)

        val tmp=Files.createTempDirectory("ghostly-extra-socks-qa").toFile()
        val m=ExtraSocksManager()
        val childHolder=arrayOfNulls<Process>(1)
        try { Echo("A").use { a -> Echo("B").use { b -> Echo("M").use { main -> Echo("G",false).use { guard ->
            val used=mutableSetOf(a.port,b.port,main.port,guard.port)
            fun next()=generateSequence(::port).first { used.add(it) }
            val pm=next()
            val sa=server("a",a.port);val sb=server("b",b.port)
            val x=ExtraProxy(id="one",port=next(),auth=true,user="tester",pass="fixture-password",profileId="fixture",serverName=sa.name,
                mode=ExtraProxyMode.FAILOVER,autoCountry="🇫🇮",autoKind=ExtraProxyKind("socks","tcp","none","",false,false),autoCandidates=listOf(sa,sb))
            val y=x.copy(id="two",port=next(),auth=false,user="",pass="")
            val base=obj("""{"log":{"loglevel":"none"},"inbounds":[{"tag":"main-in","listen":"127.0.0.1","port":$pm,
                "protocol":"socks","settings":{"auth":"noauth"}}],"outbounds":[{"tag":"guard","protocol":"freedom"},
                {"tag":"main-peer","protocol":"socks","settings":{"servers":[{"address":"127.0.0.1","port":${main.port}}]}}],
                "routing":{"domainStrategy":"AsIs","rules":[{"type":"field","inboundTag":["main-in"],"outboundTag":"main-peer"},
                {"type":"field","network":"tcp,udp","outboundTag":"guard"}]}}""")
            val cfg=AppSettings(extraProxies=listOf(x,y))
            val plan=m.prepare(base,cfg)!!
            try {
                assertTrue(plan.hasRoutes)
                val p=ProcessBuilder(exe.absolutePath,"run","-c","stdin:").directory(tmp)
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
                childHolder[0]=p
                p.outputStream.bufferedWriter().use { it.write(plan.config.toString()) }
                assertTrue(DesktopXrayBackend.waitForPort(plan.port,5_000){p.isAlive})
                m.start(plan,p)
                ExtraSocksWire.socket().use { msock ->
                msock.connect(InetSocketAddress(lo,pm));msock.soTimeout=3_000
                msock.getOutputStream().write(byteArrayOf(5,1,0))
                assertContentEquals(byteArrayOf(5,0),msock.getInputStream().readNBytes(2))
                assertEquals(0,request(msock,1,guard.port)[1].toInt())
                assertEquals("M:before",tell(msock,"before"))
                val g=m.session.value!!.generation
                val ids=setOf("a","b")
                val password=x.pass
                assertFails {front(x.port,"bad").close()}
                front(x.port,password).use {assertNotEquals(0,request(it,1,guard.port)[1].toInt())}
                assertTrue(m.restrict(g,"one",1,ids));assertTrue(m.restrict(g,"two",1,ids))
                assertTrue(m.select(g,"one",1,"a"));assertTrue(m.select(g,"two",1,"b"))
                val nonce=UUID.randomUUID().toString()
                val aBefore=a.hits.get();val bBefore=b.hits.get()
                val ms=m.probe(g,"one",1,"b","http://127.0.0.1:${guard.port}/probe"); assertTrue(ms>0,"probe=$ms A=${a.hits} B=${b.hits} G=${guard.hits}")
                assertEquals(aBefore,a.hits.get());assertTrue(b.hits.get()>bBefore)
                assertEquals(-1L,m.probe(g,"one",1,"b","http://127.0.0.1:${guard.port}/bad"))
                val heldProbe=async(Dispatchers.IO) { m.probe(g,"one",1,"b","http://127.0.0.1:${guard.port}/hold") }
                assertTrue(b.hold.await(2,TimeUnit.SECONDS))
                withTimeout(1_000){heldProbe.cancelAndJoin()}
                front(x.port,password).use { old ->
                    assertEquals(0,request(old,1,guard.port)[1].toInt());assertEquals("A:"+nonce,tell(old,nonce))
                    front(y.port,null).use { second ->
                        assertEquals(0,request(second,1,guard.port)[1].toInt());assertEquals("B:"+nonce,tell(second,nonce))
                    }
                    assertTrue(m.select(g,"one",1,"b"))
                    assertEquals("A:"+nonce,tell(old,nonce)) // Switching changes only NEW flows.
                    for (fp in listOf(x.port,y.port)) front(fp,if(fp==x.port) password else null).use { s ->
                        assertEquals(0,request(s,1,guard.port)[1].toInt());assertEquals("B:"+nonce,tell(s,nonce))
                    }
                    front(x.port,password).use { half ->
                        assertEquals(0,request(half,1,guard.port)[1].toInt())
                        half.getOutputStream().write((nonce+"\n").encodeToByteArray());half.shutdownOutput()
                        assertEquals("B:"+nonce,half.getInputStream().bufferedReader().readLine())
                    }
                    assertTrue(m.restrict(g,"one",2,setOf("b")))
                    assertFalse(m.select(g,"one",1,"a"))
                    assertTrue(runCatching { tell(old,nonce) }.getOrNull()==null)
                }
                DatagramSocket(0,lo).use { udp ->
                    udp.soTimeout=2_000
                    front(x.port,password).use { ctrl ->
                        val reply=request(ctrl,3,udp.localPort);assertEquals(0,reply[1].toInt());assertTrue(ExtraSocksWire.udpLocal(reply,true))
                        val relay=((reply[8].toInt() and 255) shl 8) or (reply[9].toInt() and 255)
                        val packet=byteArrayOf(0,0,0,1,127,0,0,1,(guard.port ushr 8).toByte(),guard.port.toByte())+nonce.encodeToByteArray()
                        fun send()=udp.send(DatagramPacket(packet,packet.size,lo,relay))
                        send()
                        val res=DatagramPacket(ByteArray(1024),1024);udp.receive(res)
                        assertTrue(res.data.copyOfRange(0,res.length).decodeToString().endsWith("B:"+nonce))
                        ctrl.close()
                        // TCP control closure ends the UDP association; no new use of that relay.
                        Thread.sleep(200);udp.soTimeout=350;send()
                        assertFailsWith<SocketTimeoutException> {udp.receive(res)}
                    }
                }
                assertEquals(0,guard.hits.get())
                assertEquals(Probe.UNAVAILABLE,m.probe(g,"one",1,"a","http://127.0.0.1:${guard.port}/"))
                assertEquals("M:after",tell(msock,"after"));assertTrue(p.isAlive)
                p.destroyForcibly();assertTrue(p.waitFor(4,TimeUnit.SECONDS))
                withTimeout(3_000){m.session.first { it==null }}
                assertFalse(m.select(g,"one",2,"b"));assertFails {front(x.port,password).close()}
                m.prepare(base,cfg)!!.use { fresh ->
                    assertEquals(setOf(x.port,y.port),fresh.fronts.values.map { it.listener.localPort }.toSet())
                    assertNotEquals(plan.fronts[x.id]!!.routes["a"]!!.password,fresh.fronts[x.id]!!.routes["a"]!!.password)
                }
                }
            } finally {plan.close()}
        } } } } } finally {
            m.close();childHolder[0]?.let { if(it.isAlive) it.destroyForcibly();it.waitFor(3,TimeUnit.SECONDS) }
            tmp.delete()
        }
        Unit
    }
}
