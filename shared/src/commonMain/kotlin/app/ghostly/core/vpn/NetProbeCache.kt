package app.ghostly.core.vpn

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class ProbeNetwork(val type: NetType, val handle: Long? = null)

/** The guard and the home screen share a probe only while the same physical network is current. */
internal class NetProbeCache(
    private val scope: CoroutineScope,
    private val current: () -> ProbeNetwork?,
    private val now: () -> Long,
    private val measure: suspend () -> NetMode,
    private val publish: (Verdict?) -> Unit,
) {
    data class Verdict(val network: ProbeNetwork, val mode: NetMode)
    private class Round(val network: ProbeNetwork, val task: Deferred<NetMode>) {
        var users = 0
        var finished: Long? = null
    }

    private val lock = Mutex()
    private var round: Round? = null

    /** Called under lock, both before starting and before publishing a measurement. */
    private fun observe(): ProbeNetwork? {
        val network = current()
        if (round != null && round?.network != network) {
            round?.task?.cancel()
            round = null
            publish(null)
        }
        return network
    }

    /** Null means the network changed or direct probes became unavailable, not OFFLINE. */
    suspend fun get(): NetMode? {
        val work = lock.withLock {
            val network = observe() ?: return null
            val existing = round?.takeIf { r ->
                !r.task.isCancelled && r.finished?.let {
                    network.type != NetType.UNKNOWN && now() - it in 0L until 8_000L
                } != false
            }
            val selected = existing ?: Round(network, scope.async { measure() }).also { round = it }
            selected.users++
            selected
        }
        try {
            val mode = work.task.await()
            return lock.withLock {
                if (observe() != work.network || round !== work) return@withLock null
                if (work.finished == null) {
                    work.finished = now()
                    publish(Verdict(work.network, mode))
                }
                mode
            }
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            return null
        } finally {
            // Leaving the home screen must not abort a check the connection guard still needs.
            withContext(NonCancellable) {
                lock.withLock {
                    if (--work.users == 0 && work.finished == null) work.task.cancel()
                }
            }
        }
    }
}
