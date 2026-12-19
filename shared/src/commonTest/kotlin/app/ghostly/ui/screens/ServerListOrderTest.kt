package app.ghostly.ui.screens

import app.ghostly.core.model.POOL_WL
import app.ghostly.core.model.Ping
import app.ghostly.core.model.Server
import app.ghostly.ui.countryFlag
import app.ghostly.ui.section
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

class ServerListOrderTest {
    private fun server(id: Int, name: String, lte: Boolean = false, auto: Boolean = false) =
        Server(id.toString(), name, if (auto) "balancer" else "vless", pool = if (lte) POOL_WL else null)

    @Test fun relayedRowsGroupByExitAndKeepDirectFinlandAdjacent() {
        val list = listOf(server(0, "Auto", auto = true), server(1, "🇷🇺 🤝 🇫🇮", auto = true),
            server(2, "🇫🇮", auto = true), server(3, "🇷🇺 🤝 🇵🇱 1", auto = true),
            server(4, "🇷🇺 🤝 🇵🇱 2", auto = true), server(5, "🇷🇺 🤝 🇩🇪", auto = true),
            server(6, "🇷🇺 🤝 🇳🇱", auto = true)).map { s ->
                if (s.id == "0") s else s.copy(config = buildJsonObject {
                    putJsonObject("meta") { put("routeRow", s.id); put("routeMode", if (s.id == "2") "direct" else "moscow") }
                })
            }
        assertEquals(list.map { it.id }, list.countryBlocks(true).flatMap { it.servers }.map { it.id })
        assertEquals(listOf("🇫🇮", "🇵🇱", "🇩🇪", "🇳🇱"), list.countryBlocks(true).mapNotNull { it.section?.flag })
        val pings = list.associate { it.id to Ping(100 - it.id.toLong(), 1) }
        assertEquals(listOf("0", "6", "5", "4", "3", "2", "1"), list.orderedByPing(pings).map { it.id })
    }

    @Test fun flagsUseFirstAppearanceNotAlphabetAndNoFlagHasNoHeader() {
        val servers = listOf(
            server(0, "🇵🇱 first", true), server(1, "unflagged", true), server(2, "🇫🇮"),
            server(3, "without flag"), server(4, "🇵🇱 second"), server(5, "🇵🇱 third"), server(6, "🇫🇮 LTE"),
        )
        val blocks = servers.countryBlocks(true)
        assertEquals(listOf("3", "1", "4", "5", "0", "2", "6"), blocks.flatMap { b -> b.servers.map { it.id } })
        assertEquals(listOf("🇵🇱", "🇵🇱", "🇫🇮", "🇫🇮"), blocks.mapNotNull { it.section?.flag })
        assertEquals(listOf(false, true, false, true), blocks.mapNotNull { it.section?.lte })
        assertSame(servers, servers.countryBlocks(false).single().servers)
    }

    @Test fun singleSectionDoesNotReorderUnflaggedServers() {
        val list = listOf(server(1, "🇫🇮"), server(2, "LTE"), server(3, "🇫🇮"), server(4, "x"))
        val single = list.countryBlocks(true).single()
        assertSame(list, single.servers)
        assertEquals(null, single.section)
        assertEquals(0, emptyList<Server>().countryBlocks(true).size)
    }

    @Test fun tiedNamesAndPingsKeepProviderOrderIncludingFailedAndAutoRows() {
        val list = listOf(server(1, "b"), server(2, "а"), server(3, "А"), server(4, "b", auto = true), server(5, "d"))
        assertEquals(listOf("1", "4", "5", "2", "3"), list.orderedByName().map { it.id })
        val pings = mapOf("1" to Ping(-1, 4), "2" to Ping(17, 3), "3" to Ping(17, 1), "5" to Ping(0, 2))
        assertEquals(listOf("4", "2", "3", "1", "5"), list.orderedByPing(pings).map { it.id })
    }

    @Test fun refreshedRowsKeepKeysAndSelectedIdButUseTheNewServer() {
        val flags = listOf("🇫🇮", "", "🇵🇱", "🇩🇪", "🇳🇱", "🇧🇷")
        val rng = Random(371)
        var current = List(384) { server(it, flags[it % flags.size], it % 3 == 0, it % 17 == 0) }
        val selected = current[213].id
        repeat(12) { turn ->
            current = current.shuffled(rng).map { it.copy(host = "node-$turn.invalid") }
            val pings = current.associate { it.id to Ping(rng.nextLong(-2, 20), turn.toLong()) }
            val pingOrder = current.sortedWith(compareBy({ !it.isAuto }, { pings[it.id]?.takeIf(Ping::ok)?.ms ?: Long.MAX_VALUE }))
            assertEquals(pingOrder, current.orderedByPing(pings))
            val named = current.sortedBy { it.name.lowercase() }
            assertEquals(named, current.orderedByName())
            for (list in listOf(current, named, pingOrder)) {
                val group = list !== pingOrder
                val flagsInOrder = list.mapNotNull { it.countryFlag() }.distinct()
                val expected = if (!group) list else list.sortedWith(compareBy(
                    { s -> s.countryFlag()?.let { flagsInOrder.indexOf(it) } ?: -1 }, Server::isWhitelist,
                ))
                val blocks = list.countryBlocks(group)
                val actual = blocks.flatMap { it.servers }
                assertEquals(expected.map { it.id }, actual.map { it.id })
                assertSame(current.single { it.id == selected }, actual.single { it.id == selected })
                assertEquals(if (group) expected.mapNotNull { it.section() }.distinct() else emptyList(), blocks.mapNotNull { it.section })
            }
        }
    }
}
