package app.ghostly.desktop

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.platform.win32.BaseTSD.ULONG_PTR
import com.sun.jna.platform.win32.Guid
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.Shell32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.User32Util
import com.sun.jna.platform.win32.WinDef.*
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.awt.EventQueue
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Native Windows menu and message pump: showing a tray menu never waits for a Compose frame. */
internal class WindowsTray private constructor(
    initial: TrayLabels,
    private val onOpen: () -> Unit,
    private val onExit: () -> Unit,
) : AutoCloseable {
    @Volatile private var labels = initial
    @Volatile internal var windowHandle: HWND? = null
        private set
    private val closing = AtomicBoolean()
    private val notifications = ConcurrentLinkedQueue<Pair<String, String>>()
    private val loop = User32Util.MessageLoopThread().apply { isDaemon = true; name = "ghostly-native-tray" }
    private val user get() = User32.INSTANCE
    private val shell = Native.load("shell32", NotifyApi::class.java, W32APIOptions.UNICODE_OPTIONS)
    private val menus = Native.load("user32", MenuApi::class.java, W32APIOptions.UNICODE_OPTIONS)
    private val module = Kernel32.INSTANCE.GetModuleHandle(null)
    private val className = "GhostlyTray-${ProcessHandle.current().pid()}-${System.nanoTime()}"
    private val taskbarCreated = user.RegisterWindowMessage("TaskbarCreated")
    private var icon: HICON? = null
    private var ownsIcon = false
    @Volatile private var menuSnapshot: TrayLabels? = null
    internal val menuOpen: Boolean get() = menuSnapshot != null
    private val callback = WinUser.WindowProc { hwnd, message, wParam, lParam ->
        try {
            when (message) {
                TRAY_EVENT -> {
                    when (lParam.toLong().toInt() and 0xFFFF) {
                        NIN_SELECT, NIN_KEYSELECT, CONTEXT_MENU -> popup(hwnd)
                        NIN_BALLOONUSERCLICK -> dispatch(onOpen)
                    }
                    LRESULT(0)
                }
                COMMAND -> {
                    menus.EndMenu()
                    select(wParam.toLong().toInt() and 0xFFFF)
                    LRESULT(0)
                }
                UPDATE -> { modifyIcon(); LRESULT(0) }
                NOTIFY -> { showNotifications(); LRESULT(0) }
                CLOSE -> { destroy(hwnd); LRESULT(0) }
                taskbarCreated -> { addIcon(); LRESULT(0) }
                else -> user.DefWindowProc(hwnd, message, wParam, lParam)
            }
        } catch (e: Exception) {
            System.err.println("Windows tray: ${e.javaClass.simpleName}: ${e.message}")
            user.DefWindowProc(hwnd, message, wParam, lParam)
        }
    }

    private fun initialize() {
        val cls = WinUser.WNDCLASSEX().apply {
            cbSize = size(); hInstance = module; lpszClassName = className; lpfnWndProc = callback
        }
        check(user.RegisterClassEx(cls).toInt() != 0) { "Cannot register tray window: ${Native.getLastError()}" }
        val hwnd = user.CreateWindowEx(0x80, className, "Ghostly notification area",
            Int.MIN_VALUE, 0, 0, 0, 0, null, null, module, null)
        check(hwnd != null) { "Cannot create tray window: ${Native.getLastError()}" }
        windowHandle = hwnd
        val small = arrayOfNulls<HICON>(1)
        val exe = ProcessHandle.current().info().command().orElse("")
        ownsIcon = Shell32.INSTANCE.ExtractIconEx(exe, 0, null, small, 1) > 0 && small[0]?.pointer != null
        icon = if (ownsIcon) small[0] else menus.LoadIconW(null, Pointer.createConstant(32512))
        check(icon?.pointer != null) { "Cannot load tray icon" }
        addIcon()
    }

    private fun data(flags: Int) = NotifyData().apply {
        cbSize = size(); hWnd = windowHandle; uID = 1; uFlags = flags
        uCallbackMessage = TRAY_EVENT; hIcon = icon
        copyText(labels.tooltip, szTip)
    }

    private fun addIcon() {
        if (closing.get()) return
        // Explorer recreation forgets the icon. Delete first also makes this event idempotent.
        shell.Shell_NotifyIconW(2, data(0))
        check(shell.Shell_NotifyIconW(0, data(1 or 2 or 4 or 0x80))) { "Cannot add tray icon: ${Native.getLastError()}" }
        check(shell.Shell_NotifyIconW(4, data(0).apply { uVersion = 4 })) { "Cannot set tray callback version" }
    }

    private fun modifyIcon() {
        if (!closing.get() && !shell.Shell_NotifyIconW(1, data(4 or 0x80))) addIcon()
    }

    fun update(next: TrayLabels) {
        if (labels == next || closing.get()) return
        labels = next
        post(UPDATE)
    }

    fun notify(title: String, text: String) {
        if (closing.get()) return
        notifications.add(title to text)
        post(NOTIFY)
    }

    private fun showNotifications() {
        while (true) {
            val (title, text) = notifications.poll() ?: break
            shell.Shell_NotifyIconW(1, data(0x10).apply {
                copyText(title, szInfoTitle); copyText(text, szInfo); dwInfoFlags = 1
            })
        }
    }

    private fun popup(hwnd: HWND) {
        if (closing.get() || menuOpen) return
        val menu = menus.CreatePopupMenu() ?: return
        val snapshot = labels
        menuSnapshot = snapshot
        try {
            menus.AppendMenuW(menu, 0, ULONG_PTR(OPEN.toLong()), WString(snapshot.open))
            menus.AppendMenuW(menu, if (snapshot.onToggle == null) MF_GRAYED else 0, ULONG_PTR(TOGGLE.toLong()), WString(snapshot.toggle))
            menus.AppendMenuW(menu, 0x800, ULONG_PTR(0), null)
            menus.AppendMenuW(menu, 0, ULONG_PTR(EXIT.toLong()), WString(snapshot.exit))
            val point = POINT()
            user.GetCursorPos(point)
            // A visible zero-sized tool window can own foreground focus without exposing the main UI.
            user.ShowWindow(hwnd, 4)
            user.SetForegroundWindow(hwnd)
            val command = menus.TrackPopupMenuEx(menu, 0x100 or 0x2 or 0x20 or 0x8, point.x, point.y, hwnd, null)
            if (!closing.get()) {
                user.PostMessage(hwnd, 0, WPARAM(0), LPARAM(0))
                user.ShowWindow(hwnd, 0)
                select(command)
            }
        } finally {
            menus.DestroyMenu(menu)
            menuSnapshot = null
        }
    }

    private fun select(command: Int) {
        when (command) {
            OPEN -> dispatch(onOpen)
            // The currently displayed popup may predate the latest Compose update.
            TOGGLE -> menuSnapshot?.onToggle?.let(::dispatch)
            EXIT -> dispatch(onExit)
        }
    }

    private fun dispatch(action: () -> Unit) = EventQueue.invokeLater { if (!closing.get()) action() }
    private fun post(message: Int) { windowHandle?.let { user.PostMessage(it, message, WPARAM(0), LPARAM(0)) } }

    override fun close() {
        if (closing.compareAndSet(false, true)) post(CLOSE)
    }

    private fun destroy(hwnd: HWND) {
        closing.set(true)
        menus.EndMenu()
        shell.Shell_NotifyIconW(2, data(0))
        user.DestroyWindow(hwnd)
        windowHandle = null
        user.UnregisterClass(className, module)
        if (ownsIcon) icon?.let { user.DestroyIcon(it) }
        loop.exit()
    }

    internal fun awaitClosed() { loop.join(3_000) }

    @Structure.FieldOrder("cbSize", "hWnd", "uID", "uFlags", "uCallbackMessage", "hIcon", "szTip",
        "dwState", "dwStateMask", "szInfo", "uVersion", "szInfoTitle", "dwInfoFlags", "guidItem", "hBalloonIcon")
    class NotifyData : Structure() {
        @JvmField var cbSize = 0
        @JvmField var hWnd: HWND? = null
        @JvmField var uID = 0
        @JvmField var uFlags = 0
        @JvmField var uCallbackMessage = 0
        @JvmField var hIcon: HICON? = null
        @JvmField var szTip = CharArray(128)
        @JvmField var dwState = 0
        @JvmField var dwStateMask = 0
        @JvmField var szInfo = CharArray(256)
        @JvmField var uVersion = 0
        @JvmField var szInfoTitle = CharArray(64)
        @JvmField var dwInfoFlags = 0
        @JvmField var guidItem = Guid.GUID()
        @JvmField var hBalloonIcon: HICON? = null
    }

    private interface NotifyApi : StdCallLibrary { fun Shell_NotifyIconW(message: Int, data: NotifyData): Boolean }
    private interface MenuApi : StdCallLibrary {
        fun CreatePopupMenu(): HMENU?
        fun AppendMenuW(menu: HMENU, flags: Int, id: ULONG_PTR, text: WString?): Boolean
        fun TrackPopupMenuEx(menu: HMENU, flags: Int, x: Int, y: Int, owner: HWND, params: Pointer?): Int
        fun DestroyMenu(menu: HMENU): Boolean
        fun EndMenu(): Boolean
        fun LoadIconW(instance: HINSTANCE?, name: Pointer): HICON?
    }

    companion object {
        internal const val TRAY_EVENT = 0x8007
        internal const val COMMAND = 0x111
        private const val CLOSE = 0x10
        private const val CONTEXT_MENU = 0x7B
        private const val UPDATE = 0x8008
        private const val NOTIFY = 0x8009
        internal const val NIN_SELECT = 0x400
        private const val NIN_KEYSELECT = 0x401
        private const val NIN_BALLOONUSERCLICK = 0x405
        internal const val OPEN = 1
        private const val MF_GRAYED = 1
        private const val TOGGLE = 2
        private const val EXIT = 3

        fun create(labels: TrayLabels, onOpen: () -> Unit, onExit: () -> Unit): WindowsTray? {
            if (hostOs != HostOs.WINDOWS) return null
            val tray = WindowsTray(labels, onOpen, onExit)
            return try {
                tray.loop.start()
                tray.loop.runAsync(Callable { tray.initialize() }).get(3, TimeUnit.SECONDS)
                tray
            } catch (e: Exception) {
                val cause = e.cause ?: e
                System.err.println("Native tray unavailable: ${cause.javaClass.simpleName}: ${cause.message}")
                tray.loop.runAsync(Callable {
                    tray.windowHandle?.let(tray::destroy) ?: tray.loop.exit()
                })
                null
            }
        }

        private fun copyText(value: String, target: CharArray) {
            target.fill('\u0000')
            value.take(target.size - 1).toCharArray().copyInto(target)
        }
    }
}
