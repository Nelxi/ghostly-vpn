package app.ghostly.desktop

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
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
import kotlin.test.assertTrue

class ComposeWindowActivationTest {
    @Test
    fun restoresPausedComposeWindowRepeatedly() {
        if (GraphicsEnvironment.isHeadless()) return
        configureDesktopRendering()
        var completed = 0
        var usedNativeTray = false
        var nativeTray: WindowsTray? = null
        application(exitProcessOnExit = false) {
            var visible by remember { mutableStateOf(true) }
            val state = rememberWindowState(size = DpSize(240.dp, 160.dp))
            val ref = remember { AtomicReference<java.awt.Window?>() }
            val robot = remember { Robot() }
            val restoreTimes = remember { mutableListOf<Long>() }
            fun open() {
                val began = System.nanoTime()
                restoreWindow(state, { visible = true }, ref::get)
                restoreTimes += (System.nanoTime() - began) / 1_000_000
            }
            val tray = remember {
                WindowsTray.create(TrayLabels("Open test window", "Connect", "Exit", "Ghostly restore regression test"),
                    ::open, {}).also { usedNativeTray = it != null; nativeTray = it }
            }
            fun requestOpen() {
                val hwnd = tray?.windowHandle
                if (hwnd == null) open()
                else com.sun.jna.platform.win32.User32.INSTANCE.PostMessage(hwnd, WindowsTray.COMMAND,
                    com.sun.jna.platform.win32.WinDef.WPARAM(WindowsTray.OPEN.toLong()),
                    com.sun.jna.platform.win32.WinDef.LPARAM(0))
            }
            DisposableEffect(Unit) {
                var ticks = 0
                var phase = 0
                var hiddenTicks = 0
                val timer = Timer(100) {
                    if (++ticks > 400) {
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
                                requestOpen()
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
                                requestOpen()
                                phase = 4
                            }
                            4 -> if (!state.isMinimized && window?.isShowing == true &&
                                (window as Frame).extendedState and Frame.ICONIFIED == 0) {
                                completed++
                                hiddenTicks = 0
                                phase = 0
                                if (completed == 20) exitApplication()
                            }
                        }
                    }
                }
                timer.start()
                onDispose {
                    timer.stop()
                    tray?.close()
                    println("Window restore handler times (ms): $restoreTimes")
                }
            }
            Window(onCloseRequest = ::exitApplication, state = state, visible = visible,
                alwaysOnTop = true, focusable = false,
                title = "Ghostly restore regression test") {
                SideEffect { ref.set(window) }
                Canvas(Modifier.fillMaxSize()) {
                    drawRect(Color(0xFF180B30))
                }
            }
        }
        nativeTray?.awaitClosed()
        assertEquals(20, completed, "Hidden/minimized Compose window must reopen without a render frame")
        assertTrue(hostOs != HostOs.WINDOWS || usedNativeTray, "The Windows integration must use the native tray")
    }
}
