package app.ghostly.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import app.ghostly.core.stage.NowPlaying
import app.ghostly.core.stage.StageAudio
import app.ghostly.ui.stage.StageOverlay
import app.ghostly.ui.stage.StageState
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class StageOverlayInvalidationTest {
    @Test fun unchangedAudioDoesNotRedrawButNewAudioChangesTheLight() {
        val audio = mutableStateOf(StageAudio(bass = .2f))
        val stage = StageState(audio, mutableStateOf<NowPlaying?>(null)) { 0L }
        var draws = 0
        val scene = ImageComposeScene(200, 120) {
            Box(Modifier.fillMaxSize().drawWithContent { draws++; drawContent() }) { StageOverlay(stage) }
        }
        try {
            repeat(5) { scene.render(it * 16_000_000L).close() }
            val settledDraws = draws
            val before = scene.render(80_000_000L).use { it.encodeToData()!!.use { data -> data.bytes } }
            repeat(30) { scene.render((it + 6) * 16_000_000L).close() }
            assertEquals(settledDraws, draws, "Unchanged light needs no monitor-rate redraws")
            audio.value = StageAudio(bass = .9f, beat = .8f)
            Snapshot.sendApplyNotifications()
            val after = scene.render(1_000_000_000L).use { it.encodeToData()!!.use { data -> data.bytes } }
            assertTrue(draws > settledDraws, "New audio must invalidate the light immediately")
            assertFalse(before.contentEquals(after), "The light must visibly respond to new audio")
        } finally { scene.close() }
    }
}
