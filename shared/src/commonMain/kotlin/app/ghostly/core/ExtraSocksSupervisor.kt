package app.ghostly.core

import app.ghostly.core.model.*
import app.ghostly.core.vpn.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal fun extraAutoUnsupported(x: ExtraProxy, settings: AppSettings, windows: Boolean, backend: Boolean): ExtraSocksReason? = when {
    !windows || !backend || settings.core != CoreType.XRAY -> ExtraSocksReason.WINDOWS_XRAY_ONLY
    x.type != ExtraProxyType.SOCKS -> ExtraSocksReason.SOCKS_ONLY
    settings.allowLan -> ExtraSocksReason.LOOPBACK_ONLY
    x.port !in 1024..65535 -> ExtraSocksReason.INVALID_PORT
    x.auth && (x.user.isBlank() || x.pass.isBlank() || x.user.encodeToByteArray().size > 255 || x.pass.encodeToByteArray().size > 255) -> ExtraSocksReason.INVALID_AUTH
    else -> null
}

/** Remove provider data before comparing a running listener's external policy. The name is only an anchor. */
private fun ExtraProxy.listenerPolicy() = copy(serverName = null, outbound = null, split = null, autoCandidates = emptyList())

internal class ExtraSocksSupervisor(
    private val scope: CoroutineScope,
    private val control: ExtraSocksControl?,
    private val windows: Boolean,
    private val settings: () -> AppSettings,
    private val profiles: () -> List<Profile>,
    private val existingPings: () -> Map<String, Ping>,
    private val now: () -> Long,
    private val runningMihomo: () -> Boolean = { false },
) {
    private data class Plan(
        val generation: Long?, val allowed: List<Server>, val preferred: String?, val url: String,
        val idle: ExtraSocksStatus?, val policy: ExtraProxy,
    )
    private data class Work(val revision: Long, val plan: Plan)
    private data class Frame(val serial: Long = 0, val jobs: Map<String, Work> = emptyMap())
    private data class Report(val revision: Long, val status: ExtraSocksStatus, val winner: String? = null)
    private val sequence = MutableStateFlow(0L)
    private val frame = MutableStateFlow(Frame())
    private val reports = MutableStateFlow<Map<String, Report>>(emptyMap())
    // All extras share the same upper bound, not six sockets per extra.
    private val probes = Semaphore(Failover.BATCH)
    val status = combine(frame, reports) { f, values -> f.jobs.mapValues { (id, w) ->
        w.plan.idle ?: values[id]?.takeIf { it.revision == w.revision }?.status ?: ExtraSocksStatus(ExtraSocksPhase.CHECKING)
    } }.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    init {
        // Start observing only after the controller's fields are initialised.
        if (control != null) {
            scope.launch { control.session.collect { refresh() } }
            scope.launch {
                val jobs = mutableMapOf<String, Pair<Long, Job>>()
                try {
                    frame.collect { f ->
                        jobs.entries.filter { (id, pair) -> f.jobs[id]?.revision != pair.first }.forEach { (id, pair) ->
                            pair.second.cancel()
                            jobs.remove(id)
                        }
                        f.jobs.forEach { (id, work) ->
                            if (id !in jobs && work.plan.idle == null) {
                                // If a list changed around a still-valid winner, keep it sticky.
                                val previous = reports.value[id]?.winner
                                jobs[id] = work.revision to launch { monitor(id, work, previous) }
                            }
                        }
                        reports.update { it.filterKeys { id -> id in f.jobs } }
                    }
                } finally { jobs.values.forEach { it.second.cancel() } }
            }
        }
    }

    /** Called synchronously on every subscription/policy change. Older probes cannot reopen a revoked route. */
    fun refresh() {
        val serial = sequence.updateAndGet { it + 1 }
        val s = settings()
        val session = control?.session?.value
        val profiles = profiles()
        val plans = s.extraProxies.filter { it.enabled && it.mode == ExtraProxyMode.FAILOVER }.associate { x ->
            val current = x.permittedServers(profiles)
            val installed = session?.installed?.get(x.id).orEmpty().associateBy { it.id }
            val binding = session?.configured?.get(x.id)
            val reason = extraAutoUnsupported(x, s, windows, control != null && !runningMihomo()) ?: session?.unavailable?.get(x.id)
            val bindingOk = binding?.listenerPolicy() == x.listenerPolicy()
            // Full immutable configuration equality, not just row id: rotated keys, pins and destinations are revoked.
            val allowed = if (reason == null && bindingOk) current.filter { installed[it.id] == it } else emptyList()
            val idle = when {
                reason != null -> ExtraSocksStatus(ExtraSocksPhase.UNAVAILABLE, reason = reason)
                session == null -> ExtraSocksStatus(ExtraSocksPhase.WAITING)
                current.isEmpty() -> ExtraSocksStatus(ExtraSocksPhase.NO_CANDIDATES)
                !bindingOk || allowed.isEmpty() -> ExtraSocksStatus(ExtraSocksPhase.RECONNECT_REQUIRED)
                else -> null
            }
            x.id to Plan(session?.generation, allowed, current.firstOrNull { it.name == x.serverName }?.id,
                s.pingUrlOf(s.core), idle, x.listenerPolicy())
        }
        while (true) {
            val old = frame.value
            if (old.serial >= serial) return
            val jobs = plans.mapValues { (id, p) -> old.jobs[id]?.takeIf { it.plan == p } ?: Work(serial, p) }
            val next = Frame(serial, jobs)
            if (!frame.compareAndSet(old, next)) continue
            if (session != null) {
                for (id in old.jobs.keys + jobs.keys) {
                    val w = jobs[id]
                    if (w == old.jobs[id]) continue
                    control.restrict(session.generation, id, w?.revision ?: serial, w?.plan?.allowed?.mapTo(mutableSetOf()) { it.id }.orEmpty())
                }
            }
            return
        }
    }

    private suspend fun monitor(id: String, work: Work, previous: String?) {
        val adapter = control ?: return
        val plan = work.plan
        val generation = plan.generation ?: return
        val allowed = plan.allowed.associateBy { it.id }
        // Idempotent with the synchronous caller. A newer revision/generation always wins.
        if (!adapter.restrict(generation, id, work.revision, allowed.keys)) return
        fun current() = frame.value.jobs[id]?.revision == work.revision && adapter.session.value?.generation == generation
        fun report(phase: ExtraSocksPhase, winner: Server? = null) {
            reports.update { old ->
                if (!current() || (old[id]?.revision ?: -1) > work.revision) old else
                    old + (id to Report(work.revision, ExtraSocksStatus(phase, winner?.name), winner?.id))
            }
        }
        suspend fun measure(server: Server): Long = probes.withPermit {
            if (!current()) return@withPermit Probe.UNAVAILABLE
            try {
                Probe.measure(plan.url) { url ->
                    if (current()) adapter.probe(generation, id, work.revision, server.id, url) else Probe.UNAVAILABLE
                } ?: Probe.UNAVAILABLE
            } catch (e: CancellationException) { throw e } catch (_: Exception) { Probe.UNAVAILABLE }
        }
        var winner = allowed[previous]
        var failed: Server? = null
        var fails = 0
        val penalties = mutableMapOf<String, Long>()
        val readings = MutableStateFlow<Map<String, Ping>>(emptyMap())
        var preferAnchor = winner == null
        while (current()) {
            currentCoroutineContext().ensureActive()
            val active = winner
            if (active != null) {
                val ms = measure(active)
                if (!current()) return
                if (ms > 0) {
                    if (!adapter.select(generation, id, work.revision, active.id)) return
                    readings.update { it + (active.id to Ping(ms, now())) }
                    report(ExtraSocksPhase.ACTIVE, active); fails = 0
                    delay(20_000); continue
                }
                if (ms == Probe.UNAVAILABLE) { delay(6_000); continue }
                if (++fails < 2) { delay(6_000); continue }
                penalties[active.id] = now()
                failed = active
                winner = null
                if (!adapter.select(generation, id, work.revision, null)) return
            }
            report(ExtraSocksPhase.CHECKING)
            val anchor = if (preferAnchor) allowed[plan.preferred] else null
            preferAnchor = false
            val anchorMs = anchor?.let { measure(it) } ?: Probe.UNAVAILABLE
            if (!current()) return
            val picked = if (anchor != null && anchorMs > 0) anchor else {
                if (anchor != null && anchorMs != Probe.UNAVAILABLE) penalties[anchor.id] = now()
                // The explicit anchor was already tried in this round; do not immediately retry it alone.
                val pool = plan.allowed.filterNot { it.id == anchor?.id }
                val batches = Failover.batches(pool, failed, existingPings() + readings.value, penalties, now())
                var answer: Server? = null
                for (batch in batches) {
                    val got = measureBatch(batch, ::measure)
                    if (!current()) return
                    val at = now()
                    readings.update { old -> old + got.mapValues { Ping(it.value, at) } }
                    answer = batch.filter { (got[it.id] ?: -1L) > 0 }.minByOrNull { got.getValue(it.id) }
                    if (answer != null) break
                }
                answer
            }
            if (!current()) return
            if (picked == null) {
                if (!adapter.select(generation, id, work.revision, null)) return
                report(ExtraSocksPhase.NO_HEALTHY)
                // No safe guess; the next round can retry even the last candidate after an outage.
                failed = null; fails = 0; delay(60_000); continue
            }
            if (!adapter.select(generation, id, work.revision, picked.id)) return
            winner = picked; failed = null; fails = 0
            report(ExtraSocksPhase.ACTIVE, picked)
            delay(20_000)
        }
    }

    /** Same bounded six-wide batches and 1.5 s grace for a faster healthy peer as the primary guard. */
    private suspend fun measureBatch(batch: List<Server>, measure: suspend (Server) -> Long): Map<String, Long> = coroutineScope {
        val results = MutableStateFlow<Map<String, Long>>(emptyMap())
        val workers = batch.map { server -> launch {
            val ms = measure(server)
            if (ms != Probe.UNAVAILABLE) results.update { it + (server.id to ms) }
        } }
        try {
            withTimeoutOrNull(15_000) {
                while (workers.any { it.isActive }) {
                    if (results.value.any { it.value > 0 }) {
                        withTimeoutOrNull(1_500) { workers.joinAll() }
                        break
                    }
                    delay(50)
                }
            }
        } finally { workers.forEach { it.cancel() } }
        results.value
    }
}
