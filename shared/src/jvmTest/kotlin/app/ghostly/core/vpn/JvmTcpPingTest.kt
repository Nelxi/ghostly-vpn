package app.ghostly.core.vpn

import kotlinx.coroutines.*
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*

class JvmTcpPingTest {
    private val v4 = InetAddress.getByAddress(byteArrayOf(127,0,0,1))
    private val v6 = InetAddress.getByAddress(ByteArray(16).also { it[15] = 1 })
    @Test fun triesSecondFamilyInBothDirectionsAndPreservesLiterals() = runBlocking {
        for ((reachable, failed) in listOf(v6 to v4, v4 to v6)) {
            ServerSocket(0, 4, reachable).use { server ->
                assertTrue(JvmTcpPing.measure("fixture.invalid", server.localPort, 1_000) { listOf(failed, reachable) } > 0)
                server.soTimeout = 1_000
                server.accept().close()
                assertTrue(JvmTcpPing.measure(reachable.hostAddress, server.localPort, 1_000) > 0)
                server.accept().close()
            }
        }
    }

    @Test fun slowResolutionDoesNotEscapeDeadlineOrDialLater() = runBlocking {
        val gate = CountDownLatch(1)
        val began = CountDownLatch(1)
        ServerSocket(0, 2, v4).use { server ->
            try {
                val job = async(Dispatchers.Default) { JvmTcpPing.measure("fixture.invalid", server.localPort, 150) {
                    began.countDown()
                    // Emulate an OS resolver that ignores interrupts until its own timeout.
                    while (gate.count > 0) try { gate.await() } catch (_: InterruptedException) {}
                    listOf(v4)
                } }
                assertTrue(withContext(Dispatchers.IO) { began.await(1, TimeUnit.SECONDS) })
                assertEquals(-1L, withTimeout(1_000) { job.await() })
            } finally { gate.countDown() }
            server.soTimeout = 120
            assertFailsWith<java.net.SocketTimeoutException> { server.accept().use { } }
        }
        Unit
    }

    @Test fun cancellationsPropagateAndUnreachableOrInvalidPortsFail() = runBlocking {
        val seen = CompletableDeferred<Unit>()
        val hold = CountDownLatch(1)
        val closed = ServerSocket(0, 1, v4).use { it.localPort }
        assertEquals(-1L, JvmTcpPing.measure("fixture.invalid", closed, 400) { listOf(v4) })
        assertEquals(-1L, JvmTcpPing.measure("fixture.invalid", 0, 400) { error("must not resolve") })
        val job = async { JvmTcpPing.measure("fixture.invalid", closed, 10_000) {
            seen.complete(Unit); hold.await(2, TimeUnit.SECONDS); listOf(v4)
        } }
        try { withTimeout(1_000) { seen.await(); job.cancelAndJoin() }; assertTrue(job.isCancelled) }
        finally { hold.countDown() }
    }
}
