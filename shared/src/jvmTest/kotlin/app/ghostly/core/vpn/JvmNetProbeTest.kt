package app.ghostly.core.vpn

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class JvmNetProbeTest {
    @Test
    fun cancellationClosesAPendingLoopbackRead() = runBlocking {
        val connected = CompletableDeferred<Socket>()
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val probe = async {
                JvmNetProbe.probeSocket(10_000) { socket ->
                    socket.connect(server.localSocketAddress, 2_000)
                    connected.complete(socket)
                    socket.getInputStream().read().toLong()
                }
            }
            val client = withTimeout(3_000) { connected.await() }
            server.accept().use { peer ->
                peer.soTimeout = 2_000
                withTimeout(2_000) { probe.cancelAndJoin() }
                assertTrue(client.isClosed)
                assertEquals(-1, peer.getInputStream().read())
            }
        }
    }

    @Test
    fun deadlineDoesNotWaitForAnUninterruptibleLookup() = runBlocking {
        val hold = CountDownLatch(1)
        val entered = CompletableDeferred<Socket>()
        try {
            val result = async {
                JvmNetProbe.probeSocket(500) { socket ->
                    entered.complete(socket)
                    hold.await(5, TimeUnit.SECONDS)
                    1L
                }
            }
            val socket = withTimeout(2_000) { entered.await() }
            assertEquals(-1L, withTimeout(2_000) { result.await() })
            assertTrue(socket.isClosed)
        } finally {
            hold.countDown()
        }
    }
}
