package app.ghostly.ui.screens

import androidx.compose.runtime.mutableStateOf
import app.ghostly.core.mihomo.ProxyGroupInfo
import app.ghostly.core.model.POOL_RESERVE
import app.ghostly.core.model.POOL_WL
import app.ghostly.core.model.Ping
import app.ghostly.core.model.Server
import app.ghostly.i18n.L10n
import app.ghostly.ui.countryFlag
import app.ghostly.ui.matchesQuery
import kotlin.random.Random
import kotlin.test.*

class ProfileRowProjectionTest {
    private val servers = List(96) { i ->
        val flag = listOf("🇩🇪", "🇫🇮", "🇵🇱", "")[i % 4]
        Server(i.toString(), "$flag node ${i % 17}", if (i % 19 == 0) "balancer" else "vless",
            pool = when { i % 7 == 0 -> POOL_RESERVE; i % 5 == 0 -> POOL_WL; else -> null })
    }
    private fun group(name: String, members: List<String>) = ProxyGroupInfo(name, "Selector", null, members, emptyMap(), emptySet())
    private val groups = listOf(
        group("Reserve", servers.filter { it.isPublicReserve }.map { it.name }),
        group("Main", listOf("Reserve", servers[1].name, servers[2].name)),
    )

    @Test fun cachedRowsMatchTheOriginalIntervalsAndExactObjectsForAllSorts() {
        val q = mutableStateOf("")
        val order = mutableStateOf(Sort.LIST)
        val pings = mutableStateOf<Map<String, Ping>>(emptyMap())
        val random = Random(3281)
        repeat(5) { generation ->
            val rows = servers.shuffled(random).map { it.copy(host = "node-$generation.invalid") }
            val projection = ProfileRowProjection(rows, { groups }, { q.value }, { order.value }, { pings.value })
            for (sort in Sort.entries) for (query in listOf("", " ", "node", "DE", "LTE", "nonexistent")) {
                q.value = query
                order.value = sort
                pings.value = rows.associate { it.id to Ping(random.nextLong(-2, 5), generation.toLong()) }
                fun sorted(items: List<Server>) = when (sort) {
                    Sort.LIST -> items
                    Sort.NAME -> items.orderedByName()
                    Sort.PING -> items.orderedByPing(pings.value)
                }
                val (reserves, others) = rows.partition { it.isPublicReserve }
                val hidden = if (query.isBlank()) groups.flatMap { it.members }.toSet() else emptySet()
                val original = sorted(others.filter { it.matchesQuery(query) && it.name !in hidden })
                    .countryBlocks(grouped = sort != Sort.PING)
                assertEquals(original.map { it.section }, projection.blocks.map { it.section })
                assertEquals(original.map { it.servers.map(Server::id) }, projection.blocks.map { it.servers.map(Server::id) })
                original.zip(projection.blocks).forEach { (old, new) ->
                    old.servers.zip(new.servers).forEach { (o, n) -> assertSame(o, n) }
                }
                val oldReserves = sorted(reserves.filter { it.matchesQuery(query) }).groupBy { it.countryFlag() }
                assertEquals(oldReserves.entries.toList(), projection.reserveCountries.entries.toList())
            }
            assertEquals(listOf("Main"), projection.visibleGroups.map { it.name })
            assertTrue("Reserve" !in projection.visibleGroups.single().members)
        }
    }

    @Test fun liveGroupDelayUpdatesItsRowButOnlyChangedMembershipRefiltersServers() {
        val members = mutableStateOf(listOf(group("Group", listOf(servers[1].name))))
        val projection = ProfileRowProjection(servers, { members.value }, { "" }, { Sort.LIST }, { emptyMap() })
        val before = projection.blocks
        assertTrue(before.flatMap { it.servers }.none { it.name == servers[1].name })
        members.value = listOf(members.value.single().copy(delays = mapOf(servers[1].name to 17)))
        assertSame(before, projection.blocks)
        assertEquals(17, projection.visibleGroups.single().delays[servers[1].name])
        members.value = listOf(group("Group", listOf(servers[2].name)))
        assertTrue(projection.blocks.flatMap { it.servers }.any { it.name == servers[1].name })
        assertTrue(projection.blocks.flatMap { it.servers }.none { it.name == servers[2].name })
    }

    @Test fun delaysAreNotEvenReadUntilPingSortAndTranslatedSearchRemainsLive() {
        val q = mutableStateOf("")
        val sort = mutableStateOf(Sort.NAME)
        val delays = mutableStateOf<Map<String, Ping>>(emptyMap())
        var pingReads = 0
        val projection = ProfileRowProjection(servers, { emptyList() }, { q.value }, { sort.value }) {
            pingReads++; delays.value
        }
        try {
            val first = projection.blocks
            val reserves = projection.reserveCountries
            repeat(20) { i ->
                delays.value = mapOf("0" to Ping(i.toLong(), i.toLong()))
                assertSame(first, projection.blocks)
                assertSame(reserves, projection.reserveCountries)
            }
            assertEquals(0, pingReads)
            sort.value = Sort.PING
            projection.blocks
            assertTrue(pingReads > 0)
            q.value = "Suomi"
            assertTrue(projection.blocks.isEmpty())
            L10n.install("en", mapOf("Финляндия" to "Suomi"))
            assertTrue(projection.blocks.flatMap { it.servers }.isNotEmpty())
            assertTrue(projection.blocks.flatMap { it.servers }.all { it.countryFlag() == "🇫🇮" })
        } finally { L10n.install("ru", emptyMap()) }
    }
}
