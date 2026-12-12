package app.ghostly.core

import app.ghostly.core.sub.FetchErrors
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

    @Test
    fun unusableResponseAndGatewayTimeoutAreBothVisibleInEitherOrder() = runTest {
        val results = listOf(0L, 20L).map { first ->
            val failure = assertFailsWith<SubscriptionException> {
                raceSubscription(listOf(
                    { delay(first); parse("<html>challenge</html>") },
                    { delay(20 - first); throw SubscriptionException("HTTP 504: https://example.invalid/sub/SECRET") },
                    { throw Exception("unexpected: token=SECRET") },
                ))
            }
            assertEquals("HTTP 504", failure.message)
            FetchErrors.describe(failure)
        }
        assertEquals(results.first(), results.last())
        val description = results.first()
        assertTrue("504" in description && "нет поддерживаемых серверов" in description)
        assertTrue("SECRET" !in description && "https:" !in description)
    }

    @Test
    fun duplicateTimeoutsDoNotHideARefusalOrLeakTheBody() = runTest {
        val failure = assertFailsWith<SubscriptionException> {
            raceSubscription<Nothing>(listOf(
                { throw SubscriptionException("HTTP 504: TOKEN") },
                { throw SubscriptionException("HTTP 403: secret body", definitive = true) },
                { throw SubscriptionException("HTTP 504") },
            ))
        }
        val reason = FetchErrors.describe(failure)
        assertTrue(failure.definitive && reason.startsWith("доступ к подписке закрыт"))
        assertEquals(1, Regex("504").findAll(reason).count())
        assertTrue("TOKEN" !in reason && "secret" !in reason)
    }

    @Test
    fun lateUsableMirrorStillWinsAfterGatewayAndParseFailures() = runTest {
        val answer = raceSubscription(listOf(
            { throw SubscriptionException("HTTP 504") },
            { delay(20); parse("[]") },
            { delay(900); parse(valid) },
        ))
        assertEquals(2, answer.index)
        assertEquals("Working", answer.value.servers.single().name)
        assertEquals(setOf(0, 1), answer.failed)
    }

    @Test
    fun wrappedGatewayAndTransportFailuresKeepOnlySafeCategories() = runTest {
        val secret = "https://example.invalid/sub/SECRET?token=TOKEN"
        val error = assertFailsWith<SubscriptionException> {
            raceSubscription<Nothing>(listOf(
                { throw Exception(secret, SubscriptionException("HTTP 504: $secret")) },
                { throw Exception("Request timed out: $secret") },
                { throw Exception("Unable to resolve host $secret") },
                { throw Exception(secret) },
            ))
        }
        val text = FetchErrors.describe(Exception(secret, error))
        assertTrue("504" in text && "вовремя" in text && "найти сервер" in text)
        assertTrue(listOf("https:", "example.invalid", "TOKEN", "SECRET").none { it in text || it in error.toString() })
    }

    @Test
    fun parentCancellationIsNotConvertedToAFailedSubscription() = runTest {
        assertFailsWith<kotlinx.coroutines.TimeoutCancellationException> {
            withTimeout(100) {
                raceSubscription<Nothing>(listOf(
                    { throw SubscriptionException("HTTP 504") },
                    { awaitCancellation() },
                ))
            }
        }
    }
}
