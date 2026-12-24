package app.ghostly.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import app.ghostly.ui.components.LocalAmbientTime
import app.ghostly.ui.theme.LocalReduceMotion
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.nanoseconds

/** Paired real Compose renderers, stepped with identical frame timestamps. No window, network or VPN. */
@OptIn(ExperimentalComposeUiApi::class, kotlin.time.ExperimentalTime::class)
class DesktopTravelEquivalenceTest {
    private enum class Page { A, B, C }
    private data class Trace(
        val pixels: List<String>,
        val lifecycle: List<String>,
        val retainedEdits: List<Int?>,
        val liveAtEnd: Set<Page>,
        val invisibleDecorDraws: Int,
    )

    @Test fun normalTransitionMatchesReference() = compare(false)
    @Test fun reducedMotionMatchesReference() = compare(true)

    @Test fun independentExitsPreserveSingleClickPixelsAndLifecycle() {
        for (reduce in listOf(false, true)) {
            val reference = runTrace(true, reduce, singleChange = true)
            val candidate = runTrace(true, reduce, independentExits = true, singleChange = true)
            assertEquals(reference.lifecycle, candidate.lifecycle)
            assertEquals(reference.pixels, candidate.pixels)
        }
    }

    @Test fun independentExitsRetainInterruptedPageInputsAndLifecycle() {
        val reference = runTrace(true, false)
        val candidate = runTrace(true, false, independentExits = true)
        assertEquals(reference.retainedEdits, candidate.retainedEdits)
        assertEquals(reference.lifecycle, candidate.lifecycle)
        assertEquals(reference.liveAtEnd, candidate.liveAtEnd)
    }

    @Test fun diagnoseDecorativeDrawsWhileOutgoingPageIsInvisible() {
        for (reduce in listOf(false, true)) {
            val reference = runTrace(true, reduce)
            val experimental = runTrace(true, reduce, freezeExperimental = true)
            assertEquals(reference.retainedEdits, experimental.retainedEdits)
            assertEquals(reference.lifecycle, experimental.lifecycle)
            assertEquals(reference.liveAtEnd, experimental.liveAtEnd)
            assertEquals(reference.pixels, experimental.pixels)
            assertTrue(experimental.invisibleDecorDraws < reference.invisibleDecorDraws, "Decorative redraws should drop")
            println("hidden decorative draw callbacks: reduced=$reduce stock=${reference.invisibleDecorDraws} scopedClock=${experimental.invisibleDecorDraws}")
        }
    }

    private fun compare(reduce: Boolean) {
        val reference = runTrace(false, reduce)
        val candidate = runTrace(true, reduce)
        assertTrue(reference.pixels.distinct().size > 5, "The fixture must exercise real changing frames")
        assertEquals(listOf(9, 9, 7), reference.retainedEdits, "A -> B -> A dropped an in-progress edit in the reference")
        assertEquals(setOf(Page.C), reference.liveAtEnd, "The held pages must eventually be disposed")
        assertEquals(reference.retainedEdits, candidate.retainedEdits, "Interrupted return lost local page input")
        assertEquals(reference.lifecycle, candidate.lifecycle, "Changed mount/disposal timing")
        assertEquals(reference.liveAtEnd, candidate.liveAtEnd)
        assertEquals(reference.pixels, candidate.pixels, "A captured frame differs")
    }

    private fun runTrace(candidate: Boolean, reduce: Boolean, freezeExperimental: Boolean = false,
                         independentExits: Boolean = false, singleChange: Boolean = false): Trace {
        val ambient = mutableLongStateOf(0L)
        var invisibleDecorDraws = 0
        var target by mutableStateOf(Page.A)
        var frame = 0
        val events = mutableListOf<String>()
        val pixels = mutableListOf<String>()
        val live = mutableMapOf<Page, androidx.compose.runtime.MutableIntState>()
        val retained = mutableListOf<Int?>()
        val scene = ImageComposeScene(width = 84, height = 72, density = Density(1.25f)) {
            CompositionLocalProvider(LocalReduceMotion provides reduce, LocalAmbientTime provides ambient) {
                val move = rememberPageMove(target)
                Box(Modifier.fillMaxSize().background(Color(0xFF142244))) {
                    AnimatedContent(
                        targetState = target,
                        transitionSpec = { if (candidate) travelSpec() else ContentTransform(
                            targetContentEnter = EnterTransition.None,
                            initialContentExit = scaleOut(tween(PAGE_MS + 700), targetScale = 1f),
                            sizeTransform = SizeTransform(clip = false),
                        ) },
                        modifier = Modifier.fillMaxSize(),
                    ) { page ->
                        val edit = remember { mutableIntStateOf(0) }
                        DisposableEffect(page) {
                            live[page] = edit
                            events += "+$page@$frame"
                            onDispose { live.remove(page); events += "-$page@$frame" }
                        }
                        val leaving = page != target
                        val pageMove = if (independentExits) rememberPageExitMove(move, leaving) else move
                        val clock = rememberTravelDecorClock(pageMove, leaving, desktop = freezeExperimental)
                        CompositionLocalProvider(LocalAmbientTime provides clock) {
                        val decorClock = LocalAmbientTime.current
                        Canvas(Modifier.fillMaxSize().travel(this@AnimatedContent, pageMove, leaving)) {
                            if (Snapshot.withoutReadObservation { leaving && move.progress.value > 0.8f }) invisibleDecorDraws++
                            val phase = (decorClock.value % 1600L) / 1600f
                            val x = 6f + page.ordinal * 13 + edit.intValue
                            val ink = when (page) {
                                Page.A -> Color(0xDDE84C56)
                                Page.B -> Color(0xB377F8AB)
                                Page.C -> Color(0xD85FB9FF)
                            }
                            drawRect(ink, Offset(x, 6f), Size(41f, 43f))
                            drawCircle(Color(0x88DAF0FF), 15f, Offset(x + 24f + 6f * phase, 37f))
                        }
                        }
                    }
                }
            }
        }
        try {
            // Interrupt before the first exit is finished, then interrupt B again with a third target.
            for (i in 0..250) {
                frame = i
                ambient.longValue = 16L * i
                if (singleChange) {
                    if (i == 10) target = Page.B
                } else when (i) {
                    4 -> checkNotNull(live[Page.A]).intValue = 9
                    10, 40, 92, 130 -> target = Page.B
                    28, 84 -> target = Page.A
                    95 -> checkNotNull(live[Page.B]).intValue = 7
                    99, 145 -> target = Page.C
                }
                Snapshot.sendApplyNotifications()
                scene.render((1_000_000_000L + i * 16_000_000L).nanoseconds).use { image ->
                    if (i <= 145 || i % 5 == 0) {
                        val bytes = checkNotNull(image.encodeToData()).use { it.bytes }
                        pixels += MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                    }
                }
                if (i == 31 || i == 86) retained += live[Page.A]?.intValue
                if (i == 134) retained += live[Page.B]?.intValue
            }
            return Trace(pixels.toList(), events.toList(), retained, live.keys.toSet(), invisibleDecorDraws)
        } finally {
            scene.close()
        }
    }
}
