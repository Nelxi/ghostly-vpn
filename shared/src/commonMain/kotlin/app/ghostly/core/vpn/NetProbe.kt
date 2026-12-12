package app.ghostly.core.vpn

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What the network itself lets through, measured outside the tunnel. */
enum class NetMode {
    /** Foreign sites answer: no white lists, a regular server should work. */
    OPEN,

    /** Only Russian (white-listed) sites answer: the operator's white lists are on. */
    WHITELIST,

    /** Nothing answers, not even Yandex: no internet at all (unpaid, mobile data off, no signal). */
    OFFLINE,
}

/**
 * The white-list test: a TLS handshake straight to well-known sites, bypassing the tunnel.
 * A foreign site that completes a handshake proves the white lists are off; Yandex / VK answering
 * while every foreign site stays silent proves they are on; nobody answering means no internet.
 * A handshake (not a bare TCP connect) is what counts: white lists often let the SYN through and
 * then drop the payload.
 */
object NetProbe {
    val RUSSIAN = listOf("ya.ru", "vk.ru")
    val FOREIGN = listOf("www.google.com", "one.one.one.one", "www.wikipedia.org")
    const val TIMEOUT_MS = 3500

    fun classify(russianOk: Int, foreignOk: Int): NetMode = when {
        foreignOk > 0 -> NetMode.OPEN
        russianOk > 0 -> NetMode.WHITELIST
        else -> NetMode.OFFLINE
    }

    /** One deadline for the whole round. A foreign success is conclusive, a local one alone is not. */
    suspend fun run(tls: suspend (host: String, timeoutMs: Int) -> Long): NetMode {
        var russianOk = 0
        var foreignOk = 0
        withTimeoutOrNull(TIMEOUT_MS.toLong()) {
            val hosts = RUSSIAN + FOREIGN
            val replies = Channel<Pair<String, Boolean>>(hosts.size)
            val jobs = hosts.map { host -> launch { replies.send(host to (tls(host, TIMEOUT_MS) > 0)) } }
            var foreignLeft = FOREIGN.size
            for (i in hosts.indices) {
                val (host, ok) = replies.receive()
                if (host in FOREIGN) {
                    foreignLeft--
                    if (ok) foreignOk++
                } else if (ok) russianOk++
                if (foreignOk > 0 || (foreignLeft == 0 && russianOk > 0)) break
            }
            jobs.forEach { it.cancel() }
        }
        return classify(russianOk, foreignOk)
    }
}
