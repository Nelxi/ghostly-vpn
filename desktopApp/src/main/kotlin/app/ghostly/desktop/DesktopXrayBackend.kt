package app.ghostly.desktop

import app.ghostly.core.JsonX
import app.ghostly.core.model.AppSettings
import app.ghostly.core.model.DesktopMode
import app.ghostly.core.model.Server
import app.ghostly.core.vpn.Probe
import app.ghostly.core.vpn.Traffic
import app.ghostly.core.vpn.VpnBackend
import app.ghostly.core.vpn.VpnState
import app.ghostly.core.xray.AutoPreview
import app.ghostly.core.xray.Ingress
import app.ghostly.core.xray.XrayConfigBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import app.ghostly.i18n.tr

/**
 * Desktop [VpnBackend]: runs the official Xray binary as a child process.
 * TUN mode: Xray creates a Wintun/utun/tun adapter and installs routes itself (needs admin/root).
 * System proxy mode: local SOCKS/HTTP inbounds + the OS proxy setting.
 */
class DesktopXrayBackend(private val platform: DesktopPlatform) : VpnBackend {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val previewGate = Mutex()
    private val lock = Mutex()

    private val _state = MutableStateFlow<VpnState>(VpnState.Idle)
    override val state: StateFlow<VpnState> = _state.asStateFlow()
    private val _traffic = MutableStateFlow(Traffic())
    override val traffic: StateFlow<Traffic> = _traffic.asStateFlow()

    private val extras = ExtraSocksManager()
    override val extraSocks: app.ghostly.core.vpn.ExtraSocksControl get() = extras
    @Volatile private var process: Process? = null
    private var statsJob: Job? = null
    private var proxyEnabled = false
    private var apiPort = 0
    private val osPortFile get() = File(platform.dataDir, "run/os-proxy-port")

    @Volatile override var appPort: Int? = null
    @Volatile private var probePort: Int? = null
        private set
    private val log = ArrayDeque<String>()

    /** Folder with xray(.exe), wintun.dll and geo files. */
    val coreDir: File = run {
        System.getProperty("compose.application.resources.dir")?.let { File(it) }?.takeIf { File(it, exeName).isFile }
            ?: listOf("desktopApp/core", "core").map { File(it) }.firstNotNullOfOrNull { root ->
                root.listFiles()?.firstOrNull { File(it, exeName).isFile }
            }
            ?: File(".")
    }

    private val exe: File get() = File(coreDir, exeName)

    init {
        // A previous run that crashed may have left the OS proxy pointing at a dead port.
        scope.launch {
            val last = osPortFile.takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull()
            if (last != null && SystemProxy.isOurs(last)) SystemProxy.disable()
        }
        Runtime.getRuntime().addShutdownHook(Thread { stopBlocking() })
    }

    fun isElevated(): Boolean = runCatching {
        when (hostOs) {
            // Not `net session`: it fails when the Server (LanmanServer) service is disabled, even elevated.
            // An elevated token carries the High (or System) mandatory level SID; the SIDs don't depend on the UI language.
            HostOs.WINDOWS -> ProcessBuilder("whoami", "/groups").redirectErrorStream(true).start().let { p ->
                val out = p.inputStream.readAllBytes().decodeToString()
                p.waitFor() == 0 && ("S-1-16-12288" in out || "S-1-16-16384" in out)
            }
            else -> exec("id", "-u").trim() == "0"
        }
    }.getOrDefault(false)

    override suspend fun connect(server: Server, settings: AppSettings) = lock.withLock {
        withContext(Dispatchers.IO) {
            stopBlocking()
            killOrphanCores(exe)
            _state.value = VpnState.Connecting
            if (!exe.isFile) {
                _state.value = VpnState.Failed(tr("Не найдено ядро Xray ({0})", exe.absolutePath), retryable = false)
                return@withContext
            }
            val tun = settings.desktopMode == DesktopMode.TUN
            if (!tun) clearLeftoverTun()
            tunMode = tun
            if (tun && !isElevated()) {
                _state.value = VpnState.Failed(tr("Режиму TUN нужны права администратора. Запусти Ghostly от имени администратора или выбери «Системный прокси» в настройках."), retryable = false)
                return@withContext
            }
            val proxy = XrayConfigBuilder.localProxy(settings)
            // The core is started up to START_TRIES times: right after a mode switch the Wintun adapter of
            // the previous session may still be closing, and a port picked a moment ago may be taken —
            // both end the first start with an error that is gone half a second later.
            var appPort0 = 0
            var installedProbe: Int? = null
            var osPort = 0
            var p: Process? = null
            var failure = tr("Ядро не запустилось")
            var installed: ExtraSocksManager.Plan? = null
            var omitCandidates = false
            for (attempt in 1..START_TRIES) {
                // Never let an ephemeral main/system/API listener occupy a configured stable proxy port.
                val reserved = settings.extraProxies.filter { it.enabled }.map { it.port }.toMutableSet()
                reserved += listOf(proxy.socksPort, proxy.httpPort)
                fun uniquePort() = generateSequence { freePort() }.first { reserved.add(it) }
                appPort0 = uniquePort()
                osPort = if (settings.desktopMode == DesktopMode.SYSTEM_PROXY) uniquePort() else 0
                apiPort = uniquePort()
                val probePort0 = uniquePort()
                val ingress = if (tun) Ingress.TunSystem(settings.mtu, if (hostOs == HostOs.MACOS) "utun99" else TUN_NAME, proxy, appPort0, probePort0)
                else Ingress.Proxy(proxy, osPort, appPort0, probePort0)

                val base = withStatsApi(XrayConfigBuilder.build(server, settings, ingress), apiPort)
                val plan = extras.prepare(base, settings, disabled = omitCandidates)
                val effective = plan?.config ?: base
                installedProbe = XrayConfigBuilder.installedProbePort(effective)
                val started = try {
                    startCore(DohResolver.pin(effective))
                } catch (e: CancellationException) {
                    plan?.close()
                    throw e
                } catch (e: Exception) {
                    plan?.close()
                    _state.value = VpnState.Failed(tr("Не удалось запустить ядро: {0}", e.message))
                    return@withContext
                }
                WindowsJob.adopt(started)  // the core ends with Ghostly, even if the app crashes
                process = started
                synchronized(log) { if (attempt == 1) log.clear() else log.addLast("[app] start attempt $attempt") }
                Thread {
                    started.inputStream.bufferedReader().forEachLine { line ->
                        synchronized(log) { log.addLast(plan?.redact(line) ?: line); while (log.size > 2000) log.removeFirst() }
                    }
                }.apply { isDaemon = true }.start()

                // Ready as soon as the local inbound answers (usually ~100 ms); Xray dies fast on a bad config.
                // TUN gets longer: creating the Wintun adapter (and, the first time, its driver) takes seconds.
                val ready = waitForPort(appPort0, if (tun) 15_000 else 6_000) { started.isAlive }
                if (started.isAlive && ready) {
                    p = started
                    installed = plan
                    break
                }
                plan?.close()
                if (started.isAlive) started.destroyForcibly()
                started.waitFor(2, TimeUnit.SECONDS)
                process = null
                val tail = synchronized(log) { log.takeLast(6) }
                failure = app.ghostly.core.vpn.CoreErrors.describe(tail, tun)
                // An unsupported candidate must not prevent the primary VPN from starting.
                if (plan?.hasRoutes == true && !omitCandidates && !started.isAlive && attempt < START_TRIES) {
                    omitCandidates = true
                } else if (!app.ghostly.core.vpn.CoreErrors.transient(tail) || attempt == START_TRIES) break
                if (tun) clearLeftoverTun(force = true)
                delay(600L * attempt)
            }
            if (p == null) {
                _state.value = VpnState.Failed(failure)
                return@withContext
            }
            if (!tun && settings.desktopMode == DesktopMode.SYSTEM_PROXY) {
                osPortFile.writeText(osPort.toString())
                runCatching { SystemProxy.enable(osPort) }
                proxyEnabled = true
            }
            extras.start(installed, p)
            appPort = appPort0
            probePort = installedProbe
            _state.value = VpnState.Connected(System.currentTimeMillis(), server.id)
            startStats(p)
        }
    }

    override suspend fun disconnect() = lock.withLock {
        withContext(Dispatchers.IO) {
            _state.value = VpnState.Disconnecting
            stopBlocking()
            _state.value = VpnState.Idle
        }
    }

    private fun startCore(config: JsonObject, discardOutput: Boolean = false): Process {
        val builder = ProcessBuilder(exe.absolutePath, "run", "-c", "stdin:")
            .directory(coreDir).redirectErrorStream(true)
            .apply { environment()["XRAY_LOCATION_ASSET"] = coreDir.absolutePath }
        if (discardOutput) builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
        val child = builder.start()
        try {
            child.outputStream.bufferedWriter(Charsets.UTF_8).use {
                it.write(JsonX.encodeToString(JsonObject.serializer(), config))
            }
            // Remove a configuration left by an earlier build after the new core accepted stdin.
            File(platform.dataDir, "run/config.json").delete()
            return child
        } catch (error: Exception) {
            child.destroyForcibly()
            throw error
        }
    }

    private fun stopBlocking() {
        extras.close()
        appPort = null
        probePort = null
        statsJob?.cancel()
        statsJob = null
        if (proxyEnabled) {
            SystemProxy.disable()
            proxyEnabled = false
        }
        val hadTun = tunMode && process != null
        process?.let { p ->
            p.destroy()
            if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly()
        }
        process = null
        _traffic.value = Traffic()
        if (hadTun) clearLeftoverTun(force = true)
    }

    /**
     * Windows: a TUN core is stopped with TerminateProcess, so it never gets to remove the routes of its
     * Wintun adapter. The adapter then stays with the default route, and everything that doesn't use the
     * proxy (after switching TUN → «Системный прокси», or after a crash) goes into a dead adapter until the
     * next reconnect. Drop those routes. [force]: we know a TUN session just ended; otherwise only when a
     * Wintun adapter is present at all (a cheap check, no process started for nothing).
     */
    private fun clearLeftoverTun(force: Boolean = false) {
        if (hostOs != HostOs.WINDOWS) return
        val present = force || runCatching {
            java.net.NetworkInterface.networkInterfaces().anyMatch { it.displayName.contains("Wintun", ignoreCase = true) }
        }.getOrDefault(false)
        if (!present || !isElevated()) return
        runCatching {
            ProcessBuilder(
                "powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
                "Get-NetRoute -InterfaceAlias '$TUN_NAME' -ErrorAction SilentlyContinue | Remove-NetRoute -Confirm:${'$'}false -ErrorAction SilentlyContinue",
            ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor(8, TimeUnit.SECONDS)
        }
    }

    /** Adds Xray's StatsService on a loopback port so we can read traffic counters. */
    private fun withStatsApi(config: JsonObject, port: Int): JsonObject {
        val inbounds = config["inbounds"]!!.jsonArray + buildJsonObject {
            put("tag", "api-in")
            put("listen", "127.0.0.1")
            put("port", port)
            put("protocol", "dokodemo-door")
            putJsonObject("settings") { put("address", "127.0.0.1") }
        }
        val routing = config["routing"]!!.jsonObject
        val rules = buildJsonObject {
            put("type", "field")
            putJsonArray("inboundTag") { add(JsonPrimitive("api-in")) }
            put("outboundTag", "api")
        }
        val newRouting = JsonObject(routing + ("rules" to JsonArray(listOf(rules) + routing["rules"]!!.jsonArray)))
        return JsonObject(
            config + mapOf(
                "inbounds" to JsonArray(inbounds),
                "routing" to newRouting,
                "api" to buildJsonObject { put("tag", "api"); putJsonArray("services") { add(JsonPrimitive("StatsService")) } },
            ),
        )
    }

    private fun startStats(p: Process) {
        val serviceTags = setOf("direct", "block", "dns-out", "fragment", "api")
        statsJob = scope.launch {
            var upTotal = 0L
            var downTotal = 0L
            while (isActive) {
                delay(1000)
                if (!p.isAlive) {
                    val tail = synchronized(log) { log.takeLast(6) }
                    lock.withLock {
                        if (process !== p) return@launch
                        stopBlocking()
                        _state.value = VpnState.Failed(tr("Ядро остановилось: ") + app.ghostly.core.vpn.CoreErrors.describe(tail, tunMode))
                    }
                    break
                }
                val out = runCatching {
                    exec(exe.absolutePath, "api", "statsquery", "--server=127.0.0.1:$apiPort", "-pattern", "outbound>>>", "-reset")
                }.getOrNull() ?: continue
                var up = 0L
                var down = 0L
                runCatching {
                    JsonX.parseToJsonElement(out.substring(out.indexOf('{'))).jsonObject["stat"]?.jsonArray?.forEach { s ->
                        val name = s.jsonObject["name"]?.jsonPrimitive?.content ?: return@forEach
                        val v = s.jsonObject["value"]?.jsonPrimitive?.long ?: 0L
                        val parts = name.split(">>>")
                        if (parts.size == 4 && parts[1] !in serviceTags && !parts[1].endsWith("-direct")) {
                            if (parts[3] == "uplink") up += v else down += v
                        }
                    }
                }
                upTotal += up
                downTotal += down
                _traffic.value = Traffic(up, down, upTotal, downTotal)
            }
        }
    }

    /** One throwaway Xray per server: SOCKS inbound → that server, then time an HTTP request through it. */
    override suspend fun ping(server: Server, url: String): Long = withContext(Dispatchers.IO) {
        if (!exe.isFile) return@withContext Probe.UNAVAILABLE
        if (server.isAuto) {
            val preview = XrayConfigBuilder.buildAutoPreview(server) ?: return@withContext Probe.UNAVAILABLE
            return@withContext previewGate.withLock {
                // In desktop TUN the preview would measure a tunnel inside another tunnel.
                if (!directProbesBypassTunnel) return@withLock Probe.UNAVAILABLE
                pingViaCore(preview.config, url, preview)
            }
        }
        val config = XrayConfigBuilder.buildPing(server) ?: return@withContext Probe.UNAVAILABLE
        pingViaCore(config, url)
    }

    // Desktop reports WIFI for every physical connection. Do not publish a result spanning an
    // adapter/address change. Keep the snapshot only on this stack, never in the log or UI state.
    private fun previewNetwork() = java.net.NetworkInterface.getNetworkInterfaces().asSequence()
        .filter { it.isUp && !it.isLoopback }
        .associate { it.index to it.inetAddresses.asSequence().toSet() }

    private suspend fun pingViaCore(base: JsonObject, url: String, preview: AutoPreview? = null): Long {
        val network = preview?.let { previewNetwork() }
        val pinned = DohResolver.pin(base)
        if (preview != null && !directProbesBypassTunnel) return Probe.UNAVAILABLE
        val port = freePort()
        val inbound = XrayConfigBuilder.pingInbound(port, preview?.inboundTag)
        val config = JsonObject(pinned + ("inbounds" to JsonArray(listOf(inbound))))
        val p = startCore(config, discardOutput = true)
        try {
            if (preview != null) WindowsJob.adopt(p)
            if (!waitForPort(port, 4000) { p.isAlive }) return Probe.UNAVAILABLE
            if (preview != null) {
                delay(preview.warmupMs)
                if (!p.isAlive || !directProbesBypassTunnel) return Probe.UNAVAILABLE
            }
            val ms = measure(port, url)
            if (preview != null && (!directProbesBypassTunnel || network != previewNetwork())) return Probe.UNAVAILABLE
            return ms
        } finally {
            p.destroyForcibly()
            if (preview != null) p.waitFor(1, TimeUnit.SECONDS)
        }
    }

    /**
     * All servers through ONE Xray process: a SOCKS inbound per server, each routed to its own
     * outbound. Far faster than a process per server (the default path).
     */
    override suspend fun pingMany(servers: List<Server>, url: String, onResult: (String, Long) -> Unit) = withContext(Dispatchers.IO) {
        if (!exe.isFile || servers.isEmpty()) return@withContext
        // A group has its own routing table and observatory. Keep it out of the flat batch
        // and let ordinary pings finish while Auto is waiting for its initial measurements.
        val previews = servers.filter { it.isAuto }.distinctBy { it.id }
        if (previews.isNotEmpty()) launch {
            for (server in previews) {
                val ms = try {
                    ping(server, url)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    Probe.UNAVAILABLE
                }
                onResult(server.id, ms)
            }
        }
        val batch = mutableListOf<Pair<Server, JsonObject>>()
        val standalone = mutableListOf<Server>()
        for (server in servers) {
            if (server.isAuto) continue
            val config = XrayConfigBuilder.buildPing(server) ?: continue
            val outbounds = config["outbounds"] as? JsonArray
            val outbound = outbounds?.singleOrNull() as? JsonObject
            if (outbound == null || config["dns"] != null || outbound.toString().contains("dialerProxy")) {
                standalone += server
            } else {
                batch += server to outbound
            }
        }
        if (standalone.isNotEmpty()) super.pingMany(standalone, url, onResult)
        if (batch.isEmpty()) return@withContext

        val sockets = mutableListOf<ServerSocket>()
        val ports = try {
            repeat(batch.size) { sockets += ServerSocket(0) }
            sockets.map { it.localPort }
        } finally {
            sockets.forEach { it.close() }
        }
        val config = buildJsonObject {
            putJsonObject("log") { put("loglevel", "none") }
            put("inbounds", JsonArray(batch.indices.map { i -> XrayConfigBuilder.pingInbound(ports[i], "in$i") }))
            put("outbounds", JsonArray(batch.mapIndexed { i, (_, ob) -> JsonObject(ob + ("tag" to JsonPrimitive("out$i"))) }))
            putJsonObject("routing") {
                put("rules", JsonArray(batch.indices.map { i ->
                    buildJsonObject {
                        put("type", "field")
                        putJsonArray("inboundTag") { add(JsonPrimitive("in$i")) }
                        put("outboundTag", "out$i")
                    }
                }))
            }
        }
        val p = startCore(DohResolver.pin(config), discardOutput = true)
        try {
            if (!waitForPort(ports.last(), 5000) { p.isAlive }) {
                return@withContext
            }
            kotlinx.coroutines.coroutineScope {
                // Few at a time: parallel probes through one process share its CPU and the uplink and
                // add their own noise to each other's numbers.
                val gate = kotlinx.coroutines.sync.Semaphore(6)
                batch.forEachIndexed { i, (s, _) ->
                    launch {
                        gate.acquire()
                        try {
                            onResult(s.id, measure(ports[i], url))
                        } finally {
                            gate.release()
                        }
                    }
                }
            }
        } finally {
            p.destroyForcibly()
        }
    }

    @Volatile private var tunMode = false

    override val directProbesBypassTunnel: Boolean get() = !tunMode || state.value is VpnState.Idle || state.value is VpnState.Failed

    override suspend fun pingRunning(server: Server, url: String): Long = withContext(Dispatchers.IO) {
        pinnedDelay(server.id, url)
    }

    override suspend fun healthCheck(url: String): Long = withContext(Dispatchers.IO) {
        pinnedDelay(null, url)
    }

    private fun pinnedDelay(serverId: String?, url: String): Long {
        val session = state.value as? VpnState.Connected ?: return Probe.UNAVAILABLE
        if (serverId != null && session.serverId != serverId) return Probe.UNAVAILABLE
        val port = probePort ?: return Probe.UNAVAILABLE // provider cannot be pinned; appPort may go DIRECT
        val result = measure(port, url)
        return if (state.value === session && probePort == port) result else Probe.UNAVAILABLE
    }

    /** Round-trip of the tunnel through a local SOCKS port, setup excluded (see [app.ghostly.core.vpn.UnifiedDelay]). */
    private fun measure(port: Int, url: String): Long = app.ghostly.core.vpn.UnifiedDelay.viaSocks(port, url)

    override fun coreVersion(): String = runCatching {
        exec(exe.absolutePath, "version").lineSequence().firstOrNull()?.trim()
    }.getOrNull() ?: tr("Xray (не найдено)")

    val recentLog: List<String> get() = synchronized(log) { log.toList() }

    override suspend fun coreLogs(): String? = synchronized(log) { log.toList() }.takeIf { it.isNotEmpty() }?.joinToString("\n")

    companion object {
        val exeName = if (hostOs == HostOs.WINDOWS) "xray.exe" else "xray"

        /** Name of the Wintun adapter in TUN mode on Windows/Linux. */
        const val TUN_NAME = "ghostly"

        /** Starts of the core per connect (see the loop in [connect]). */
        private const val START_TRIES = 3

        fun freePort(): Int = ServerSocket(0).use { it.localPort }

        fun waitForPort(port: Int, timeoutMs: Long, alive: () -> Boolean = { true }): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline && alive()) {
                val ok = runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 200) } }.isSuccess
                if (ok) return true
                Thread.sleep(25)
            }
            return false
        }
    }
}
