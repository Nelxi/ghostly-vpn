package app.ghostly.core.sub

import io.ktor.http.Url
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SubscriptionOriginsTest {
    private val feed = Url("https://ghostlyvpn.com/sub/fixture")

    @Test
    fun redirectsCannotChangeSchemeHostOrEffectivePort() {
        assertTrue(feed.sameSubscriptionOrigin(Url("https://GHOSTLYVPN.COM:443/other")))
        assertFalse(feed.sameSubscriptionOrigin(Url("http://ghostlyvpn.com:443/sub/fixture")))
        assertFalse(feed.sameSubscriptionOrigin(Url("https://ghostlyvpn.com:8443/sub/fixture")))
        assertFalse(feed.sameSubscriptionOrigin(Url("https://other.invalid/sub/fixture")))
    }

    @Test
    fun attestationIsNotAProviderFeature() {
        val other = Url("https://other.invalid/sub/fixture")
        val mirror = Url("https://ghostlynex.fun/sub/fixture")
        assertTrue(mayAttest(feed, feed))
        assertTrue(mayAttest(mirror, mirror))
        assertFalse(mayAttest(feed, mirror))
        assertFalse(mayAttest(feed, other))
        assertFalse(mayAttest(other, other))
        assertFalse(mayAttest(other, feed))
    }
}
