package app.ghostly.desktop

import java.awt.EventQueue
import java.awt.Frame
import java.awt.Window
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.window.WindowState

/** Must live in the application composition, which continues running while the window is hidden. */
@Composable
internal fun WindowActivationEffect(request: Int, state: WindowState, show: () -> Unit, window: () -> Window?) {
    LaunchedEffect(request) {
        if (request > 0) {
            show()
            state.isMinimized = false
            window()?.let(::activateWindow)
        }
    }
}

/** Shared by tray and second-instance activation, including an already-visible window behind others. */
internal fun activateWindow(window: Window) {
    check(EventQueue.isDispatchThread())
    if (window is Frame) window.extendedState = window.extendedState and Frame.ICONIFIED.inv()
    window.isVisible = true
    window.toFront()
    window.requestFocus()
}
