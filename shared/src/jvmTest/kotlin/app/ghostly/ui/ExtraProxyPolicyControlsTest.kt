package app.ghostly.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import app.ghostly.core.model.ExtraProxy
import app.ghostly.core.model.ExtraProxyKind
import app.ghostly.core.model.Server
import app.ghostly.core.model.ExtraProxyMode
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import app.ghostly.core.vpn.ExtraSocksPhase
import app.ghostly.core.vpn.ExtraSocksReason
import app.ghostly.core.vpn.ExtraSocksStatus
import app.ghostly.ui.screens.*
import kotlin.test.*

/** Drives the same policy controls as the settings page through accessibility actions; no window or VPN. */
@OptIn(ExperimentalComposeUiApi::class)
class ExtraProxyPolicyControlsTest {
    private val direct = ExtraProxyKind("vless", "tcp", "reality", "", false, false, "direct")
    private val cascade = direct.copy(routeFamily = "moscow")
    private fun tree(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::tree)
    private fun SemanticsNode.text() = config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ") { it.text }
    private fun SemanticsNode.click() = assertTrue(config[SemanticsActions.OnClick].action?.invoke() == true)

    @Test fun switchReportsRealModeAndUnsupportedPolicyCanAlwaysReturnToManual() {
        var row by mutableStateOf(ExtraProxy("test", port = 11086, serverName = "manual-anchor", autoKind = direct, autoCountry = "🇳🇱"))
        var reason by mutableStateOf<ExtraSocksReason?>(ExtraSocksReason.LOOPBACK_ONLY)
        var status by mutableStateOf<ExtraSocksStatus?>(null)
        val options = listOf(PolicyOption("nl", "🇳🇱", direct), PolicyOption("de", "🇩🇪", direct), PolicyOption("nl-relay", "🇳🇱", cascade))
        val scene = ImageComposeScene(width = 360, height = 620) { Column {
            ExtraProxyPolicyControls(row, reason, status, options,
                onMode = { row = row.copy(mode = it) }, onCountry = { row = row.copy(autoCountry = it) },
                onKind = { id -> row = row.copy(autoKind = options.single { it.serverId == id }.kind) })
        } }
        var n = 0L
        fun nodes(): List<SemanticsNode> {
            Snapshot.sendApplyNotifications()
            scene.render(++n * 16_000_000L).close()
            return scene.semanticsOwners.flatMap { tree(it.rootSemanticsNode) }
        }
        fun toggle(nodes: List<SemanticsNode>) = nodes.single { it.config.getOrNull(SemanticsProperties.Role) == Role.Switch }
        try {
            var ns = nodes()
            assertTrue(SemanticsProperties.Disabled in toggle(ns).config)
            assertEquals(ToggleableState.Off, toggle(ns).config[SemanticsProperties.ToggleableState])
            assertTrue(toggle(ns).text().contains("Менять при отказе"))
            assertTrue(toggle(ns).text().contains("локальной сети"))
            assertFalse(ns.any { it.text().contains("Страна выхода") })

            reason = null
            toggle(nodes()).click()
            ns = nodes()
            assertEquals(ToggleableState.On, toggle(ns).config[SemanticsProperties.ToggleableState])
            assertTrue(ns.any { it.text().contains("Ожидание запуска прокси") })
            val countries = ns.single { it.config.getOrNull(SemanticsProperties.Role) == Role.DropdownList && it.text().contains("Страна выхода") }
            assertTrue(countries.text().contains("Нидерланды"))
            countries.click()
            ns = nodes()
            ns.single { it.text() == "Германия" && SemanticsActions.OnClick in it.config }.click()
            ns = nodes()
            assertEquals("🇩🇪", row.autoCountry)
            assertEquals(direct, row.autoKind)
            assertEquals(11086, row.port)
            val oneKind = ns.single { it.config.getOrNull(SemanticsProperties.Role) == Role.DropdownList && it.text().contains("Тип подключения") }
            assertTrue(SemanticsProperties.Disabled in oneKind.config)
            row = row.copy(autoCountry = "🇳🇱")
            nodes().single { it.config.getOrNull(SemanticsProperties.Role) == Role.DropdownList && it.text().contains("Тип подключения") }.click()
            nodes().single { it.text() == cascade.displayLabel() && SemanticsActions.OnClick in it.config }.click()
            assertEquals(cascade, row.autoKind)
            assertEquals("🇳🇱", row.autoCountry)
            assertEquals(11086, row.port)

            status = ExtraSocksStatus(ExtraSocksPhase.ACTIVE, "confirmed-target")
            assertTrue(nodes().any { it.text().contains("confirmed-target") })
            status = ExtraSocksStatus(ExtraSocksPhase.RECONNECT_REQUIRED, "old-target")
            ns = nodes()
            assertTrue(ns.any { it.text().contains("Переподключи VPN") })
            assertFalse(ns.any { it.text().contains("old-target") || it.text().contains("manual-anchor") })
            reason = ExtraSocksReason.SOCKS_ONLY
            ns = nodes()
            assertFalse(SemanticsProperties.Disabled in toggle(ns).config)
            assertTrue(ns.any { it.text().contains("SOCKS5 вместо HTTP") })
            toggle(ns).click()
            assertEquals(ExtraProxyMode.MANUAL, row.mode)
            assertFalse(nodes().any { it.text().contains("Тип подключения") })
        } finally { scene.close() }
    }

    @Test fun menuUsesExitFlagsAndNeverOffersAnAmbiguousOrNonDialableEntry() {
        val outbound = buildJsonObject { put("protocol", "vless") }
        val server = Server("direct", "🇳🇱 Base", "vless", outbound = outbound)
        val relay = server.copy(id = "relay", name = "🇷🇺 🤝 🇳🇱 Relay")
        val duplicate = server.copy(id = "collision", name = "🇩🇪 First")
        val options = policyOptions(listOf(server, relay, server.copy(id = "twin"), duplicate,
            duplicate.copy(name = "🇩🇪 Second"), server.copy(id = "missing", outbound = null),
            server.copy(id = "no-country", name = "Unnamed"), server.copy(id = "auto", protocol = "balancer")))
        assertEquals(listOf("direct", "relay"), options.map { it.serverId })
        assertEquals(setOf("🇳🇱"), options.map { it.country }.toSet())
        assertEquals(setOf("direct", "cascade"), options.map { it.kind.routeFamily }.toSet())
    }

    @Test fun staleTargetsNeverOverrideDisabledBlockedOrPendingStates() {
        for (phase in ExtraSocksPhase.entries) {
            val status = ExtraSocksStatus(phase, "runtime-winner")
            assertEquals(phase == ExtraSocksPhase.ACTIVE, policyStatus(true, null, status).text.contains("runtime-winner"))
            assertFalse(policyStatus(false, null, status).text.contains("runtime-winner"))
            for (reason in ExtraSocksReason.entries) {
                val blocked = policyStatus(true, reason, status)
                assertFalse(blocked.text.contains("runtime-winner"))
                assertEquals(policyReason(reason), blocked.text)
                assertTrue(canTogglePolicy(ExtraProxyMode.FAILOVER, reason))
                assertFalse(canTogglePolicy(ExtraProxyMode.MANUAL, reason))
            }
        }
        for (phase in listOf(ExtraSocksPhase.NO_CANDIDATES, ExtraSocksPhase.NO_HEALTHY)) {
            val message = policyStatus(true, null, ExtraSocksStatus(phase))
            assertEquals(PolicyTone.ERROR, message.tone)
            assertTrue(message.text.contains("Новые соединения закрыты"))
        }
        assertNotEquals(PolicyTone.GOOD, policyStatus(true, null, ExtraSocksStatus(ExtraSocksPhase.ACTIVE)).tone)
        assertNotEquals(direct.displayLabel(), cascade.displayLabel())
    }
}
