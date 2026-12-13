package app.ghostly.core.sub

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** One local snapshot: no subscription, device, destination, response, error text or wall-clock time. */
internal data class RefreshDiagnostics(
    val outcome: Outcome,
    val durationMs: Long,
    val planned: Int,
    val attempts: List<Attempt>,
    val winner: Attempt?,
) {
    enum class Path { PRIMARY, PRIMARY_TUNNEL, MIRROR, MIRROR_TUNNEL, PINNED }
    enum class Outcome { SUCCESS, FAILED, CANCELLED }

    data class Attempt(
        val planIndex: Int,
        val path: Path,
        val startMs: Long,
        val durationMs: Long,
        val outcome: Outcome,
    )

    val started get() = attempts.size
    val cancelled get() = attempts.count { it.outcome == Outcome.CANCELLED }
    val notStarted get() = planned - started
}

/** A slot has one writer. The parent takes its snapshot only after raceSubscription joins its children. */
internal class RefreshTrace(private val origin: TimeMark = TimeSource.Monotonic.markNow()) {
    private class Slot(var result: RefreshDiagnostics.Attempt? = null)
    private val slots = mutableListOf<Slot>()
    private var winnerIndex: Int? = null

    private fun elapsedMs() = origin.elapsedNow().inWholeMilliseconds

    fun <T> attempt(
        path: RefreshDiagnostics.Path,
        delayMs: Long,
        startEarly: Deferred<Unit>? = null,
        fetch: suspend () -> T,
    ): suspend () -> T {
        val index = slots.size
        val slot = Slot()
        slots += slot
        return {
            if (startEarly == null) delay(delayMs)
            else withTimeoutOrNull(delayMs) { startEarly.await() }
            // Measure one fetchOnce chain, not individual redirects, attestation requests or wire bytes.
            val start = elapsedMs()
            var outcome = RefreshDiagnostics.Outcome.FAILED
            try {
                fetch().also { outcome = RefreshDiagnostics.Outcome.SUCCESS }
            } finally {
                // A route's own timeout leaves this coroutine active; it is a failure, not a lost race.
                if (outcome != RefreshDiagnostics.Outcome.SUCCESS && !currentCoroutineContext().isActive) {
                    outcome = RefreshDiagnostics.Outcome.CANCELLED
                }
                slot.result = RefreshDiagnostics.Attempt(index, path, start, elapsedMs() - start, outcome)
            }
        }
    }

    suspend fun <T> race(
        attempts: List<suspend () -> T>,
        onFailure: (Int, Throwable) -> Unit = { _, _ -> },
    ): SubscriptionAnswer<T> = raceSubscription(attempts, onFailure).also { winnerIndex = it.index }

    fun snapshot(active: Boolean): RefreshDiagnostics {
        val winner = if (active) winnerIndex?.let { slots[it].result } else null
        val outcome = when {
            !active -> RefreshDiagnostics.Outcome.CANCELLED
            winner != null -> RefreshDiagnostics.Outcome.SUCCESS
            else -> RefreshDiagnostics.Outcome.FAILED
        }
        return RefreshDiagnostics(outcome, elapsedMs(), slots.size, slots.mapNotNull { it.result }, winner)
    }
}
