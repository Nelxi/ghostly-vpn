package app.ghostly.desktop

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import app.ghostly.core.GhostlyController
import app.ghostly.core.vpn.VpnState
import app.ghostly.ui.GhostlyApp
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import javax.imageio.ImageIO
import app.ghostly.i18n.tr

fun main(args: Array<String>) {
    configureDesktopRendering()
    app.ghostly.core.vpn.LoopbackAuthenticator.install()
    val platform = DesktopPlatform()
    var controller: GhostlyController? = null
    val raise = androidx.compose.runtime.mutableIntStateOf(0)
    val showWindow = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>()
    // Second launch (e.g. a ghostly:// link) → hand the link to the running Ghostly and quit.
    val first = SingleInstance.acquire(platform.dataDir, args) { forwarded ->
        javax.swing.SwingUtilities.invokeLater {
            forwarded.firstOrNull { !it.startsWith("--") }?.let { link -> controller?.import(link) }
            showWindow.get()?.invoke() ?: run { raise.intValue++ }
        }
    }
    if (!first) return
    if (!platform.portable) SingleInstance.registerUrlScheme()
    val xray = DesktopXrayBackend(platform)
    val mihomo = DesktopMihomoBackend(platform, xray)
    val backend = app.ghostly.core.mihomo.DualCoreBackend(xray, mihomo)
    // The kill switch lets the running core through: Xray or mihomo, whichever is up.
    if (hostOs == HostOs.WINDOWS) platform.killSwitch = WindowsKillSwitch(platform.dataDir, { if (backend.onMihomo) mihomo.exe else java.io.File(xray.coreDir, DesktopXrayBackend.exeName) }, xray::isElevated)
    // TUN needs admin: relaunch the installed app elevated (UAC prompt) right away instead of failing on connect.
    val exe = ProcessHandle.current().info().command().orElse("")
    if (hostOs == HostOs.WINDOWS && exe.endsWith("Ghostly.exe", true) && "--elevated" !in args && !xray.isElevated()) {
        val saved = runCatching { java.io.File(platform.dataDir, "settings.json").readText() }.getOrDefault("")
        if ("\"desktopMode\":\"TUN\"" in saved.replace(" ", "")) {
            val argList = (args.toList() + "--elevated").joinToString(",") { "'" + it.replace("'", "''") + "'" }
            val ok = runCatching {
                ProcessBuilder("powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command",
                    "Start-Process -FilePath '${exe.replace("'", "''")}' -Verb RunAs -ArgumentList $argList").start().waitFor() == 0
            }.getOrDefault(false)
            if (ok) {
                SingleInstance.release()
                return
            }
        }
    }
    val c = GhostlyController(platform, backend)
    controller = c
    // Translations before the tray menu and the window are built.
    runBlocking { app.ghostly.i18n.L10n.load(c.settings.value.language) }
    // ghostly://… or a subscription URL passed on the command line (e.g. from a URL handler).
    args.firstOrNull { !it.startsWith("--") }?.let { c.import(it) }
    val autostart = "--autostart" in args
    val resume = java.io.File(platform.dataDir, "run/resume")
    val resumeAfterUpdate = resume.isFile.also { if (it) resume.delete() }
    if ((autostart && c.settings.value.startOnBoot) || resumeAfterUpdate) {
        kotlinx.coroutines.runBlocking { c.connect() }
    }

    val icon = DesktopPlatform::class.java.classLoader.getResourceAsStream("ghostly.png")
        ?.use { ImageIO.read(it) }?.toComposeImageBitmap()?.let { BitmapPainter(it) }

    application {
        val state by c.state.collectAsState()
        val windowState = rememberWindowState(
            size = DpSize(1180.dp, 780.dp),
            position = WindowPosition.Aligned(androidx.compose.ui.Alignment.Center),
            isMinimized = false,
        )

        var visible by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(!autostart) }
        val windowRef = androidx.compose.runtime.remember { java.util.concurrent.atomic.AtomicReference<java.awt.Window?>() }
        // Hidden window content has a paused recomposer. Restore from the application composition,
        // without waiting for a frame from the very window we need to make visible.
        WindowActivationEffect(raise.intValue, windowState, { visible = true }, windowRef::get)
        androidx.compose.runtime.LaunchedEffect(visible, windowState.isMinimized) {
            app.ghostly.ui.components.AmbientMotion.visible.value = visible && !windowState.isMinimized
        }
        val trayState = androidx.compose.ui.window.rememberTrayState()
        var trayHintShown by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
        val scope = androidx.compose.runtime.rememberCoroutineScope()
        var quitting by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }

        fun quit() {
            if (quitting) return
            quitting = true
            scope.launch {
                try {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { c.disconnect() }
                } finally {
                    exitApplication()
                }
            }
        }

        fun show() {
            restoreWindow(windowState, { visible = true }, windowRef::get)
        }

        androidx.compose.runtime.SideEffect { showWindow.set(::show) }
        val selectedId by c.selectedServerId.collectAsState()
        val profiles by c.profiles.collectAsState()
        val serverId = androidx.compose.runtime.remember(selectedId, profiles) { c.selectedServer()?.id }
        val labels = androidx.compose.runtime.remember(state, serverId, app.ghostly.i18n.L10n.language) {
            trayLabels(c, state, serverId)
        }
        val nativeTray = androidx.compose.runtime.remember {
            WindowsTray.create(labels, ::show, ::quit)
        }
        androidx.compose.runtime.DisposableEffect(nativeTray) {
            onDispose { nativeTray?.close(); showWindow.set(null) }
        }
        androidx.compose.runtime.SideEffect { nativeTray?.update(labels) }
        fun notify(title: String, text: String) {
            if (nativeTray != null) nativeTray.notify(title, text)
            else trayState.sendNotification(androidx.compose.ui.window.Notification(title, text))
        }
        // New version → a Windows notification too, so the update can't go unnoticed behind the tray.
        androidx.compose.runtime.LaunchedEffect(Unit) {
            var told: String? = null
            c.updater.offer.collect { o ->
                if (o != null && o.version != told) {
                    told = o.version
                    notify(tr("Вышла Ghostly {0}", o.version), tr("Открой Ghostly и нажми «Обновить» — установится само, настройки сохранятся."))
                }
            }
        }

        // ✕ keeps Ghostly (and the VPN) running in the tray, like other VPN clients.
        fun closeWindow() {
            if (!c.settings.value.closeToTray) return quit()
            visible = false
            if (!trayHintShown) {
                trayHintShown = true
                notify(
                    tr("Ghostly работает в трее"),
                    if (c.state.value is VpnState.Connected) tr("VPN остаётся включённым. Открыть — клик по призраку в трее.") else tr("Открыть — клик по призраку в трее."),
                )
            }
        }
        platform.quitForUpdate = {
            // Remember that the VPN was on: the relaunched (updated) Ghostly reconnects by itself.
            if (c.state.value is VpnState.Connected) runCatching {
                java.io.File(platform.dataDir, "run/resume").apply { parentFile.mkdirs() }.writeText("1")
            }
            javax.swing.SwingUtilities.invokeLater { quit() }
        }

        if (nativeTray == null && icon != null) {
            Tray(
                icon = icon,
                state = trayState,
                tooltip = labels.tooltip,
                onAction = ::show,
                menu = {
                    Item(labels.open, onClick = ::show)
                    Item(labels.toggle, enabled = labels.onToggle != null, onClick = labels.onToggle ?: {})
                    Separator()
                    Item(labels.exit, onClick = ::quit)
                },
            )
        }

        Window(
            onCloseRequest = ::closeWindow,
            state = windowState,
            title = "Ghostly",
            icon = icon,
            visible = visible,
        ) {
            window.minimumSize = java.awt.Dimension(380, 600)
            if (hostOs == HostOs.WINDOWS) WindowsChrome.darkTitleBar(window)
            androidx.compose.runtime.SideEffect { windowRef.set(window) }
            GhostlyApp(c)
        }
    }
}
