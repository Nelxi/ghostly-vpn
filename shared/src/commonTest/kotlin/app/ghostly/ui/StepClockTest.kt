package app.ghostly.ui

import androidx.compose.runtime.MonotonicFrameClock
import app.ghostly.ui.components.StepClock
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.*

class StepClockTest {
    private class Frames(private val step: Long) : MonotonicFrameClock {
        var count = 0
        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
            check(count < 1000) { "Animation did not finish" }
            return onFrame(step * count++)
        }
    }

    @Test fun highRefreshFramesKeepFractionalMilliseconds() = runTest {
        val frames = Frames(5_555_555L)
        val clock = StepClock()
        withContext(frames) { clock.run(16) }
        assertEquals(4, frames.count, "16 ms must finish at 16.67 ms rather than 22.22 ms")
        assertEquals(1f, clock.value)
    }

    @Test fun longStallsStillRespectTheMaximumAdvance() = runTest {
        val frames = Frames(200_000_000L)
        withContext(frames) { StepClock().run(100, maxStepMs = 34) }
        assertEquals(4, frames.count, "A 200 ms stall may advance the transition by only 34 ms")
    }
}
