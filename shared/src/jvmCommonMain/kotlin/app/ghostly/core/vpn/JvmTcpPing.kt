package app.ghostly.core.vpn

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** One deadline includes resolution and every address. Report only the winning TCP connect time, not DNS. */
object JvmTcpPing {
    // OS DNS may ignore interruption. Don't let a stuck resolver accumulate unbounded native threads.
    private val pool = ThreadPoolExecutor(24, 24, 20L, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(128),
        { task -> Thread(task, "ghostly-tcp-probe").apply { isDaemon = true } }).apply { allowCoreThreadTimeOut(true) }

    suspend fun measure(host: String, port: Int, timeoutMs: Int): Long =
        measure(host, port, timeoutMs) { InetAddress.getAllByName(it).toList() }

    internal suspend fun measure(host: String, port: Int, timeoutMs: Int, resolve: (String) -> List<InetAddress>): Long {
        if (host.isBlank() || port !in 1..65535 || timeoutMs <= 0) return -1
        val deadline = System.nanoTime() + timeoutMs.toLong() * 1_000_000L
        return withTimeoutOrNull(timeoutMs.toLong()) {
            suspendCancellableCoroutine { cont ->
                val task = FutureTask<Unit> {
                    try {
                        val addresses = resolve(host).distinct()
                        if (cont.isActive) cont.resume(connect(addresses, port, deadline))
                    } catch (e: CancellationException) { cont.cancel(e) }
                    catch (_: Exception) { if (cont.isActive) cont.resume(-1L) }
                }
                cont.invokeOnCancellation { task.cancel(true); pool.remove(task) }
                try { pool.execute(task) } catch (_: RejectedExecutionException) { if (cont.isActive) cont.resume(-1L) }
            }
        } ?: -1L
    }

    private fun connect(addresses: List<InetAddress>, port: Int, deadline: Long): Long {
        if (addresses.isEmpty()) return -1
        val (favoured, other) = addresses.partition { (it is Inet6Address) == (addresses[0] is Inet6Address) }
        val ordered = buildList<InetAddress> { for (i in 0 until maxOf(favoured.size, other.size)) {
            favoured.getOrNull(i)?.let(::add); other.getOrNull(i)?.let(::add)
        } }
        fun millis(start: Long) = ((System.nanoTime() - start) / 1_000_000).coerceAtLeast(1)
        Selector.open().use { selector ->
            val started = mutableMapOf<SocketChannel, Long>()
            var index = 0; var next = 0L
            try {
                while (!Thread.currentThread().isInterrupted) {
                    val now = System.nanoTime()
                    if (deadline - now <= 0) break
                    if (index < ordered.size && (started.isEmpty() || (now - next >= 0))) {
                        if (started.size >= 8) { val oldest = started.minBy { it.value }.key; started.remove(oldest); oldest.close() }
                        val address = ordered[index++]
                        val ch = SocketChannel.open()
                        var keep = false
                        try {
                            ch.configureBlocking(false)
                            val begin = System.nanoTime()
                            if (ch.connect(InetSocketAddress(address, port))) return millis(begin)
                            ch.register(selector, SelectionKey.OP_CONNECT)
                            started[ch] = begin; keep = true
                            next = begin + 150_000_000L
                        } catch (_: IOException) { next = now }
                        catch (_: java.nio.channels.UnsupportedAddressTypeException) { next = now }
                        finally { if (!keep) ch.close() }
                        continue
                    }
                    if (started.isEmpty()) break
                    val wait = if (index < ordered.size) minOf(deadline - now, next - now) else deadline - now
                    selector.select(((wait.coerceAtLeast(1) + 999_999L) / 1_000_000L).coerceAtLeast(1))
                    val keys = selector.selectedKeys().iterator()
                    while (keys.hasNext()) {
                        val key = keys.next(); keys.remove()
                        val ch = key.channel() as SocketChannel
                        try { if (key.isValid && ch.finishConnect()) return millis(started.getValue(ch)) }
                        catch (_: IOException) { key.cancel(); started.remove(ch); ch.close(); next = System.nanoTime() }
                    }
                }
            } finally { started.keys.forEach { runCatching { it.close() } } }
        }
        return -1
    }
}
