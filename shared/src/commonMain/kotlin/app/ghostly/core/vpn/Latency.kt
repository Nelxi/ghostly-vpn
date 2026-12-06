package app.ghostly.core.vpn

/** Settles the delay from fresh samples taken through the same connection. */
object Latency {
    /** Samples taken on the already open connection after the warm-up request. */
    const val SAMPLES = 3

    /** Median of the successful samples (the middle one, or the lower middle for an even count); -1 if none. */
    fun settle(samples: List<Long>): Long {
        val ok = samples.filter { it > 0 }.sorted()
        if (ok.isEmpty()) return -1
        return ok[(ok.size - 1) / 2]
    }

}
