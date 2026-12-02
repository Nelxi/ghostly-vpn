package app.ghostly.core.sub

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal data class SubscriptionAnswer<T>(val index: Int, val value: T, val failed: Set<Int>)

/** Only a usable subscription wins. An error on one route must not cancel the other routes. */
internal suspend fun <T> raceSubscription(attempts: List<suspend () -> T>): SubscriptionAnswer<T> = coroutineScope {
    require(attempts.isNotEmpty())
    val results = Channel<Pair<Int, Result<T>>>(attempts.size)
    val jobs = attempts.mapIndexed { index, attempt ->
        launch {
            val result = try {
                Result.success(attempt())
            } catch (e: Exception) {
                // Caller cancellation must propagate. A route's own timeout still counts as a
                // failed answer, otherwise the collector could wait forever for that route.
                currentCoroutineContext().ensureActive()
                Result.failure(e)
            }
            results.send(index to result)
        }
    }
    val failed = mutableSetOf<Int>()
    var error: Throwable? = null
    try {
        repeat(attempts.size) {
            val (index, result) = results.receive()
            if (result.isSuccess) {
                return@coroutineScope SubscriptionAnswer(index, result.getOrThrow(), failed.toSet())
            }
            failed += index
            val next = result.exceptionOrNull()!!
            // Keep the useful provider refusal if every route fails, without letting a mirror's
            // 403/404 or an unrelated HTML page terminate a healthy download on another route.
            if (error == null || (next as? SubscriptionException)?.definitive == true) error = next
        }
        throw error!!
    } finally {
        jobs.forEach { it.cancel() }
        results.close()
    }
}
