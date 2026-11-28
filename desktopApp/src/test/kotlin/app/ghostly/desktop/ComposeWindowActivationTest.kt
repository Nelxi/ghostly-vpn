package app.ghostly.desktop

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.util.concurrent.atomic.AtomicReference
import java.awt.Robot
import javax.swing.Timer
import kotlin.test.Test
import kotlin.test.assertEquals

class ComposeWindowActivationTest {
    @Test
    fun restoresPausedComposeWindowRepeatedly() {
        if (GraphicsEnvironment.isHeadless()) return
        configureDesktopRendering()
        var completed = 0
        application(exitProcessOnExit = false) {
            var visible by remember { mutableStateOf(true) }
            var request by remember { mutableIntStateOf(0) }
            val state = rememberWindowState(size = DpSize(240.dp, 160.dp))
            val ref = remember { AtomicReference<java.awt.Window?>() }
            val robot = remember { Robot() }
            WindowActivationEffect(request, state, { visible = true }, ref::get)
            DisposableEffect(Unit) {
                var ticks = 0
                var phase = 0
                var hiddenTicks = 0
                val timer = Timer(100) {
                    if (++ticks > 150) {
                        exitApplication()
                    } else {
                        val window = ref.get()
                        when (phase) {
                            0 -> if (window?.isShowing == true) {
                                visible = false
                                phase = 1
                            }
                            // Leave enough time for Compose to pause the hidden composition.
                            1 -> if (window != null && !window.isVisible && ++hiddenTicks >= 5) {
                                request++
                                phase = 2
                            }
                            2 -> if (visible && window?.isShowing == true && robot.getPixelColor(
                                    window.locationOnScreen.x + window.width / 2,
                                    window.locationOnScreen.y + window.height / 2,
                                ).rgb and 0xFFFFFF == 0x180B30) {
                                state.isMinimized = true
                                phase = 3
                            }
                            3 -> if (state.isMinimized) {
                                request++
                                phase = 4
                            }
                            4 -> if (!state.isMinimized && window?.isShowing == true &&
                                (window as Frame).extendedState and Frame.ICONIFIED == 0) {
                                completed++
                                hiddenTicks = 0
                                phase = 0
                                if (completed == 3) exitApplication()
                            }
                        }
                    }
                }
                timer.start()
                onDispose { timer.stop() }
            }
            Window(onCloseRequest = ::exitApplication, state = state, visible = visible,
                title = "Ghostly restore regression test") {
                SideEffect { ref.set(window) }
                Canvas(Modifier.fillMaxSize()) {
                    drawRect(Color(0xFF180B30))
                }
            }
        }
        assertEquals(3, completed, "Hidden/minimized Compose window must reopen without a render frame")
    }
}
