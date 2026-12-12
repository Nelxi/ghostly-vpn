package app.ghostly.core.sub

import app.ghostly.core.account.Sha256
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

/** Share the first import until it has published a profile, when refresh can use the profile id. */
internal class FirstImports {
    private val pending = MutableStateFlow<Map<String, CompletableDeferred<Boolean>>>(emptyMap())

    suspend fun run(url: String, load: suspend (String) -> Boolean): Boolean {
        // Keep only an in-flight digest, including the complete path and query. Never key by host.
        val key = Sha256.hex(url)
        val result = CompletableDeferred<Boolean>()
        val existing = pending.getAndUpdate { if (key in it) it else it + (key to result) }[key]
        if (existing != null) return existing.await()

        var success = false
        try {
            success = load(url)
            return success
        } finally {
            // A cancelled waiter leaves the owner alone. A failed/cancelled owner unblocks every waiter.
            pending.update { it - key }
            result.complete(success)
        }
    }
}
