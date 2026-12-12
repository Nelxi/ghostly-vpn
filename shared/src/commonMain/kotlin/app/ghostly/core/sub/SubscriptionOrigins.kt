package app.ghostly.core.sub

import io.ktor.client.plugins.api.SendingRequest
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.util.AttributeKey

internal fun Url.sameSubscriptionOrigin(other: Url): Boolean =
    protocol == other.protocol && host.equals(other.host, ignoreCase = true) && port == other.port

/** Attestation is a Ghostly-only operation, never part of another provider's HWID contract. */
internal fun mayAttest(original: Url, responder: Url): Boolean =
    original.protocol == URLProtocol.HTTPS && original.port == 443 &&
        original.user == null && original.password == null &&
        responder.user == null && responder.password == null && original.sameSubscriptionOrigin(responder) &&
        original.host.lowercase().removePrefix("www.") in setOf(GhostlyDomains.MAIN, GhostlyDomains.COM)

/** Each explicit subscription, built-in mirror and pinned node owns an independent request chain. */
internal val SubscriptionOrigins = createClientPlugin("SubscriptionOrigins") {
    val first = AttributeKey<Url>("SubscriptionOrigins.first")
    onRequest { request, _ -> request.attributes.put(first, request.url.build()) }
    on(SendingRequest) { request, _ ->
        val origin = request.attributes.getOrNull(first)
        if (origin != null && origin.sameSubscriptionOrigin(request.url.build())) return@on
        // Never forward the body of an attestation POST. A redirected GET still works for plain feeds.
        if (request.method != HttpMethod.Get) throw SubscriptionException("Cross-origin submission refused")
        val headers = request.headers
        headers.remove("x-hwid")
        headers.remove("x-device-os")
        headers.remove("x-ver-os")
        headers.remove("x-device-model")
        headers.remove("x-net")
        headers.remove(HttpHeaders.AcceptLanguage)
        // The Happ UA repeats the model and OS. Preserve format negotiation, not device details.
        val agent = headers[HttpHeaders.UserAgent]
        if (agent != null && agent.startsWith("Happ/")) {
            headers[HttpHeaders.UserAgent] = agent.substringBefore(' ')
        }
    }
}
