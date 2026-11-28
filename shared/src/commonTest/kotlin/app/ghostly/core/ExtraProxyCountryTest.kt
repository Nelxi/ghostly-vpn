package app.ghostly.core

import app.ghostly.core.link.LinkParser
import app.ghostly.core.model.POOL_WL
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ExtraProxyCountryTest {
    private fun server(id: String, country: String, network: String = "tcp", vision: Boolean = true) =
        LinkParser.parse("vless://11111111-2222-3333-4444-555555555555@$id.example:443?type=$network&security=reality&pbk=test&sni=example.com" +
            (if (vision) "&flow=xtls-rprx-vision" else "") + "#$country $id", id)!!

    @Test fun countryChangeKeepsVisionRegardlessOfCandidateOrder() {
        val current = server("fi-vision", "🇫🇮")
        val vision = server("nl-vision", "🇳🇱")
        val plain = server("nl-plain", "🇳🇱", vision = false)
        val xhttp = server("nl-xhttp", "🇳🇱", "xhttp", vision = false)
        assertEquals(vision, extraProxyCountryTarget(current, listOf(xhttp, plain, vision)))
        assertEquals(plain, extraProxyCountryTarget(current.copy(outbound = plain.outbound), listOf(vision, plain)))
    }

    @Test fun providerConfigUsesActualTransportAndFlowWhenDisplayMetadataIsMissing() {
        fun configServer(id: String, country: String, network: String, vision: Boolean) =
            server(id, country, network, vision).let { s -> s.copy(transport = null, security = null,
                outbound = null, config = buildJsonObject { put("outbounds", JsonArray(listOf(s.outbound!!))) }) }
        val current = configServer("fi-vision", "🇫🇮", "tcp", true)
        val vision = configServer("nl-vision", "🇳🇱", "tcp", true)
        val xhttp = configServer("nl-xhttp", "🇳🇱", "xhttp", false)
        assertEquals(vision, extraProxyCountryTarget(current, listOf(xhttp, vision)))
    }

    @Test fun absentMatchingTypeDoesNotFallBackToAnotherTransportOrFlow() {
        val current = server("fi-vision", "🇫🇮")
        assertNull(extraProxyCountryTarget(current, listOf(server("nl-xhttp", "🇳🇱", "xhttp", false))))
        assertNull(extraProxyCountryTarget(current, listOf(server("nl-plain", "🇳🇱", vision = false))))
        assertNull(extraProxyCountryTarget(current, emptyList()))
    }

    @Test fun countryChangePreservesWhitelistPoolAndAcceptsRawAsTcpAlias() {
        val current = server("fi-lte", "🇫🇮").copy(pool = POOL_WL)
        val regular = server("nl-regular", "🇳🇱")
        val lte = server("nl-lte", "🇳🇱", "raw").copy(pool = POOL_WL)
        assertEquals(lte, extraProxyCountryTarget(current, listOf(regular, lte)))
        assertNull(extraProxyCountryTarget(current, listOf(regular)))
    }
}
