package app.ghostly.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import kotlin.test.*
import kotlin.time.Duration.Companion.nanoseconds

@OptIn(ExperimentalComposeUiApi::class, kotlin.time.ExperimentalTime::class)
class InterruptedPageExitTest {
    private enum class Page { A, B, C, D }

    @Test fun rapidTapsNeverRestartAnAlreadyLeavingPage() {
        var target by mutableStateOf(Page.A)
        val latest = mutableMapOf<Page, Pair<Boolean, Float>>()
        val previous = mutableMapOf<Page, Float>()
        var comparisons = 0
        var firstPageFinished = false
        val scene = ImageComposeScene(80, 60) {
            val incoming = rememberPageMove(target)
            // Hold each page as AnimatedContent may do during an interrupted exit.
            for (page in Page.entries) key(page) {
                val leaving = page != target
                val move = rememberPageExitMove(incoming, leaving)
                val progress = move.progress.value
                SideEffect { latest[page] = leaving to progress }
                DisposableEffect(page) { onDispose { latest.remove(page) } }
                Box(Modifier.fillMaxSize())
            }
        }
        try {
            for (frame in 0..110) {
                when (frame) { 10 -> target = Page.B; 22 -> target = Page.C; 34 -> target = Page.D; 46 -> target = Page.C }
                Snapshot.sendApplyNotifications()
                scene.render((1_000_000_000L + frame * 16_000_000L).nanoseconds).close()
                for ((page, state) in latest) {
                    if (state.first) {
                        previous[page]?.let { before ->
                            assertTrue(state.second >= before, "$page exit restarted at frame $frame: $before -> ${state.second}")
                            comparisons++
                        }
                        previous[page] = state.second
                        if (page == Page.A && state.second == 1f) firstPageFinished = true
                    } else previous.remove(page)
                }
            }
            assertTrue(comparisons > 30, "Must exercise retained outgoing pages across several rapid taps: comparisons=$comparisons latest=$latest finished=$firstPageFinished")
            assertTrue(firstPageFinished, "The first page must finish fading while later taps continue: latest=$latest")
        } finally { scene.close() }
    }
}
