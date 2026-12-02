package app.ghostly.core

import app.ghostly.core.sub.SubscriptionException
import app.ghostly.core.sub.SubscriptionParser
import app.ghostly.core.sub.raceSubscription
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SubscriptionRaceTest {
    private val valid = "vless://11111111-2222-3333-4444-555555555555@vpn.example:443?security=tls#Working"

    private fun parse(body: String) = SubscriptionParser.parse(body, emptyMap(), "test").also {
        if (it.servers.isEmpty()) throw SubscriptionException("No supported servers")
    }

    @Test
    fun moscowWelcomeDoesNotCancelTheFullSubscription() = runTest {
        val answer = raceSubscription(listOf(
            { delay(3_000); parse(valid) },
            { delay(1_500); parse("Welcome\n") },
            { delay(1_800); parse("<html>Checking your browser</html>") },
        ))
        assertEquals(0, answer.index)
        assertEquals("Working", answer.value.servers.single().name)
        assertEquals(setOf(1, 2), answer.failed)
    }

    @Test
    fun aMirrorsHttpRefusalDoesNotCancelAWorkingRoute() = runTest {
        val answer = raceSubscription(listOf(
            { throw SubscriptionException("HTTP 404", definitive = true) },
            { delay(900); parse(valid) },
        ))
        assertEquals(1, answer.index)
        assertEquals(setOf(0), answer.failed)
    }

    @Test
    fun allRefusedRoutesStillFailAndKeepTheProviderReason() = runTest {
        val e = assertFailsWith<SubscriptionException> {
            raceSubscription(listOf(
                { delay(10); throw SubscriptionException("Access denied", definitive = true) },
                { delay(20); parse("Welcome\n") },
                { delay(30); parse("[]") },
            ))
        }
        assertEquals("Access denied", e.message)
        assertTrue(e.definitive)
    }

    @Test
    fun aSuccessfulResponseCancelsUnfinishedDownloads() = runTest {
        val canceled = CompletableDeferred<Unit>()
        raceSubscription(listOf(
            { delay(100); parse(valid) },
            { try { awaitCancellation() } finally { canceled.complete(Unit) } },
        ))
        assertTrue(canceled.isCompleted)
    }

    @Test
    fun aRoutesOwnTimeoutDoesNotStrandTheCollector() = runTest {
        val answer = raceSubscription(listOf(
            { withTimeout(50) { awaitCancellation() } },
            { delay(100); parse(valid) },
        ))
        assertEquals(1, answer.index)
        assertEquals(setOf(0), answer.failed)
    }
}
