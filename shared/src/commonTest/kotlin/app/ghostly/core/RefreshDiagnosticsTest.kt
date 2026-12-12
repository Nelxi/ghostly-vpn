package app.ghostly.core

import app.ghostly.core.sub.RefreshDiagnostics.Outcome
import app.ghostly.core.sub.RefreshDiagnostics.Path
import app.ghostly.core.sub.RefreshTrace
import app.ghostly.core.sub.SubscriptionException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RefreshDiagnosticsTest {
    @Test
    fun fastPrimaryDoesNotCountSleepingReserves() = runTest {
        val trace = RefreshTrace(testScheduler.timeSource.markNow())
        val result = trace.race(listOf(
            trace.attempt(Path.PRIMARY, 0) { delay(10); 1 },
            trace.attempt(Path.PRIMARY_TUNNEL, 250) { 2 },
            trace.attempt(Path.PINNED, 1_500) { 3 },
        ))
        val stats = trace.snapshot(isActive)
        assertEquals(1, result.value)
        assertEquals(10L, stats.durationMs)
        assertEquals(1, stats.started)
        assertEquals(0, stats.cancelled)
        assertEquals(2, stats.notStarted)
        assertEquals(stats.attempts.single(), stats.winner)
        assertEquals(Path.PRIMARY, stats.winner?.path)
    }

    @Test
    fun mirrorWinsAfterLocalTimeoutAndCancelsOnlyActiveLoser() = runTest {
        val trace = RefreshTrace(testScheduler.timeSource.markNow())
        val result = trace.race(listOf(
            trace.attempt(Path.PRIMARY, 0) { awaitCancellation() },
            trace.attempt(Path.PRIMARY_TUNNEL, 250) { withTimeout(60) { awaitCancellation() } },
            trace.attempt(Path.MIRROR, 900) { delay(15); "ok" },
            trace.attempt(Path.MIRROR_TUNNEL, 1_200) { awaitCancellation() },
        ))
        val stats = trace.snapshot(isActive)
        assertEquals("ok", result.value)
        assertEquals(Outcome.SUCCESS, stats.outcome)
        assertEquals(915L, stats.durationMs)
        assertEquals(listOf(0L, 250L, 900L), stats.attempts.map { it.startMs })
        assertEquals(listOf(915L, 60L, 15L), stats.attempts.map { it.durationMs })
        assertEquals(listOf(Outcome.CANCELLED, Outcome.FAILED, Outcome.SUCCESS), stats.attempts.map { it.outcome })
        assertEquals(Path.MIRROR, stats.winner?.path)
        assertEquals(2, stats.winner?.planIndex)
        assertEquals(1, stats.cancelled)
        assertEquals(1, stats.notStarted)
    }

    @Test
    fun allFailedDoesNotCaptureSensitiveExceptionText() = runTest {
        val trace = RefreshTrace(testScheduler.timeSource.markNow())
        val privateText = "https://192.0.2.1/sub/SECRET?token=TOKEN x-hwid=DEVICE"
        assertFailsWith<SubscriptionException> {
            trace.race<Nothing>(listOf(
                trace.attempt(Path.PRIMARY, 0) { throw Exception(privateText) },
                trace.attempt(Path.PINNED, 1_500) { throw SubscriptionException("HTTP 504: $privateText") },
            ))
        }
        val stats = trace.snapshot(isActive)
        assertEquals(Outcome.FAILED, stats.outcome)
        assertEquals(2, stats.started)
        assertEquals(0, stats.cancelled)
        assertEquals(0, stats.notStarted)
        assertNull(stats.winner)
        assertTrue(listOf("https", "192.", "SECRET", "TOKEN", "hwid", "DEVICE").none { it in stats.toString() })
    }

    @Test
    fun callerCancelsOnlyRunningAttempts() = runTest {
        val trace = RefreshTrace(testScheduler.timeSource.markNow())
        val job = launch {
            trace.race<Nothing>(listOf(
                trace.attempt(Path.PRIMARY, 0) { awaitCancellation() },
                trace.attempt(Path.PRIMARY_TUNNEL, 250) { awaitCancellation() },
                trace.attempt(Path.MIRROR, 900) { awaitCancellation() },
            ))
        }
        delay(300)
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        val stats = trace.snapshot(job.isActive)
        assertEquals(Outcome.CANCELLED, stats.outcome)
        assertEquals(2, stats.started)
        assertEquals(2, stats.cancelled)
        assertEquals(1, stats.notStarted)
        assertEquals(listOf(300L, 50L), stats.attempts.map { it.durationMs })
        assertNull(stats.winner)
    }

    @Test
    fun twoCompletedResponsesHaveOneWinnerAndNoInventedCancellation() = runTest {
        val trace = RefreshTrace(testScheduler.timeSource.markNow())
        val answer = trace.race(listOf(
            trace.attempt(Path.PRIMARY, 0) { "a" },
            trace.attempt(Path.PRIMARY_TUNNEL, 0) { "b" },
        ))
        val stats = trace.snapshot(isActive)
        assertEquals(answer.index, stats.winner?.planIndex)
        assertEquals(2, stats.started)
        assertEquals(0, stats.cancelled)
        assertTrue(stats.attempts.all { it.outcome == Outcome.SUCCESS })
    }
}
