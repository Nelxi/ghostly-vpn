package app.ghostly.ui.screens

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import app.ghostly.core.model.Ping
import app.ghostly.core.model.Profile
import app.ghostly.core.model.SubscriptionInfo
import app.ghostly.core.vpn.Traffic
import app.ghostly.i18n.L10n
import app.ghostly.ui.Format
import app.ghostly.ui.components.OrbState
import app.ghostly.ui.components.ShowClock
import app.ghostly.ui.components.ringLeft
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class HomeLiveStateTest {
    @Test fun projectedPingIgnoresOtherServersAndNewTimestampsButTracksThisSelection() {
        val pings = mutableStateOf(mapOf("a" to Ping(31, 1)))
        val pending = mutableStateOf(emptySet<String>())
        val clock = mutableLongStateOf(1L)
        val traffic = mutableStateOf(Traffic())
        val a = HomeLiveState(clock, traffic, pings, pending, "a")
        val b = HomeLiveState(clock, traffic, pings, pending, "b")
        val absent = HomeLiveState(clock, traffic, pings, pending, null)
        var aInvalidated = 0
        val observer = SnapshotStateObserver { it() }
        observer.start()
        try {
            observer.observeReads(Unit, { aInvalidated++ }) { assertEquals(31L, a.ping); assertFalse(a.pinging) }
            Snapshot.withMutableSnapshot {
                pings.value = mapOf("a" to Ping(31, 2), "b" to Ping(-1, 3))
                pending.value = setOf("b")
                clock.longValue++
                traffic.value = Traffic(1, 2, 3, 4)
            }
            assertEquals(0, aInvalidated)
            assertEquals(-1L, b.ping)
            assertTrue(b.pinging)
            assertNull(absent.ping)
            assertFalse(absent.pinging)
            Snapshot.withMutableSnapshot { pings.value = emptyMap(); pending.value = setOf("a") }
            assertEquals(1, aInvalidated)
            assertNull(a.ping)
            assertTrue(a.pinging)
        } finally { observer.stop() }
    }

    @Test fun greetingObservesDaypartOffsetShowClockAndTranslationButNotEachSecond() {
        val hour = 3_600_000L
        val clock = mutableLongStateOf(4 * hour + 59 * 60_000L)
        var offset = 0
        val text = homeGreeting(clock) { offset }
        val observer = SnapshotStateObserver { it() }
        val saved = ShowClock.wallMs
        observer.start()
        try {
            ShowClock.wallMs = null
            L10n.install("ru", emptyMap())
            var invalidations = 0
            observer.observeReads(Unit, { invalidations++ }) { assertEquals("Доброй ночи", text.value) }
            Snapshot.withMutableSnapshot { clock.longValue += 1000 }
            assertEquals(0, invalidations)
            Snapshot.withMutableSnapshot { clock.longValue = 5 * hour }
            assertEquals(1, invalidations)
            assertEquals("Доброе утро", text.value)
            offset = 7 * 60
            clock.longValue++
            assertEquals("Добрый день", text.value)
            ShowClock.wallMs = 18 * hour
            assertEquals("Добрый вечер", text.value)
            L10n.install("en", mapOf("Добрый вечер" to "Good evening"))
            assertEquals("Good evening", text.value)
        } finally { observer.stop(); ShowClock.wallMs = saved; L10n.install("ru", emptyMap()) }
    }

    @Test fun subscriptionKeepsFractionBitsExpiryEdgesAndMinuteRelativeAge() {
        val day = 86_400_000L
        val expires = 200L * day / 1000
        val clock = mutableLongStateOf(0)
        val profile = Profile("p", "Plan", info = SubscriptionInfo(1, 2, 1024, expires))
        val view = subscriptionClockView(profile, clock) { 120 }
        for (left in listOf(31 * day, 3 * day, 3 * day - 1, day, day - 1, 3_600_001, 3_600_000, 1, 0, -1)) {
            clock.longValue = expires * 1000 - left
            val (num, unit, frac) = ringLeft(left)
            assertEquals(frac.toRawBits(), view.value.fraction.toRawBits())
            assertEquals(if (left <= 0) "Истекла" else "$num $unit", view.value.head)
            assertEquals(when { left <= 0 -> ExpiryTone.EXPIRED; left < 3 * day -> ExpiryTone.SOON; else -> ExpiryTone.NORMAL }, view.value.tone)
            assertEquals(if (left > 0) "до ${Format.dateShort(expires, 120)}" else "3 Б из 1 КБ", view.value.sub)
        }
        val noInfo = subscriptionClockView(profile.copy(info = null, updatedAt = 123), clock) { 0 }
        listOf(-1L, 0, 59_999, 60_000, 3_600_000, day).forEach {
            clock.longValue = 123 + it
            assertEquals(Format.updatedAgo(123, 123 + it), noInfo.value.sub)
        }
        val unlimited = subscriptionClockView(profile.copy(info = SubscriptionInfo(download = 7)), clock) { error("unused offset") }
        val before = unlimited.value
        clock.longValue = Long.MAX_VALUE
        assertSame(before, unlimited.value)
        assertEquals(SubscriptionClockView("Бессрочно", "7 Б · ∞", 1f, ExpiryTone.NORMAL), before)
    }

    @Test fun trafficSamplerRunsAtTheLeafAndKeepsOriginalFrameAndResetSemantics() = runTest {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(object : AbstractApplier<Unit>(Unit) {
            override fun insertTopDown(index: Int, instance: Unit) {}
            override fun insertBottomUp(index: Int, instance: Unit) {}
            override fun remove(index: Int, count: Int) {}
            override fun move(from: Int, to: Int, count: Int) {}
            override fun onClear() {}
        }, recomposer)
        var now = 0L
        fun frame() {
            Snapshot.sendApplyNotifications()
            testScheduler.runCurrent()
            now += 16_666_667
            clock.sendFrame(now)
            testScheduler.runCurrent()
        }
        val samples = mutableStateOf(Traffic())
        val orb = mutableStateOf(OrbState.IDLE)
        val down = mutableStateListOf<Float>()
        val up = mutableStateListOf<Float>()
        var outer = 0
        try {
            composition.setContent {
                SideEffect { outer++ }
                RecordHomeTraffic(samples, orb.value, down, up)
            }
            frame()
            assertTrue(up.isEmpty())
            orb.value = OrbState.CONNECTED
            frame()
            val parentAtConnect = outer
            for (i in 1L..60L) {
                samples.value = Traffic(upSpeed = i, downSpeed = i * 2)
                frame()
            }
            assertEquals((13..60).map { it.toFloat() }, up.toList())
            assertEquals((13..60).map { it * 2f }, down.toList())
            assertEquals(parentAtConnect, outer, "traffic samples re-entered the parent composition")
            // A new sample with identical speeds but different totals still appends.
            samples.value = samples.value.copy(upTotal = 1)
            frame()
            assertEquals(listOf(60f, 60f), up.takeLast(2))
            // A simultaneous new sample and disconnect must append first, then clear, just as on entry.
            samples.value = Traffic(upSpeed = 99L)
            orb.value = OrbState.IDLE
            frame()
            assertTrue(up.isEmpty())
            assertTrue(down.isEmpty())
        } finally {
            composition.dispose()
            recomposer.cancel()
            runner.cancelAndJoin()
        }
    }
}
