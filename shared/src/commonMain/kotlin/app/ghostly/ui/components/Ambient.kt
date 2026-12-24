package app.ghostly.ui.components

import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.time.TimeSource

/**
 * Ambient motion: the looping decorations (aurora, orb breathing, orbit lights, pulses) run off one shared
 * clock instead of `rememberInfiniteTransition`.
 *
 * One display-synchronized clock drives all decorations. Reading it in drawing/layer lambdas keeps their
 * frames out of composition and layout. It stops completely while hidden or minimized. A free-running
 * delay(16) drifts against the monitor and creates uneven motion, even when rendering itself is fast.
 */
object AmbientMotion {
    /** The app is on screen (window shown and not minimized, activity started). Set by the platform shell. */
    val visible = MutableStateFlow(true)

    /** Clock step while visible. */
    const val STEP_MS = 16L

    /** Scripted renders (the desktop showcase reel): the ambient clock reads this on every frame; null = real time. */
    var reelClock: (() -> Long)? = null
}

/**
 * A 0 → 1 clock for transitions that must not be eaten by a stall. [run] advances by the real time between
 * frames, but by at most [maxStepMs] per frame: when building a heavy page stalls a frame for 200 ms the
 * transition just continues from where it was (it lasts a little longer) instead of jumping ahead by those
 * 200 ms and showing two or three frames of a "cut". The first frame only sets the reference.
 */
class StepClock(initial: Float = 1f) {
    private val state = androidx.compose.runtime.mutableFloatStateOf(initial)
    val value: Float get() = state.floatValue

    fun set(v: Float) { state.floatValue = v }

    suspend fun run(durationMs: Int, maxStepMs: Long = 34L) {
        state.floatValue = 0f
        var acc = 0L
        val durationNs = durationMs.toLong() * 1_000_000L
        val maxStepNs = maxStepMs * 1_000_000L
        var last = -1L
        while (acc < durationNs) {
            androidx.compose.runtime.withFrameNanos { t ->
                // Retain sub-millisecond time: 180 Hz frames are ~5.56 ms, not 5 ms.
                if (last >= 0L) acc += (t - last).coerceIn(0L, maxStepNs)
                last = t
                state.floatValue = (acc.toFloat() / durationNs).coerceAtMost(1f)
            }
        }
        state.floatValue = 1f
    }
}

/** Milliseconds of the shared ambient clock; provided at the root of the app (GhostlyApp) from [rememberAmbientClock]. */
val LocalAmbientTime = staticCompositionLocalOf<State<Long>> { mutableLongStateOf(0L) }

private val start = TimeSource.Monotonic.markNow()

/** One clock for the whole app: a single coroutine, paused while [AmbientMotion.visible] is false. */
@Composable
fun rememberAmbientClock(frameSync: Boolean = false): State<Long> {
    val time = remember { mutableLongStateOf(start.elapsedNow().inWholeMilliseconds) }
    val visible by AmbientMotion.visible.collectAsState()
    LaunchedEffect(visible, frameSync) {
        if (!visible) return@LaunchedEffect
        AmbientMotion.reelClock?.let { clock ->
            while (true) androidx.compose.runtime.withFrameMillis { time.longValue = clock() }
        }
        var last = 0L
        while (true) {
            androidx.compose.runtime.withFrameNanos {
                val now = start.elapsedNow().inWholeMilliseconds
                // Preserve the mobile energy budget; desktop follows every monitor frame.
                if (!frameSync || now - last >= AmbientMotion.STEP_MS - 2) {
                    last = now
                    time.longValue = now
                }
            }
        }
    }
    return time
}

/**
 * `infiniteRepeatable(tween(durationMs, easing = easing), repeatMode)` of [from]..[to], driven by the ambient
 * clock. Starts from [from] when it enters the composition, like an infinite transition does. The value is
 * read lazily, so reading it inside a draw lambda only redraws (no recomposition).
 */
@Composable
fun ambientFloat(
    from: Float, to: Float, durationMs: Int,
    easing: Easing = FastOutSlowInEasing, reverse: Boolean = false,
): State<Float> {
    val time = LocalAmbientTime.current
    val origin = remember(durationMs) { time.value }
    return remember(from, to, durationMs, easing, reverse, time) {
        object : State<Float> {
            override val value: Float
                get() {
                    val d = durationMs.coerceAtLeast(1).toLong()
                    val t = (time.value - origin).coerceAtLeast(0)
                    val cycle = t / d
                    var f = (t % d).toFloat() / d
                    // RepeatMode.Reverse plays every other iteration backwards.
                    if (reverse && cycle % 2 == 1L) f = 1f - f
                    return from + (to - from) * easing.transform(f)
                }
        }
    }
}

/** `infiniteRepeatable(keyframes { durationMillis = durationMs; v at ms … })`, linear between the frames. */
@Composable
fun ambientKeyframes(durationMs: Int, vararg frames: Pair<Int, Float>): State<Float> {
    val time = LocalAmbientTime.current
    val origin = remember(durationMs) { time.value }
    return remember(durationMs, time) {
        val keys = frames.sortedBy { it.first }
        object : State<Float> {
            override val value: Float
                get() {
                    val t = ((time.value - origin).coerceAtLeast(0) % durationMs.coerceAtLeast(1)).toInt()
                    if (t <= keys.first().first) return keys.first().second
                    for (i in 1 until keys.size) {
                        val (t1, v1) = keys[i]
                        if (t <= t1) {
                            val (t0, v0) = keys[i - 1]
                            return v0 + (v1 - v0) * LinearEasing.transform((t - t0).toFloat() / (t1 - t0))
                        }
                    }
                    return keys.last().second
                }
        }
    }
}
