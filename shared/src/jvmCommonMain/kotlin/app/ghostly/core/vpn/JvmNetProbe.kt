package app.ghostly.core.vpn

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.cert.X509Certificate
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * TLS handshake to host:443 on a direct socket (Android excludes the app from its own tunnel; the
 * desktop asks only when no TUN would catch it). Used by [NetProbe]: a finished handshake means
 * payload passes both ways, which a TCP connect alone does not prove under white lists.
 */
object JvmNetProbe {
    private val trustAll: SSLContext by lazy {
        SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }), null)
        }
    }

    // A native DNS lookup may outlive cancellation. Bound the outstanding blocking work to one
    // round and close the raw socket on cancellation, including during connect or a TLS read.
    private val workers = Dispatchers.IO.limitedParallelism(NetProbe.RUSSIAN.size + NetProbe.FOREIGN.size).asExecutor()

    internal suspend fun probeSocket(timeoutMs: Int, block: (Socket) -> Long): Long =
        withTimeoutOrNull(timeoutMs.toLong()) {
            suspendCancellableCoroutine<Long> { result ->
                val socket = Socket()
                result.invokeOnCancellation { runCatching { socket.close() } }
                workers.execute {
                    result.resumeWith(runCatching {
                        if (socket.isClosed) -1L else socket.use(block)
                    })
                }
            }
        } ?: -1L

    suspend fun tls(host: String, timeoutMs: Int): Long = try {
        probeSocket(timeoutMs) { raw ->
            val addr = InetSocketAddress(host, 443) // Not part of the reported RTT, but within the deadline.
            if (addr.isUnresolved || raw.isClosed) return@probeSocket -1L
            val t0 = System.nanoTime()
            raw.connect(addr, timeoutMs)
            raw.soTimeout = timeoutMs
            (trustAll.socketFactory.createSocket(raw, host, 443, false) as SSLSocket).use { ssl ->
                ssl.sslParameters = ssl.sslParameters.apply { serverNames = listOf(SNIHostName(host)) }
                ssl.startHandshake()
            }
            ((System.nanoTime() - t0) / 1_000_000).coerceAtLeast(1)
        }
    } catch (_: IOException) {
        -1L
    } catch (_: SecurityException) {
        -1L
    }
}
