package app.ghostly.core.vpn

import java.net.ServerSocket
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

class JvmBlockCheckTest {
    @Test
    fun tlsHandshakeFailureIsReportedOnlyAsTlsFailure() = runBlocking {
        ServerSocket(0).use { server ->
            val worker = thread(isDaemon = true) {
                server.accept().use {
                    // Closing before the first TLS byte can reset connect() itself on Linux.
                    // Wait for TLS to start so this fixture tests the intended stage.
                    it.soTimeout = 5000
                    check(it.inputStream.read() >= 0)
                    it.setSoLinger(true, 0)
                }
            }
            assertEquals(BlockVerdict.TLS_BLOCKED, JvmBlockCheck.run(BlockTarget("127.0.0.1", server.localPort, "localhost")))
            worker.join(2000)
        }
    }

    @Test
    fun resetAfterSuccessfulTlsIsAnHttpFailure() = runBlocking {
        (context.serverSocketFactory.createServerSocket(0) as SSLServerSocket).use { server ->
            val worker = thread(isDaemon = true) {
                (server.accept() as SSLSocket).use { socket ->
                    socket.soTimeout = 5000
                    socket.startHandshake()
                    val reader = socket.inputStream.bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) { /* bounded by the socket timeout */ }
                    socket.setSoLinger(true, 0)
                }
            }
            assertEquals(BlockVerdict.HTTP_FAILED, JvmBlockCheck.run(BlockTarget("127.0.0.1", server.localPort, "localhost")))
            worker.join(2000)
        }
    }

    @Test
    fun tcpOnlyRealityDiagnosticDoesNotSendATlsHello() = runBlocking {
        ServerSocket(0).use { server ->
            var received = -2
            val worker = thread(isDaemon = true) { server.accept().use { received = it.inputStream.read() } }
            assertEquals(BlockVerdict.REACHABLE, JvmBlockCheck.run(BlockTarget("127.0.0.1", server.localPort, null)))
            worker.join(2000)
            assertEquals(-1, received)
        }
    }

    companion object {
        private val context: SSLContext by lazy {
            val directory = Files.createTempDirectory("ghostly-blockcheck-test-")
            val store = directory.resolve("localhost.p12")
            val password = "local-test-only"
            try {
                val executable = java.io.File(System.getProperty("java.home"), "bin/keytool" +
                    if (System.getProperty("os.name").startsWith("Windows")) ".exe" else "")
                val process = ProcessBuilder(executable.path, "-genkeypair", "-alias", "localhost", "-keyalg", "RSA",
                    "-keysize", "2048", "-validity", "1", "-dname", "CN=localhost", "-storetype", "PKCS12",
                    "-keystore", store.toString(), "-storepass", password, "-keypass", password, "-noprompt")
                    .redirectErrorStream(true).start()
                process.inputStream.readBytes()
                check(process.waitFor(20, TimeUnit.SECONDS) && process.exitValue() == 0)
                val keys = KeyStore.getInstance("PKCS12")
                Files.newInputStream(store).use { keys.load(it, password.toCharArray()) }
                val manager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                manager.init(keys, password.toCharArray())
                SSLContext.getInstance("TLS").apply { init(manager.keyManagers, null, null) }
            } finally {
                Files.deleteIfExists(store)
                Files.deleteIfExists(directory)
            }
        }
    }
}
