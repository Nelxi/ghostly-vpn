package app.ghostly.desktop

import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import java.awt.EventQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WindowsTrayTest {
    @Test
    fun nativeMenuWorksWhileAwtIsBusyAndAfterExplorerRecreatesTheTray() {
        if (hostOs != HostOs.WINDOWS) return
        val opened = LinkedBlockingQueue<Boolean>()
        val tray = assertNotNull(WindowsTray.create(
            TrayLabels("Open test window", "Connect", "Exit", "Ghostly tray regression test"),
            { opened.add(EventQueue.isDispatchThread()) }, {}, {},
        ))
        val user = User32.INSTANCE
        val hwnd = assertNotNull(tray.windowHandle)
        val threadId = user.GetWindowThreadProcessId(hwnd, null)
        fun hasPopup(): Boolean {
            var found = false
            user.EnumThreadWindows(threadId, { window, _ ->
                val name = CharArray(128)
                user.GetClassName(window, name, name.size)
                if (String(name).trimEnd('\u0000') == "#32768" && user.IsWindowVisible(window)) found = true
                true
            }, null)
            return found
        }
        fun waitPopup(): Long {
            val began = System.nanoTime()
            var showing = hasPopup()
            while (!showing && System.nanoTime() - began < 1_000_000_000) {
                Thread.sleep(5)
                showing = hasPopup()
            }
            assertTrue(showing, "Native menu must open without waiting for AWT/Compose")
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
        }
        fun waitClosed() {
            val began = System.nanoTime()
            while (tray.menuOpen && System.nanoTime() - began < 1_000_000_000) Thread.sleep(5)
            assertFalse(tray.menuOpen, "Selected popup must finish before the next click")
        }
        val timings = mutableListOf<Long>()
        val releaseAwt = CountDownLatch(1)
        try {
            assertEquals(976, WindowsTray.NotifyData().size())
            repeat(8) {
                // Simulate only this icon's TaskbarCreated event, without restarting Explorer.
                user.SendMessage(hwnd, user.RegisterWindowMessage("TaskbarCreated"), WinDef.WPARAM(0), WinDef.LPARAM(0))
                user.PostMessage(hwnd, WindowsTray.TRAY_EVENT, WinDef.WPARAM(0), WinDef.LPARAM(WindowsTray.NIN_SELECT.toLong()))
                timings += waitPopup()
                if (it == 0) {
                    // A second click while the modal popup is open must not nest another menu.
                    user.SendMessage(hwnd, WindowsTray.TRAY_EVENT, WinDef.WPARAM(0), WinDef.LPARAM(WindowsTray.NIN_SELECT.toLong()))
                    assertTrue(hasPopup())
                }
                user.PostMessage(hwnd, WindowsTray.COMMAND, WinDef.WPARAM(WindowsTray.OPEN.toLong()), WinDef.LPARAM(0))
                assertEquals(true, opened.poll(2, TimeUnit.SECONDS))
                waitClosed()
            }
            val entered = CountDownLatch(1)
            EventQueue.invokeLater { entered.countDown(); releaseAwt.await(5, TimeUnit.SECONDS) }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            user.PostMessage(hwnd, WindowsTray.TRAY_EVENT, WinDef.WPARAM(0), WinDef.LPARAM(WindowsTray.NIN_SELECT.toLong()))
            timings += waitPopup()
            user.PostMessage(hwnd, WindowsTray.COMMAND, WinDef.WPARAM(WindowsTray.OPEN.toLong()), WinDef.LPARAM(0))
            assertFalse(opened.poll(50, TimeUnit.MILLISECONDS) == true, "Open action must run on AWT")
            releaseAwt.countDown()
            assertEquals(true, opened.poll(2, TimeUnit.SECONDS))
            println("Native tray menu opening times (ms): $timings")
            assertTrue(timings.all { it < 1_000 })
        } finally {
            releaseAwt.countDown()
            tray.close()
            tray.awaitClosed()
        }
        assertFalse(user.IsWindow(hwnd), "Native tray window must be released")
    }
}
