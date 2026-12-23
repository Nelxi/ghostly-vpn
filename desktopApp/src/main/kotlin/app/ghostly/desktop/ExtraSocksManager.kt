package app.ghostly.desktop

import app.ghostly.core.model.*
import app.ghostly.core.vpn.*
import app.ghostly.core.xray.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.*
import java.io.Closeable
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import kotlin.coroutines.resume

internal class ExtraSocksManager : ExtraSocksControl, Closeable {
    private val state=MutableStateFlow<ExtraSocksSession?>(null)
    override val session=state.asStateFlow()
    private var seq=0L
    private var live: Run?=null
    private val random by lazy { SecureRandom() }
    private fun token()=Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(24).also(random::nextBytes))

    class Front(val x:ExtraProxy,val listener:ServerSocket,val routes:Map<String,ExtraSocksRoute>) {
        var revision=Long.MIN_VALUE
        var allowed:Set<String> = emptySet()
        var winner:String?=null
        val flows=mutableSetOf<Flow>()
    }
    class Flow(val client:Socket?,val core:Socket) {
        var id:String?=null
        fun close() { ExtraSocksWire.close(client);ExtraSocksWire.close(core) }
    }
    class Plan(val config:JsonObject,val port:Int,val fronts:Map<String,Front>,val unavailable:Map<String,ExtraSocksReason>):Closeable {
        val hasRoutes get()=fronts.values.any { it.routes.isNotEmpty() }
        fun redact(line:String):String {
            // Access/debug output can include internal route usernames. Drop the whole line in that case.
            return if ("gxuser-" in line || "gxpass-" in line) "[extra SOCKS route]" else line
        }
        override fun close() { fronts.values.forEach { runCatching { it.listener.close() } } }
    }
    private class Run(val generation:Long,val plan:Plan,val child:Process) {
        val io=Executors.newVirtualThreadPerTaskExecutor()
        val limit=Semaphore(512)
    }

    /** Reserve user ports before starting the child. No work or sockets on manual/default settings. */
    fun prepare(base:JsonObject,settings:AppSettings,disabled:Boolean=false):Plan? {
        val requests=settings.extraProxies.filter { it.enabled && it.mode==ExtraProxyMode.FAILOVER }
        if(requests.isEmpty() || hostOs!=HostOs.WINDOWS) return null
        val ports=(base["inbounds"] as? JsonArray).orEmpty().mapNotNull { ((it as? JsonObject)?.get("port") as? JsonPrimitive)?.intOrNull }.toMutableSet()
        val denied=mutableMapOf<String,ExtraSocksReason>()
        val fronts=mutableMapOf<String,Front>()
        val prefix="gx-"+token()
        var number=0
        try {
            for(x in requests) {
                val why=when {
                    x.id.isBlank() || requests.count { it.id==x.id }!=1 -> ExtraSocksReason.UNSUPPORTED_CONFIG
                    x.type!=ExtraProxyType.SOCKS -> ExtraSocksReason.SOCKS_ONLY
                    settings.allowLan -> ExtraSocksReason.LOOPBACK_ONLY
                    x.profileId.isNullOrBlank() -> ExtraSocksReason.SELECT_SERVER
                    x.autoCountry.isNullOrBlank() -> ExtraSocksReason.UNKNOWN_COUNTRY
                    x.auth && (x.user.isBlank() || x.pass.isBlank() || x.user.encodeToByteArray().size !in 1..255 || x.pass.encodeToByteArray().size !in 1..255) -> ExtraSocksReason.INVALID_AUTH
                    x.port !in 1024..65535 -> ExtraSocksReason.INVALID_PORT
                    x.port in ports -> ExtraSocksReason.PORT_BUSY
                    disabled || settings.fragment || x.autoKind==null -> ExtraSocksReason.UNSUPPORTED_CONFIG
                    else -> null
                }
                if(why!=null){denied[x.id]=why;continue}
                val routes=mutableMapOf<String,ExtraSocksRoute>()
                val counts=x.autoCandidates.groupingBy { it.id }.eachCount()
                for(s in x.autoCandidates) {
                    if(s.id.isBlank() || counts[s.id]!=1) continue
                    val ob=runCatching { ExtraSocksRoutes.project(x,s,base) }.getOrNull() ?: continue
                    routes[s.id]=ExtraSocksRoute(s,ob,prefix+"-"+(++number),"gxuser-"+token(),"gxpass-"+token())
                }
                if(routes.isEmpty() && x.autoCandidates.isNotEmpty()) {denied[x.id]=ExtraSocksReason.UNSUPPORTED_CONFIG;continue}
                val ss=ServerSocket()
                try { ss.reuseAddress=false; ss.bind(InetSocketAddress(ExtraSocksWire.loop,x.port),64) }
                catch (_:java.io.IOException) { ss.close();denied[x.id]=ExtraSocksReason.PORT_BUSY;continue }
                ports+=x.port
                fronts[x.id]=Front(x,ss,routes)
            }
            val all=fronts.values.flatMap { it.routes.values }
            val hidden=if(all.isEmpty()) 0 else generateSequence { ServerSocket(0,1,ExtraSocksWire.loop).use { it.localPort } }.first { it !in ports }
            val cfg=ExtraSocksRoutes.install(base,hidden,prefix,all)
            if(cfg==null) {
                fronts.values.forEach { it.listener.close();denied[it.x.id]=ExtraSocksReason.UNSUPPORTED_CONFIG }
                return Plan(base,0,emptyMap(),denied)
            }
            return Plan(cfg,hidden,fronts,denied)
        } catch(t:Throwable) { fronts.values.forEach { runCatching { it.listener.close() } };throw t }
    }

    @Synchronized fun start(p:Plan?,child:Process) {
        close()
        if(p==null) return
        val accepted = if (!p.hasRoutes || ownsHidden(p.port,child)) p else {
            p.close()
            Plan(p.config,0,emptyMap(),p.unavailable + p.fronts.keys.associateWith { ExtraSocksReason.UNSUPPORTED_CONFIG })
        }
        val r=Run(++seq,accepted,child)
        live=r
        for(f in accepted.fronts.values) r.io.execute {
            try {
                while(!f.listener.isClosed) {
                    val c=f.listener.accept()
                    val flow=Flow(c,ExtraSocksWire.socket())
                    synchronized(this) {
                        if(live!==r || !child.isAlive || !r.limit.tryAcquire()) flow.close()
                        else {
                            f.flows+=flow
                            r.io.execute { try { serve(r,f,flow) } catch (_:Exception) {} finally { finish(r,f,flow) } }
                        }
                    }
                }
            } catch (_:java.io.IOException) {}
        }
        state.value=ExtraSocksSession(r.generation,accepted.fronts.mapValues { it.value.routes.values.map { route -> route.server } },
            accepted.unavailable,accepted.fronts.mapValues { it.value.x.copy(outbound=null,autoCandidates=emptyList()) })
        child.onExit().thenRun { synchronized(this) { if(live===r) close() } }
    }

    private fun ownsHidden(port:Int,child:Process):Boolean {
        repeat(6) {
            if (!child.isAlive) return false
            val owned=runCatching { ExtraSocksWire.socket().use { socket ->
                socket.connect(InetSocketAddress(ExtraSocksWire.loop,port),200)
                WindowsTcpOwner.isPeer(socket,child)
            } }.getOrDefault(false)
            if (owned) return true
            Thread.sleep(25)
        }
        return false
    }

    private fun serve(r:Run,f:Front,flow:Flow) {
        val c=flow.client!!;val s=flow.core
        c.soTimeout=6_000
        if(!ExtraSocksWire.accept(c,f.x)) return
        val req=ExtraSocksWire.frame(c);val cmd=req[1].toInt()
        if(cmd!=1 && cmd!=3) {ExtraSocksWire.reject(c,7);return}
        if(cmd==3 && !ExtraSocksWire.udpLocal(req,false)) {ExtraSocksWire.reject(c);return}
        val route=synchronized(this) {
            val id=f.winner
            if(live!==r || !r.child.isAlive || id !in f.allowed || flow !in f.flows) null
            else f.routes[id]?.also { flow.id=id }
        }
        if(route==null) {ExtraSocksWire.reject(c);return}
        try {
            ExtraSocksWire.authenticate(s,r.plan.port,route,r.child)
            s.getOutputStream().write(req)
            val reply=ExtraSocksWire.frame(s)
            if(cmd==3 && reply[1]==0.toByte() && !ExtraSocksWire.udpLocal(reply,true)) {ExtraSocksWire.reject(c);return}
            c.getOutputStream().write(reply)
            if(reply[1]!=0.toByte()) return
        } catch (_:Exception) {runCatching { ExtraSocksWire.reject(c,1) };return}
        c.soTimeout=0;s.soTimeout=0
        // Blocking writes deliberately propagate backpressure. TCP half-close must not drop a pending response.
        fun pipe(from:Socket,to:Socket) {
            try {
                from.getInputStream().copyTo(to.getOutputStream())
                if (cmd==3) flow.close() else to.shutdownOutput()
            } catch (_:Exception) { flow.close() }
        }
        val reverse=r.io.submit { pipe(s,c) }
        pipe(c,s)
        reverse.get()
    }
    private fun finish(r:Run,f:Front,flow:Flow) {
        flow.close()
        synchronized(this) { f.flows.remove(flow) }
        r.limit.release()
    }

    @Synchronized override fun restrict(generation:Long,proxyId:String,revision:Long,allowedIds:Set<String>):Boolean {
        val r=live?.takeIf { it.generation==generation && it.child.isAlive } ?: return false
        val f=r.plan.fronts[proxyId] ?: return false
        if(revision<f.revision) return false
        val allowed=allowedIds.intersect(f.routes.keys)
        if(revision==f.revision) return f.allowed==allowed
        f.revision=revision;f.allowed=allowed
        if(f.winner !in allowed) f.winner=null
        f.flows.filter { it.id!=null && it.id !in allowed }.forEach { it.close() }
        return true
    }
    @Synchronized override fun select(generation:Long,proxyId:String,revision:Long,serverId:String?):Boolean {
        val r=live?.takeIf { it.generation==generation && it.child.isAlive } ?: return false
        val f=r.plan.fronts[proxyId] ?: return false
        if(f.revision==Long.MIN_VALUE || revision!=f.revision || serverId!=null && serverId !in f.allowed) return false
        f.winner=serverId
        return true
    }
    override suspend fun probe(generation:Long,proxyId:String,revision:Long,serverId:String,url:String):Long = suspendCancellableCoroutine { cont ->
        synchronized(this) {
            val r=live?.takeIf { it.generation==generation && it.child.isAlive }
            val f=r?.plan?.fronts?.get(proxyId)
            val route=f?.routes?.get(serverId)
            if(r==null || f==null || route==null || revision!=f.revision || serverId !in f.allowed || !r.limit.tryAcquire()) {
                cont.resume(Probe.UNAVAILABLE);return@synchronized
            }
            val flow=Flow(null,ExtraSocksWire.socket()).also { it.id=serverId }
            f.flows+=flow
            cont.invokeOnCancellation { flow.close() }
            r.io.execute {
                try {
                    val ms=UnifiedDelay.viaConnection(flow.core,url) { host,port ->
                        ExtraSocksWire.authenticate(flow.core,r.plan.port,route,r.child)
                        ExtraSocksWire.connectTo(flow.core,host,port)
                    }
                    val current=synchronized(this) { live===r && r.child.isAlive && f.revision==revision && serverId in f.allowed }
                    if(cont.isActive) cont.resume(if(current) ms else Probe.UNAVAILABLE)
                } finally { finish(r,f,flow) }
            }
        }
    }

    @Synchronized override fun close() {
        val r=live ?: return
        live=null;state.value=null
        r.plan.close()
        r.plan.fronts.values.forEach { f -> f.winner=null;f.allowed=emptySet();f.flows.forEach { it.close() } }
        r.io.shutdown()
    }
}
