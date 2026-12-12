package app.ghostly.core.vpn

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class NetProbeTest {
    @Test
    fun foreignSiteAnsweringMeansNoWhiteLists() {
        assertEquals(NetMode.OPEN, NetProbe.classify(russianOk = 2, foreignOk = 1))
        // Yandex down for a moment while Google answers: still open.
        assertEquals(NetMode.OPEN, NetProbe.classify(russianOk = 0, foreignOk = 2))
    }

    @Test
    fun onlyRussianSitesMeansWhiteLists() {
        assertEquals(NetMode.WHITELIST, NetProbe.classify(russianOk = 1, foreignOk = 0))
        assertEquals(NetMode.WHITELIST, NetProbe.classify(russianOk = 2, foreignOk = 0))
    }

    @Test
    fun nothingAnsweringMeansNoInternet() {
        assertEquals(NetMode.OFFLINE, NetProbe.classify(russianOk = 0, foreignOk = 0))
    }

    @Test
    fun runProbesEveryHost() = runTest {
        val asked = mutableListOf<String>()
        val whiteListed = NetProbe.run { host, _ -> asked += host; if (host in NetProbe.RUSSIAN) 40 else -1 }
        assertEquals(NetMode.WHITELIST, whiteListed)
        assertEquals((NetProbe.RUSSIAN + NetProbe.FOREIGN).toSet(), asked.toSet())
        assertEquals(NetMode.OPEN, NetProbe.run { host, _ -> if (host == "www.google.com") 80 else -1 })
        assertEquals(NetMode.OFFLINE, NetProbe.run { _, _ -> -1 })
    }

    @Test
    fun firstForeignSuccessCancelsEveryStraggler() = runTest {
        val winner = NetProbe.FOREIGN.last()
        val cancelled = mutableSetOf<String>()
        val mode = NetProbe.run { host, timeout ->
            assertEquals(NetProbe.TIMEOUT_MS, timeout)
            if (host == winner) {
                delay(35)
                35L
            } else try {
                awaitCancellation()
            } finally {
                cancelled += host
            }
        }
        assertEquals(NetMode.OPEN, mode)
        assertEquals(35L, currentTime)
        assertEquals((NetProbe.RUSSIAN + NetProbe.FOREIGN).toSet() - winner, cancelled)
    }

    @Test
    fun fastLocalSuccessDoesNotMaskLaterForeignSuccess() = runTest {
        val mode = NetProbe.run { host, _ ->
            when (host) {
                NetProbe.RUSSIAN.first() -> 10L
                NetProbe.FOREIGN.first() -> { delay(80); 80L }
                else -> -1L
            }
        }
        assertEquals(NetMode.OPEN, mode)
        assertEquals(80L, currentTime)
    }

    @Test
    fun deadlineKeepsPartialEvidenceAndCancelsPendingProbes() = runTest {
        var closed = 0
        val mode = NetProbe.run { host, _ ->
            try {
                if (host == NetProbe.RUSSIAN.first()) 5L else awaitCancellation()
            } finally {
                closed++
            }
        }
        assertEquals(NetMode.WHITELIST, mode)
        assertEquals(NetProbe.TIMEOUT_MS.toLong(), currentTime)
        assertEquals(NetProbe.RUSSIAN.size + NetProbe.FOREIGN.size, closed)
        assertEquals(NetMode.OFFLINE, NetProbe.run { _, _ -> awaitCancellation() })
        assertEquals(2L * NetProbe.TIMEOUT_MS, currentTime)
    }

    @Test
    fun callerCancellationIsNotAnOfflineResult() = runTest {
        var closed = 0
        var published: NetMode? = null
        val round = async {
            published = NetProbe.run { _, _ ->
                try {
                    awaitCancellation()
                } finally {
                    closed++
                }
            }
        }
        runCurrent()
        round.cancelAndJoin()
        assertTrue(round.isCancelled)
        assertEquals(null, published)
        assertEquals(NetProbe.RUSSIAN.size + NetProbe.FOREIGN.size, closed)
    }
}
