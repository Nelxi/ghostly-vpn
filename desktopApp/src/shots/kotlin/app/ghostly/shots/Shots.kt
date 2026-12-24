package app.ghostly.shots

import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.*
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.foundation.layout.fillMaxSize
import app.ghostly.ui.components.drawMascot
import app.ghostly.core.GhostlyController
import app.ghostly.core.account.CabinetState
import app.ghostly.core.account.CabinetUi
import app.ghostly.core.model.AppSettings
import app.ghostly.core.model.POOL_REG
import app.ghostly.core.model.POOL_WL
import app.ghostly.core.model.Profile
import app.ghostly.core.model.Server
import app.ghostly.core.model.SubscriptionInfo
import app.ghostly.core.model.TrafficPool
import app.ghostly.core.store.FileStore
import app.ghostly.core.vpn.PlatformInfo
import app.ghostly.core.vpn.Traffic
import app.ghostly.core.vpn.VpnBackend
import app.ghostly.core.vpn.VpnState
import app.ghostly.ui.GhostlyApp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import java.nio.file.Files
import kotlin.system.exitProcess

/**
 * Renders the app's screens to PNG files for design review: a fake platform and VPN backend, a seeded
 * Ghostly subscription, the cabinet in preview mode (no network). Not part of the app.
 *
 * `./gradlew :desktopApp:shots [-Ponly=home,cabinet]` → desktopApp/build/shots/<name>.png
 */
private data class Shot(
    val name: String,
    val tab: String,
    val widthDp: Int = 412,
    val heightDp: Int = 915,
    val scale: Float = 2f,
    /** idle / connected / connecting / failed */
    val vpn: String = "idle",
    val cabinet: CabinetUi? = null,
    val desktop: Boolean = false,
    val onboarded: Boolean = true,
    /** Demo spec instead of `tab:<tab>` (e.g. `tabs:1500` steps through the tabs). */
    val demo: String? = null,
    /** Milliseconds to settle before the picture. */
    val settleMs: Long = 2600,
    /** Extra pictures at these milliseconds (a filmstrip of a transition): <name>-<ms>.png. */
    val film: List<Long> = emptyList(),
    val features: Boolean = false,
    val reducedMotion: Boolean = false,
    val extraProxyQa: Boolean = false,
)

private val SHOTS = listOf(
    Shot("desktop-home-notice", "HOME", widthDp = 1164, heightDp = 740, scale = 1f, desktop = true, vpn = "connected", reducedMotion = true),
    Shot("home", "HOME"),
    Shot("home-on", "HOME", vpn = "connected"),
    Shot("home-connecting", "HOME", vpn = "connecting"),
    Shot("home-error", "HOME", vpn = "failed"),
    Shot("servers", "SERVERS"),
    Shot("servers-on", "SERVERS", vpn = "connected"),
    Shot("settings", "SETTINGS"),
    Shot("settings-on", "SETTINGS", vpn = "connected"),
    Shot("settings-long", "SETTINGS", heightDp = 3600, scale = 1f),
    Shot("cabinet", "ACCOUNT", cabinet = CabinetUi.Ready(Samples.state)),
    Shot("cabinet-on", "ACCOUNT", vpn = "connected", cabinet = CabinetUi.Ready(Samples.state)),
    Shot("cabinet-long", "ACCOUNT", cabinet = CabinetUi.Ready(Samples.state), heightDp = 1500),
    Shot("cabinet-signin", "ACCOUNT", cabinet = CabinetUi.SignedOut(Samples.anon, why = "not_first_device")),
    Shot("cabinet-loading", "ACCOUNT", cabinet = CabinetUi.Loading),
    Shot("onboarding", "HOME", onboarded = false),
    Shot("small", "HOME", widthDp = 360, heightDp = 640, scale = 2f),
    Shot("small-on", "HOME", widthDp = 360, heightDp = 640, scale = 2f, vpn = "connected"),
    // Home → Settings (tabs:1500 switches at 1.5 s): the camera on its way.
    Shot("move", "HOME", demo = "tabs:1500", settleMs = 2900, film = listOf(1500, 1600, 1700, 1800, 1950, 2150, 2400), scale = 1f),
    Shot("move-on", "HOME", vpn = "connected", demo = "tabs:1500", settleMs = 2900, film = listOf(1600, 1800, 2000, 2300), scale = 1f),
    Shot("desktop-home", "HOME", widthDp = 1180, heightDp = 780, scale = 1.25f, desktop = true, vpn = "connected"),
    Shot("desktop-stage", "HOME", widthDp = 1180, heightDp = 780, scale = 1.25f, desktop = true, vpn = "connected", features = true),
    Shot("desktop-home-off", "HOME", widthDp = 1180, heightDp = 780, scale = 1.25f, desktop = true),
    Shot("desktop-tab-return", "HOME", widthDp = 1180, heightDp = 780, scale = 1f, desktop = true, demo = "tabs:1600", settleMs = 6000),
    Shot("desktop-servers", "SERVERS", widthDp = 1180, heightDp = 780, scale = 1.25f, desktop = true, vpn = "connected"),
    Shot("desktop-settings", "SETTINGS", widthDp = 1180, heightDp = 780, scale = 1.25f, desktop = true),
    Shot("desktop-cabinet", "ACCOUNT", widthDp = 1180, heightDp = 900, scale = 1.25f, desktop = true, cabinet = CabinetUi.Ready(Samples.state)),
)

fun main(args: Array<String>) {
    if (args.firstOrNull() == "--accessories") {
        val out = File(args.getOrNull(1) ?: "build/shots/accessories.png")
        out.parentFile.mkdirs()
        val scene = ImageComposeScene(1000, 1000) {
            androidx.compose.foundation.Canvas(androidx.compose.ui.Modifier.fillMaxSize()) {
                drawRect(androidx.compose.ui.graphics.Color(0xFF100C20))
                val s = 820f
                withTransform({ translate((size.width - s) / 2, (size.height - s) / 2) }) {
                    drawMascot(s, 1f, 1f, 0f, androidx.compose.ui.graphics.Color(0xFFA88DFF), 0f, showtime = 1f, sing = 0.55f)
                }
            }
        }
        try {
            scene.render(0).encodeToData(EncodedImageFormat.PNG)!!.use { out.writeBytes(it.bytes) }
        } finally { scene.close() }
        exitProcess(0)
    }
    if (args.firstOrNull() == "--performance") {
        performancePreview(args.getOrNull(1) ?: "build/performance", args.getOrNull(2)?.toIntOrNull() ?: 25)
        return
    }
    val out = File(args.firstOrNull() ?: "build/shots").apply { mkdirs() }
    val only = args.drop(1).flatMap { it.split(',') }.filter { it.isNotBlank() }.toSet()
    runBlocking { app.ghostly.i18n.L10n.load("ru") }
    if ("glass-qa" in only || "glass-extra-qa" in only) {
        try {
        // Headless material review; unlike performancePreview this never captures the user's screen.
        if ("glass-qa" in only) for (scale in listOf(1f, 1.5f)) for (vpn in listOf("idle", "connected"))
            for (tab in listOf("HOME", "SETTINGS", "SERVERS")) {
                render(Shot("glass-${tab.lowercase()}-$vpn-$scale", tab, widthDp = 1040, heightDp = 700,
                    scale = scale, desktop = true, vpn = vpn, settleMs = 1800, reducedMotion = true), out)
            }
        for (scale in listOf(1f, 1.5f)) for (vpn in listOf("idle", "connected"))
            render(Shot("glass-extra-proxies-$vpn-$scale", "SETTINGS", widthDp = 1040, heightDp = 760,
                scale = scale, desktop = true, vpn = vpn, settleMs = 3000, reducedMotion = true, extraProxyQa = true), out)
        if ("desktop-home-notice" in only) render(SHOTS.single { it.name == "desktop-home-notice" }, out)
        } catch (failure: Throwable) {
            failure.printStackTrace()
            exitProcess(1)
        }
        exitProcess(0)
    }
    for (shot in SHOTS) {
        if (only.isNotEmpty() && shot.name !in only) continue
        runCatching { render(shot, out) }.onFailure { System.err.println("${shot.name}: ${it.stackTraceToString()}") }
    }
    exitProcess(0)
}

/** Real GPU window, isolated fake VPN/data; records frame pacing after a five-second warm-up. */
private fun performancePreview(output: String, seconds: Int) {
    // Same renderer defaults as the application, without touching the real instance or its VPN.
    app.ghostly.desktop.configureDesktopRendering()
    val out = File(output).apply { mkdirs() }
    val scenario = System.getProperty("ghostly.perf.scenario", "default")
    val demo = when (scenario) {
        "default" -> if (seconds <= 0) "tab:HOME" else "tabs:2000"
        "cycle" -> "tabs:2000"
        "home" -> "tab:HOME"
        "servers" -> "tab:SERVERS"
        "rapid" -> "tabs:200"
        "stress" -> "tabs:200"
        else -> error("perfScenario must be default, cycle, home, servers, rapid or stress")
    }
    val focusable = System.getProperty("ghostly.perf.focusable", "true").toBooleanStrict()
    val alignment = when (System.getProperty("ghostly.perf.position", "default")) {
        "default" -> null
        "top-left" -> Alignment.TopStart
        "top-right" -> Alignment.TopEnd
        else -> error("perfPosition must be default, top-left or top-right")
    }
    val dir = Files.createTempDirectory("ghostly-perf-").toFile()
    val vpn = System.getProperty("ghostly.perf.vpn", "connected")
    require(vpn == "idle" || vpn == "connected") { "perfVpnState must be idle or connected" }
    val reducedMotion = System.getProperty("ghostly.perf.reducedMotion", "false").toBooleanStrict()
    val shot = Shot("performance", "HOME", desktop = true, vpn = vpn, demo = demo, features = seconds <= 0, reducedMotion = reducedMotion)
    seed(dir, shot)
    runBlocking { app.ghostly.i18n.L10n.load("ru") }
    val controller = GhostlyController(ShotPlatform(dir.absolutePath, shot.demo, true, if (shot.features) DemoStage() else null), ShotBackend(shot.vpn))
    if (shot.features) {
        controller.cabinet.preview(CabinetUi.Ready(Samples.state))
        @Suppress("UNCHECKED_CAST")
        val offer = controller.updater.javaClass.getDeclaredField("_offer").apply { isAccessible = true }.get(controller.updater) as MutableStateFlow<app.ghostly.core.update.UpdateOffer?>
        offer.value = app.ghostly.core.update.UpdateOffer("0.3.63-demo", "demo", "00", 68_000_000, listOf(
            "Групповая смена страны и сервера локальных прокси — Ctrl/Shift и флажки.",
            "Быстрые изменения настроек применяются одним переподключением.",
            "Прозрачные очки Y2K, хром и новый металлический микрофон.",
        ))
    }
    val intervals = ArrayList<Double>()
    fun cpuTimeNanos() = ProcessHandle.current().info().totalCpuDuration().orElse(java.time.Duration.ZERO).toNanos()
    androidx.compose.ui.window.application {
        androidx.compose.ui.window.Window(
            onCloseRequest = ::exitApplication,
            title = if (shot.features) "Ghostly demo — test VPN and proxies" else "Ghostly performance preview",
            state = if (alignment == null) {
                androidx.compose.ui.window.rememberWindowState(width = 1180.dp, height = 780.dp)
            } else {
                androidx.compose.ui.window.rememberWindowState(position = WindowPosition(alignment), width = 1180.dp, height = 780.dp)
            },
            focusable = focusable,
            alwaysOnTop = java.lang.Boolean.getBoolean("ghostly.perf.alwaysOnTop"),
        ) {
            if (app.ghostly.desktop.hostOs == app.ghostly.desktop.HostOs.WINDOWS) app.ghostly.desktop.WindowsChrome.darkTitleBar(window)
            androidx.compose.runtime.LaunchedEffect(Unit) {
                if (seconds <= 0) return@LaunchedEffect // Keep the interactive preview open until closed.
                val start = System.nanoTime()
                var last = 0L
                var cpuStart = 0L
                var fromEpochMs = 0L
                var nextVisibilitySample = 0L
                var samples = 0
                var focused = 0
                var showing = 0
                var minimized = 0
                var clientWidth = 0
                var clientHeight = 0
                var sizeChanges = 0
                while (System.nanoTime() - start < seconds.coerceAtLeast(10) * 1_000_000_000L) {
                    androidx.compose.runtime.withFrameNanos { now ->
                        if (scenario == "stress") {
                            // Interrupt page travel while reallocating GPU surfaces at two viewport sizes.
                            val large = (System.nanoTime() - start) / 800_000_000L % 2L == 0L
                            val width = if (large) 1180 else 940
                            val height = if (large) 780 else 650
                            if (window.width != width || window.height != height) window.setSize(width, height)
                        }
                        if (System.nanoTime() - start >= 5_000_000_000L) {
                            if (fromEpochMs == 0L) {
                                fromEpochMs = System.currentTimeMillis()
                                cpuStart = cpuTimeNanos()
                            }
                            // Sample our own window twice per second, never inspect other windows. A window
                            // can be "showing" and still be occluded; these fields do not measure display presents.
                            if (now >= nextVisibilitySample) {
                                nextVisibilitySample = now + 500_000_000L
                                val w = window.contentPane.width
                                val h = window.contentPane.height
                                if (samples > 0 && (w != clientWidth || h != clientHeight)) sizeChanges++
                                clientWidth = w
                                clientHeight = h
                                samples++
                                if (window.isFocused) focused++
                                if (window.isShowing) showing++
                                if ((window.extendedState and java.awt.Frame.ICONIFIED) != 0) minimized++
                            }
                            if (last != 0L) intervals.add((now - last) / 1_000_000.0)
                            last = now
                        }
                    }
                }
                val sorted = intervals.sorted()
                fun percentile(p: Double) = sorted[((sorted.size - 1) * p).toInt()]
                val report = "frames=${sorted.size} meanMs=${intervals.average()} " +
                    "p50Ms=${percentile(0.50)} p95Ms=${percentile(0.95)} p99Ms=${percentile(0.99)} " +
                    "over25ms=${intervals.count { it > 25 }} over50ms=${intervals.count { it > 50 }} " +
                    "cpuSeconds=${(cpuTimeNanos() - cpuStart) / 1e9}" +
                    " renderApi=${window.renderApi} displayHz=${window.graphicsConfiguration.device.displayMode.refreshRate}" +
                    " gpuCache=${System.getProperty("skiko.gpu.resourceCacheLimit")}" +
                    " over180Hz=${intervals.count { it > 1000.0 / 180 }} over120Hz=${intervals.count { it > 1000.0 / 120 }}" +
                    " over60Hz=${intervals.count { it > 1000.0 / 60 }} warmupSeconds=5" +
                    " fromEpochMs=$fromEpochMs toEpochMs=${System.currentTimeMillis()} vpn=$vpn reducedMotion=$reducedMotion" +
                    " demo=$demo focusable=$focusable windowSamples=$samples focused=$focused showing=$showing minimized=$minimized" +
                    " alwaysOnTop=${window.isAlwaysOnTop}" +
                    " clientAwtUnits=${clientWidth}x${clientHeight} sizeChanges=$sizeChanges dpiScale=${window.graphicsConfiguration.defaultTransform.scaleX}"
                File(out, "frames.txt").writeText(report)
                println(report)
                if (java.lang.Boolean.getBoolean("ghostly.perf.screenshot")) {
                    val bounds = window.bounds
                    javax.imageio.ImageIO.write(java.awt.Robot().createScreenCapture(bounds), "png", File(out, "preview.png"))
                }
                exitApplication()
            }
            GhostlyApp(controller)
        }
    }
    dir.deleteRecursively()
    exitProcess(0)
}

private fun render(shot: Shot, out: File) {
    val dir = Files.createTempDirectory("ghostly-shot-").toFile()
    seed(dir, shot)
    val platform = ShotPlatform(dir.absolutePath, shot.demo ?: ("tab:" + shot.tab), shot.desktop, if (shot.features) DemoStage() else null)
    val controller = GhostlyController(platform, ShotBackend(shot.vpn))
    shot.cabinet?.let { controller.cabinet.preview(it) }
    val w = (shot.widthDp * shot.scale).toInt()
    val h = (shot.heightDp * shot.scale).toInt()
    val scene = ImageComposeScene(w, h, Density(shot.scale)) { GhostlyApp(controller) }
    try {
        // Let entrance animations and delayed effects settle: frames on a real clock.
        val t0 = System.nanoTime()
        // A filmstrip keeps every frame rendered inside its window (software rendering of the 3D pages is slow,
        // so fixed instants would mostly be missed).
        val window = if (shot.film.isEmpty()) LongRange.EMPTY else shot.film.first()..shot.film.last()
        var openedProxy = false
        var scrolledProxy = false
        fun tree(n: SemanticsNode): Sequence<SemanticsNode> = sequence {
            yield(n); for (child in n.children) yieldAll(tree(child))
        }
        fun nodes() = scene.semanticsOwners.asSequence().flatMap { tree(it.rootSemanticsNode) }
        fun extraLabel() = nodes().firstOrNull { n -> n.config.getOrNull(SemanticsProperties.Text)
            .orEmpty().any { it.text.contains("11080") && it.text.contains("SOCKS", ignoreCase = true) } }
        while (true) {
            val ms = (System.nanoTime() - t0) / 1_000_000
            if (ms >= shot.settleMs) break
            val frame = scene.render(System.nanoTime() - t0)
            if (shot.extraProxyQa && !openedProxy && ms > 350) {
                val label = nodes().firstOrNull { n -> n.config.getOrNull(SemanticsProperties.Text)
                    .orEmpty().any { it.text.contains("SOCKS5 :") } }
                val click = label?.let { n -> generateSequence(n) { it.parent }.mapNotNull { it.config.getOrNull(SemanticsActions.OnClick)?.action }.firstOrNull() }
                openedProxy = click?.invoke() == true
            }
            if (shot.extraProxyQa && openedProxy && ms > 650) {
                val target = extraLabel()
                val list = target?.let { label -> generateSequence(label) { it.parent }.firstOrNull { n ->
                    n.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.maxValue?.invoke()?.let { it > 0 } == true
                } }
                // The desktop sidebar can scroll too. Act only on the list containing our fixture port.
                val dy = target?.let { it.positionInRoot.y - 200f * shot.scale }
                val top = target?.positionInRoot?.y
                scrolledProxy = top != null && top in (82f*shot.scale)..(h-80f*shot.scale)
                if (!scrolledProxy && dy != null && dy > 0) {
                    val scroll=checkNotNull(list?.config?.getOrNull(SemanticsActions.ScrollByOffset)) { "QA list has no direct scroll action" }
                    runBlocking(object: androidx.compose.runtime.MonotonicFrameClock {
                        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
                            kotlinx.coroutines.delay(16)
                            return onFrame(System.nanoTime())
                        }
                    }) { scroll(androidx.compose.ui.geometry.Offset(0f,dy)) }
                }
            }
            if (ms in window) frame.encodeToData(EncodedImageFormat.PNG)?.let { File(out, "${shot.name}-$ms.png").writeBytes(it.bytes) }
            frame.close()
            Thread.sleep(8)
        }
        // Commit layout after a completed scroll, even when it consumed the final settle frame.
        val image = scene.render(System.nanoTime() - t0)
        if (shot.extraProxyQa) {
            val top = extraLabel()?.positionInRoot?.y
            scrolledProxy = top != null && top in (82f*shot.scale)..(h-80f*shot.scale)
            if (!scrolledProxy) println("QA parents: " + extraLabel()?.let { n -> generateSequence(n) {it.parent}.joinToString(" | ") { p ->
                val axis=p.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
                "id=${p.id},y=${p.positionInRoot.y},scroll=${axis?.value?.invoke()}/${axis?.maxValue?.invoke()},action=${p.config.getOrNull(SemanticsActions.ScrollBy)?.action != null}"
            } })
            check(openedProxy && scrolledProxy && top != null && top in (82f*shot.scale)..(h-80f*shot.scale)) {
                "QA extra-proxy row is not in the viewport: opened=$openedProxy, scrolled=$scrolledProxy, fixtureTop=$top, height=$h"
            }
        }
        val png = image.encodeToData(EncodedImageFormat.PNG) ?: error("no png")
        png.use { File(out, "${shot.name}.png").writeBytes(it.bytes) }
        image.close()
        println("${shot.name}.png ${w}x$h")
    } finally {
        scene.close()
        dir.deleteRecursively()
    }
}

private fun seed(dir: File, shot: Shot) {
    val store = FileStore(dir.absolutePath)
    store.save(
        "settings.json", AppSettings.serializer(),
        AppSettings(autoUpdateSubs = false, autoCheckUpdates = false, autoInstallUpdates = false, autoConnect = false, stageMode = shot.features, reduceMotion = shot.reducedMotion, language = "ru"),
    )
    if (!shot.onboarded) return
    val now = System.currentTimeMillis()
    // Each needs an outbound (or a config) to count as runnable on Xray.
    fun ob(protocol: String) = kotlinx.serialization.json.buildJsonObject {
        put("protocol", kotlinx.serialization.json.JsonPrimitive(protocol))
        put("tag", kotlinx.serialization.json.JsonPrimitive("proxy"))
    }
    val servers = listOf(
        Server("srv0", "🔀 Авто (выбор лучшего)", "balancer", transport = "8", config = ob("balancer")),
        Server("srv1", "🇳🇱 ⚡ Быстрый", "vless", "tcp", "reality", "nl.example", 443, outbound = ob("vless")),
        Server("srv2", "🇩🇪 Hysteria2", "hysteria", "hysteria", "tls", "de.example", 443, outbound = ob("hysteria")),
        Server("srv3", "🇫🇮 Обычный", "vless", "grpc", "reality", "fi.example", 443, outbound = ob("vless")),
        Server("srv4", "🇳🇱 LTE · ⚡ Быстрый", "vless", "xhttp", "tls", "lte.example", 443, outbound = ob("vless"), pool = POOL_WL),
        Server("srv5", "🇩🇪 LTE · Hysteria2", "hysteria", "hysteria", "tls", "lte2.example", 443, outbound = ob("hysteria"), pool = POOL_WL),
    )
    val gb = 1_073_741_824L
    val profile = Profile(
        id = "p1", name = "Ghostly VPN👻", url = "https://ghostlyvpn.com/sub/sub_demo0000000000a1",
        notice = if(shot.name == "desktop-home-notice") app.ghostly.core.model.ProviderNotice("Обычные серверы: 125 ГБ / безлимит\nLTE 1: заблокирован\nLTE 2: 5,58 ГБ / безлимит") else null,
        info = SubscriptionInfo(
            upload = 2 * gb, download = 9 * gb, total = 50 * gb, expire = now / 1000 + 12 * 86_400,
            pools = listOf(TrafficPool(POOL_REG, 9 * gb, 40 * gb, 10), TrafficPool(POOL_WL, 2 * gb, 10 * gb, 20)),
            cycleEnd = now / 1000 + 12 * 86_400,
        ),
        supportUrl = "https://t.me/GhostlySupportBot?start=support",
        renewUrl = "https://t.me/GhostlyVPNruBot?start=renew",
        updatedAt = now - 7 * 60_000, servers = servers,
    )
    store.save("profiles.json", ListSerializer(Profile.serializer()), listOf(profile))
    if (shot.features || shot.extraProxyQa) {
        val initial = store.load("settings.json", AppSettings.serializer()) ?: AppSettings()
        val entries = List(6) { i ->
            val srv = servers[1 + i % 5]
            app.ghostly.core.model.ExtraProxy("demo-proxy-$i", port = 11080 + i, profileId = profile.id, serverName = srv.name,
                outbound = app.ghostly.core.xray.XrayConfigBuilder.proxyOutbound(srv))
        }
        store.save("settings.json", AppSettings.serializer(), initial.copy(extraProxies = entries))
    }
}

private class ShotPlatform(override val dataDir: String, override val demo: String?, private val desktop: Boolean, override val stage: app.ghostly.core.stage.StageSource? = null) : PlatformInfo {
    override val os = if (desktop) "Windows" else "Android"
    override val osVersion = if (desktop) "11" else "16"
    override val deviceModel = if (desktop) "Desktop" else "Nothing A059"
    override val hwid = "shot-device-0001"
    override val appVersion = if (desktop) {
        System.getProperty("ghostly.preview.desktopVersion")?.let { "$it-preview" } ?: "preview"
    } else "preview"
    override val updateAsset = if (desktop) "Ghostly-Windows.exe" else "Ghostly-Android.apk"
    override val isDesktop: Boolean get() = desktop
    override fun openUrl(url: String) {}
    override fun copyToClipboard(text: String) { java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(text), null) }
    override fun readClipboard(): String? = null
    override fun networkType() = app.ghostly.core.vpn.NetType.WIFI
    override suspend fun downloadVerified(urls: List<String>, sha256: String, size: Long, onProgress: (Float) -> Unit): String {
        repeat(50) { kotlinx.coroutines.delay(100); onProgress((it + 1) / 50f) }
        return "demo-update-no-installer"
    }
    override fun installUpdate(path: String) {} // Never launch a real installer from a demo.
}

private class ShotBackend(vpn: String) : VpnBackend {
    override val state = MutableStateFlow<VpnState>(
        when (vpn) {
            "connected" -> VpnState.Connected(System.currentTimeMillis() - 754_000, "srv1")
            "connecting" -> VpnState.Connecting
            "failed" -> VpnState.Failed("Сервер не ответил за 10 секунд: проверь интернет или выбери другой сервер")
            else -> VpnState.Idle
        },
    )
    override val traffic = MutableStateFlow(if (vpn == "connected") Traffic(180_000, 2_400_000, 34_000_000, 812_000_000) else Traffic())
    override suspend fun connect(server: Server, settings: AppSettings) {
        state.value = VpnState.Connecting
        kotlinx.coroutines.delay(250)
        state.value = VpnState.Connected(System.currentTimeMillis(), server.id)
    }
    override suspend fun disconnect() { state.value = VpnState.Idle }
    override suspend fun ping(server: Server, url: String): Long = 84
    override fun coreVersion(): String = "26.9.9"
}

private object Samples {
    private val now = System.currentTimeMillis()
    private fun json(s: String) = app.ghostly.core.JsonX.decodeFromString(CabinetState.serializer(), s)

    val anon: CabinetState = json(
        """{"ok":true,"auth":false,"trial":true,"plans":[{"id":"week_1","title":"1 Неделя","days":7,"amount":49},{"id":"month_1","title":"1 Месяц","days":30,"amount":129},
        {"id":"month_3","title":"3 Месяца","days":90,"amount":329},{"id":"month_6","title":"6 Месяцев","days":180,"amount":590},{"id":"month_12","title":"12 Месяцев","days":365,"amount":990}],
        "popular":"month_3","prices":{"day":20,"gb":3,"gb_month_max":10,"device":30,"devices_max":10},"topup":{"min":10,"max":100000}}""",
    )

    val state: CabinetState = json(
        """{"ok":true,"auth":true,"trial":false,
        "prices":{"day":20,"gb":3,"gb_month_max":10,"device":30,"devices_max":10},
        "topup":{"min":10,"max":100000},
        "account":{"id":"w_demo","login":"nelxi","guest":false,"totp":false,"created":1759000000,"tg":{"username":"listopaddollar","since":1759100000}},
        "bot":"GhostlyVPNruBot","balance":240,
        "history":[{"delta":-140,"type":"extend_days","note":"extend +7d","ts":${now / 1000 - 3600}},{"delta":500,"type":"web_topup","note":"site topup","ts":${now / 1000 - 86400 * 2}},{"delta":39,"type":"referral_bonus","note":"","ts":${now / 1000 - 86400 * 5}},{"delta":-129,"type":"order_balance","note":"","ts":${now / 1000 - 86400 * 9}},{"delta":100,"type":"web_topup","note":"","ts":${now / 1000 - 86400 * 20}}],
        "subs":[{"id":"sub_demo0000000000a1","plan":"3 Месяца","plan_id":"month_3","expiry":${now + 12L * 86_400_000},"active":true,"traffic_gb":50,"used":11811160064,
          "devices":3,"url":"https://ghostlynex.fun/sub/sub_demo0000000000a1","page":"https://ghostlynex.fun/sub/sub_demo0000000000a1",
          "pools":{"cycle_end":${now + 12L * 86_400_000},"unlimited":false,
            "reg":{"title":"Обычные серверы","used":9663676416,"limit_gb":40,"topup_left":10,"price":3,"blocked":false},
            "wl":{"title":"Белые списки","used":2147483648,"limit_gb":10,"topup_left":20,"price":5,"blocked":false}},
          "hw":[{"id":"6c2f0f1d6d33","model":"Nothing A059","os":"Android 16","ago":"5 минут назад","active":true},{"id":"aa11bb22cc33","model":"Windows PC","os":"Windows 11","ago":"2 часа назад","active":true}],"hwb":[],"bot":true}],
        "orders":[],
        "ref":{"code":"GH0ST7","link":"https://ghostlynex.fun/?ref=GH0ST7","count":3,"earned":117,"percent":30,"max":300},
        "gb_left":10,"sessions":[{"id":"0123456789","ua":"GhostlyVPN/0.3.36 (Android 16; Nothing A059)","ip":"95.24.13.7","last":${now / 1000},"current":true},{"id":"9876543210","ua":"Mozilla/5.0 (Windows NT 10.0) Chrome/141","ip":"95.24.13.7","last":${now / 1000 - 86400}}],
        "plans":[{"id":"week_1","title":"1 Неделя","days":7,"amount":49},{"id":"month_1","title":"1 Месяц","days":30,"amount":129},{"id":"month_3","title":"3 Месяца","days":90,"amount":329},{"id":"month_6","title":"6 Месяцев","days":180,"amount":590},{"id":"month_12","title":"12 Месяцев","days":365,"amount":990}],
        "popular":"month_3","scope":"full","bridge":true,"bot_state":{"prices":{},"discount_left":0,"pending":null}}""",
    )
}
