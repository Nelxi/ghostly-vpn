package app.ghostly.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import app.ghostly.ui.components.pageFade
import androidx.compose.animation.core.tween
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SupportAgent
import app.ghostly.ui.components.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ghostly.core.GhostlyController
import app.ghostly.core.model.Ping
import app.ghostly.core.model.Profile
import app.ghostly.core.model.Server
import app.ghostly.core.vpn.Haptic
import app.ghostly.core.vpn.Traffic
import app.ghostly.core.vpn.VpnState
import app.ghostly.ui.Format
import app.ghostly.ui.Tab
import app.ghostly.ui.components.AccentButton
import app.ghostly.ui.components.AnnouncementCard
import app.ghostly.ui.components.FlagCircle
import app.ghostly.ui.components.GlassCard
import app.ghostly.ui.components.GlowBar
import app.ghostly.ui.components.IconBubble
import app.ghostly.ui.components.KineticText
import app.ghostly.ui.components.OrbState
import app.ghostly.ui.components.RingProgress
import app.ghostly.ui.components.RollingText
import app.ghostly.ui.components.SoftButton
import app.ghostly.ui.components.Sparkline
import app.ghostly.ui.components.appear
import app.ghostly.ui.components.hoverSound
import app.ghostly.ui.components.nightColor
import app.ghostly.ui.components.nightGhost
import app.ghostly.ui.components.ringLeft
import app.ghostly.ui.countryName
import app.ghostly.ui.protocolLabel
import app.ghostly.ui.tabSky
import app.ghostly.ui.theme.Ghost
import app.ghostly.ui.theme.Motion
import app.ghostly.ui.title
import app.ghostly.ui.transportLabel
import kotlinx.coroutines.delay
import app.ghostly.i18n.tr

/** Everything the home screen shows, gathered once and shared by the phone and desktop layouts. */
@Stable
internal class HomeModel(
    val state: VpnState,
    val orb: OrbState,
    val live: HomeLiveState,
    val server: Server?,
    val profile: Profile?,
    val down: SnapshotStateList<Float>,
    val up: SnapshotStateList<Float>,
    /** mihomo: how many selector groups drive the traffic (0 when Xray or none). */
    val mihomoGroups: Int,
)

/** Fast streams are read by their own labels, not while constructing the whole home layout. */
@Stable
internal class HomeLiveState(
    val clock: LongState,
    val traffic: State<Traffic>,
    pings: State<Map<String, Ping>>,
    pending: State<Set<String>>,
    selectedId: String?,
) {
    val ping by derivedStateOf(structuralEqualityPolicy()) { pings.value[selectedId]?.ms }
    val pinging by derivedStateOf(structuralEqualityPolicy()) { selectedId in pending.value }
}

/** Same two effects (including initial sample and clear order), but their keys are read in this scope. */
@Composable
internal fun RecordHomeTraffic(
    traffic: State<Traffic>, orb: OrbState, down: SnapshotStateList<Float>, up: SnapshotStateList<Float>,
) {
    val sample = traffic.value
    LaunchedEffect(sample) {
        down.add(sample.downSpeed.toFloat()); if (down.size > 48) down.removeAt(0)
        up.add(sample.upSpeed.toFloat()); if (up.size > 48) up.removeAt(0)
    }
    LaunchedEffect(orb) { if (orb != OrbState.CONNECTED) { down.clear(); up.clear() } }
}

@Composable
private fun rememberHome(controller: GhostlyController): HomeModel {
    val state by controller.state.collectAsState()
    val traffic = controller.backend.traffic.collectAsState()
    val selectedId by controller.selectedServerId.collectAsState()
    val profiles by controller.profiles.collectAsState()
    val pings = controller.pings.collectAsState()
    val pinging = controller.pinging.collectAsState()
    val liveGroups by controller.mihomoGroups.groups.collectAsState()
    val staticGroups by controller.staticMihomoGroups.collectAsState()
    val settings by controller.settings.collectAsState()

    val server = remember(selectedId, profiles) { controller.selectedServer() }
    val profile = remember(server, profiles) { server?.let { controller.profileOf(it.id) } ?: profiles.firstOrNull() }
    val orb = when (state) {
        is VpnState.Connected -> OrbState.CONNECTED
        VpnState.Connecting, VpnState.Disconnecting -> OrbState.CONNECTING
        is VpnState.Failed -> OrbState.ERROR
        VpnState.Idle -> OrbState.IDLE
    }
    val down = remember { mutableStateListOf<Float>() }
    val up = remember { mutableStateListOf<Float>() }
    RecordHomeTraffic(traffic, orb, down, up)
    val now = remember { mutableLongStateOf(GhostlyController.now()) }
    LaunchedEffect(Unit) { while (true) { now.longValue = GhostlyController.now(); delay(1000) } }
    val live = remember(now, traffic, pings, pinging, server?.id) { HomeLiveState(now, traffic, pings, pinging, server?.id) }
    // Selectors are mihomo's: right after a switch to Xray the old groups must not linger on the card.
    val groupCount by remember(controller) { derivedStateOf(structuralEqualityPolicy()) {
        if (settings.core == app.ghostly.core.model.CoreType.MIHOMO) liveGroups.ifEmpty { staticGroups }.size else 0
    } }
    return remember(state, orb, live, server, profile, groupCount) {
        HomeModel(state, orb, live, server, profile, down, up, groupCount)
    }
}

/** The ghost is the big button: what a tap on it does, for screen readers. */
private fun ghostLabel(m: HomeModel): String = if (m.orb == OrbState.CONNECTED || m.orb == OrbState.CONNECTING) tr("Отключить") else tr("Подключить")

private fun toggle(controller: GhostlyController) {
    controller.haptic(Haptic.HEAVY)
    controller.toggle()
}

// ============================================================================ phone

/**
 * Home: the ghost hangs in the sky over its reflection; below the horizon the tunnel's state with its
 * switch, then two plates: where the traffic goes and how long the subscription lasts. The sky takes the
 * height the rest leaves on the screen, so the whole composition fills it without scrolling.
 */
@Composable
fun HomeScreen(controller: GhostlyController, onPickServer: () -> Unit, contentPadding: PaddingValues) {
    val m = rememberHome(controller)
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val viewport = maxHeight - contentPadding.calculateTopPadding() - contentPadding.calculateBottomPadding()
        var belowH by remember { mutableStateOf(230.dp) }
        val skyTarget = (viewport - belowH).coerceIn(330.dp, 560.dp)
        val skyH by animateDpAsState(skyTarget, Motion.soft())
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(contentPadding).padding(horizontal = 18.dp),
        ) {
            // Above the horizon: the header, banners, and the ghost in what is left of the sky.
            Column(Modifier.fillMaxWidth().height(skyH).tabSky(Tab.HOME)) {
                HomeHeader(m, controller)
                app.ghostly.ui.components.UpdateBanner(controller, Modifier.padding(top = 12.dp))
                app.ghostly.ui.components.SpeedFixBanner(controller, Modifier.padding(top = 12.dp))
                AnnouncementCard(controller, Modifier.padding(top = 12.dp))
                BoxWithConstraints(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    val ghost = minOf(maxHeight * 0.8f, maxWidth * 0.58f, 236.dp).coerceAtLeast(96.dp)
                    Box(Modifier.size(ghost).nightGhost(Tab.HOME, ghostLabel(m)) { toggle(controller) })
                }
            }
            // On the water.
            Column(Modifier.fillMaxWidth().onSizeChanged { belowH = with(density) { it.height.toDp() } }) {
                Spacer(Modifier.height(26.dp))
                StatusBlock(m, controller, Modifier.padding(start = 4.dp))
                Spacer(Modifier.height(24.dp))
                HomePlates(m, controller, onPickServer)
                m.profile?.notice?.let { n ->
                    Spacer(Modifier.height(12.dp))
                    GlassCard(Modifier.fillMaxWidth(), padding = 14.dp) { ProviderNoticeBlock(n, controller) }
                }
                Spacer(Modifier.height(14.dp))
            }
        }
    }
}

@Composable
private fun HomeHeader(m: HomeModel, controller: GhostlyController) {
    Row(Modifier.fillMaxWidth().padding(top = 6.dp).heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            "Ghostly",
            style = MaterialTheme.typography.titleLarge.copy(fontSize = 21.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp),
            modifier = Modifier.weight(1f).padding(start = 4.dp),
        )
        app.ghostly.ui.components.NoticeBell(controller)
        m.profile?.supportUrl?.let { url ->
            Spacer(Modifier.width(8.dp))
            IconBubble(Icons.Rounded.SupportAgent, onClick = { controller.platform.openUrl(url) })
        }
    }
}

/** The two plates: the server (or the selectors) and the subscription. */
@Composable
private fun HomePlates(m: HomeModel, controller: GhostlyController, onPickServer: () -> Unit, modifier: Modifier = Modifier) {
    val sub = m.profile?.takeIf { it.url != null || it.info != null }
    Row(modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        ServerPlate(m, onPickServer, Modifier.weight(1f).fillMaxHeight().appear(0))
        if (sub != null) SubscriptionPlate(sub, m.live.clock, controller, Modifier.weight(1f).fillMaxHeight().appear(1))
    }
}

// ============================================================================ desktop

/**
 * Wide layout: the main column has the shot (the ghost in its sky, the tunnel's state and the plates on the
 * water), the servers stand at full height on the right as before. The night still fills the window behind.
 */
@Composable
fun HomeDesktop(controller: GhostlyController, onAdd: () -> Unit, onServers: () -> Unit = {}) {
    val m = rememberHome(controller)
    val c = Ghost.colors
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // The servers panel narrows first and hides when the main column would drop under 480 dp (they stay
        // one click away on the «Серверы» tab).
        val contentWidth = maxWidth - 52.dp
        val panel = (contentWidth * 0.36f).coerceIn(320.dp, 400.dp)
        val showPanel = contentWidth - panel - 22.dp >= 480.dp
        Row(Modifier.fillMaxSize()) {
            BoxWithConstraints(Modifier.weight(1f).fillMaxHeight()) {
                var belowH by remember { mutableStateOf(250.dp) }
                val skyH by animateDpAsState((maxHeight - 44.dp - belowH).coerceIn(250.dp, 430.dp), Motion.soft())
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                        .padding(start = 28.dp, end = if (showPanel) 22.dp else 24.dp, top = 22.dp, bottom = 22.dp),
                ) {
                    Column(Modifier.fillMaxWidth().height(skyH).tabSky(Tab.HOME)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                HomeGreeting(m.live.clock, controller)
                                m.profile?.let { app.ghostly.ui.components.FlagText(it.name, style = MaterialTheme.typography.bodyMedium, color = c.ink2, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            }
                            app.ghostly.ui.components.NoticeBell(controller)
                            m.profile?.supportUrl?.let { url ->
                                Spacer(Modifier.width(8.dp))
                                IconBubble(Icons.Rounded.SupportAgent, onClick = { controller.platform.openUrl(url) })
                            }
                        }
                        AnnouncementCard(controller, Modifier.widthIn(max = 760.dp).padding(top = 12.dp))
                        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                            val ghost = minOf(maxHeight * 0.86f, 250.dp).coerceAtLeast(96.dp)
                            Box(Modifier.size(ghost).nightGhost(Tab.HOME, ghostLabel(m)) { toggle(controller) })
                        }
                    }
                    Column(Modifier.fillMaxWidth().onSizeChanged { belowH = with(density) { it.height.toDp() } }) {
                        Spacer(Modifier.height(22.dp))
                        StatusBlock(m, controller, Modifier.padding(start = 4.dp))
                        Spacer(Modifier.height(20.dp))
                        HomePlates(m, controller, onPickServer = onServers)
                        AnimatedVisibility(m.orb == OrbState.CONNECTED, enter = expandVertically(clip = false), exit = shrinkVertically(clip = false)) {
                            Row(Modifier.fillMaxWidth().pageFade(this, 220, 160).padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                SpeedPlate(tr("Загрузка"), Icons.Rounded.ArrowDownward, m.live.traffic, true, m.down, c.ok, Modifier.weight(1f))
                                SpeedPlate(tr("Отдача"), Icons.Rounded.ArrowUpward, m.live.traffic, false, m.up, c.accent, Modifier.weight(1f))
                            }
                        }
                        m.profile?.notice?.let { n ->
                            Spacer(Modifier.height(12.dp))
                            GlassCard(Modifier.fillMaxWidth(), padding = 14.dp) { ProviderNoticeBlock(n, controller) }
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }
            if (showPanel) GlassCard(
                Modifier.padding(end = 24.dp, top = 22.dp, bottom = 22.dp).width(panel).fillMaxHeight().appear(1),
                padding = 0.dp, strong = true,
            ) {
                Text(tr("Серверы"), style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 20.dp, end = 12.dp, top = 18.dp))
                ServersScreen(controller, PaddingValues(bottom = 12.dp), onAdd = onAdd, showHeader = false, compact = true)
            }
        }
    }
}

@Composable
private fun HomeGreeting(clock: LongState, controller: GhostlyController) {
    val label by remember(clock, controller) { homeGreeting(clock) { controller.platform.utcOffsetMinutes() } }
    Text(label, style = MaterialTheme.typography.headlineMedium)
}

internal fun homeGreeting(clock: LongState, offsetMinutes: () -> Int): State<String> =
    derivedStateOf(structuralEqualityPolicy()) { greeting(clock.longValue, offsetMinutes()) }

@Composable
private fun SessionDuration(clock: LongState, since: Long, style: TextStyle) {
    RollingText(Format.duration(clock.longValue - since), style = style)
}

@Composable
private fun LiveSpeed(traffic: State<Traffic>, down: Boolean, style: TextStyle, color: Color) {
    val sample = traffic.value
    RollingText(Format.speed(if (down) sample.downSpeed else sample.upSpeed), style = style, color = color)
}

/** Time-of-day greeting for the desktop header (local clock). */
private fun greeting(nowMs: Long, offsetMin: Int): String {
    val h = app.ghostly.ui.components.ShowClock.wallMs?.let { ((it / 3_600_000) % 24).toInt() }
        ?: (((nowMs / 60_000 + offsetMin) / 60) % 24).toInt()
    return when (h) {
        in 5..11 -> tr("Доброе утро")
        in 12..17 -> tr("Добрый день")
        in 18..22 -> tr("Добрый вечер")
        else -> tr("Доброй ночи")
    }
}

// ============================================================================ pieces

/** What the line under the status headline shows. */
private enum class StatusLine { SINGING, CONNECTED, FAILED, CONNECTING, DISCONNECTING, IDLE }

/** Which switch stands beside the headline. */
private enum class SwitchKind { CONNECT, DISCONNECT, CANCEL, WAIT, RETRY }

/**
 * Under the horizon: what the tunnel is doing in big letters with its switch beside them (off it is the one
 * coloured thing on the screen, on it turns into a quiet plate), and a line about it across the full width.
 * Every change moves: the headline types itself, the switch morphs, the line slides and the block's height
 * follows smoothly — a song starting or a connection dropping never makes the layout jump.
 */
@Composable
private fun StatusBlock(m: HomeModel, controller: GhostlyController, modifier: Modifier = Modifier) {
    val c = Ghost.colors
    val stage = app.ghostly.ui.stage.LocalStage.current
    val singing = stage?.track?.value?.playing == true
    val title = when (m.orb) {
        OrbState.IDLE -> tr("Не подключено")
        OrbState.CONNECTING -> if (m.state == VpnState.Disconnecting) tr("Отключаюсь…") else tr("Подключаюсь…")
        OrbState.CONNECTED -> tr("Под защитой")
        OrbState.ERROR -> tr("Не удалось подключиться")
    }
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            BoxWithConstraints(Modifier.weight(1f)) {
                val room = maxWidth
                FittedKinetic(title, MaterialTheme.typography.displayMedium, if (m.orb == OrbState.ERROR) c.bad else c.ink, room, 22.sp)
            }
            Spacer(Modifier.width(12.dp))
            val kind = when {
                m.orb == OrbState.CONNECTED -> SwitchKind.DISCONNECT
                m.state == VpnState.Connecting -> SwitchKind.CANCEL
                m.state == VpnState.Disconnecting -> SwitchKind.WAIT
                m.orb == OrbState.ERROR -> SwitchKind.RETRY
                else -> SwitchKind.CONNECT
            }
            AnimatedContent(
                kind,
                transitionSpec = {
                    scaleIn(tween(380, easing = Motion.Ease), initialScale = 0.86f) togetherWith
                        scaleOut(tween(180), targetScale = 0.9f) using SizeTransform(clip = false)
                },
                contentAlignment = Alignment.CenterEnd,
                label = "switch",
            ) { k ->
                val go = { toggle(controller) }
                Box(Modifier.pageFade(this, 220, 120)) {
                    when (k) {
                        SwitchKind.DISCONNECT -> SoftButton(tr("Отключить"), go, icon = Icons.Rounded.PowerSettingsNew)
                        SwitchKind.CANCEL -> SoftButton(tr("Отменить"), go, icon = Icons.Rounded.Close)
                        SwitchKind.WAIT -> SoftButton(tr("Отключаю…"), {}, tint = c.ink3)
                        SwitchKind.RETRY -> AccentButton(tr("Ещё раз"), go, icon = Icons.Rounded.Refresh)
                        SwitchKind.CONNECT -> AccentButton(tr("Подключить"), go, icon = Icons.Rounded.PowerSettingsNew, enabled = m.server != null || m.mihomoGroups > 0)
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        val lineKind = when {
            singing && stage != null && m.state !is VpnState.Failed -> StatusLine.SINGING
            m.state is VpnState.Connected -> StatusLine.CONNECTED
            m.state is VpnState.Failed -> StatusLine.FAILED
            m.state == VpnState.Connecting -> StatusLine.CONNECTING
            m.state == VpnState.Disconnecting -> StatusLine.DISCONNECTING
            else -> StatusLine.IDLE
        }
        val line = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, color = c.ink2, fontFeatureSettings = "tnum")
        AnimatedContent(
            lineKind,
            transitionSpec = {
                (fadeIn(tween(260, delayMillis = 90)) + slideInVertically(tween(420, easing = Motion.Ease)) { it / 3 }) togetherWith
                    (fadeOut(tween(140)) + slideOutVertically(tween(220)) { -it / 4 }) using SizeTransform(clip = false)
            },
            modifier = Modifier.fillMaxWidth(),
            label = "line",
        ) { k ->
            when (k) {
                // The song: the ghost sings it across the full width.
                StatusLine.SINGING -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    stage?.let { app.ghostly.ui.stage.SungLine(it) }
                }
                StatusLine.CONNECTED -> Column {
                    val since = (m.state as? VpnState.Connected)?.since
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(placeName(m) + " · ", style = line, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                        if (since != null) SessionDuration(m.live.clock, since, line)
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val small = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum")
                        Icon(Icons.Rounded.ArrowDownward, null, tint = c.ok, modifier = Modifier.size(13.dp))
                        Spacer(Modifier.width(3.dp))
                        LiveSpeed(m.live.traffic, true, small, c.ink3)
                        Spacer(Modifier.width(14.dp))
                        Icon(Icons.Rounded.ArrowUpward, null, tint = c.accent, modifier = Modifier.size(13.dp))
                        Spacer(Modifier.width(3.dp))
                        LiveSpeed(m.live.traffic, false, small, c.ink3)
                    }
                }
                StatusLine.FAILED -> Column {
                    val message = (m.state as? VpnState.Failed)?.message.orEmpty()
                    Text(message, style = MaterialTheme.typography.bodySmall, color = c.ink3, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Row(
                        Modifier.padding(top = 6.dp).clip(RoundedCornerShape(10.dp)).hoverSound()
                            .clickable { controller.platform.copyToClipboard(message); controller.haptic() }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Rounded.ContentCopy, null, tint = c.accent, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(tr("Скопировать ошибку"), style = MaterialTheme.typography.labelMedium, color = c.accent)
                    }
                }
                StatusLine.CONNECTING -> Text(tr("Устанавливаю туннель"), style = line, maxLines = 2)
                StatusLine.DISCONNECTING -> Text(placeName(m), style = line, maxLines = 1, overflow = TextOverflow.Ellipsis)
                StatusLine.IDLE -> Text(
                    if (controller.platform.isDesktop) tr("Нажми на призрака, чтобы включить") else tr("Коснись призрака, чтобы включить"),
                    style = line, maxLines = 2,
                )
            }
        }
        if (lineKind != StatusLine.SINGING) NetworkLine(controller)
    }
}

/**
 * What the network itself lets through, measured past the tunnel (Yandex / VK against Google / Cloudflare):
 * «Мобильная сеть · белые списки включены», «Wi-Fi · без ограничений» or «нет интернета даже без VPN».
 * Asked once a minute while the home screen is shown.
 */
@Composable
private fun NetworkLine(controller: GhostlyController) {
    val c = Ghost.colors
    LaunchedEffect(Unit) {
        while (true) {
            runCatching { controller.refreshNetwork() }
            kotlinx.coroutines.delay(60_000)
        }
    }
    val net by controller.network.collectAsState()
    androidx.compose.animation.AnimatedVisibility(net != null, enter = fadeIn(tween(300)), exit = fadeOut(tween(200))) {
        val n = net ?: return@AnimatedVisibility
        val type = when (n.type) {
            app.ghostly.core.vpn.NetType.WIFI -> "Wi-Fi"
            app.ghostly.core.vpn.NetType.CELLULAR -> tr("Мобильная сеть")
            app.ghostly.core.vpn.NetType.ETHERNET -> tr("Кабель")
            app.ghostly.core.vpn.NetType.UNKNOWN -> tr("Сеть")
        }
        val (text, tint, icon) = when (n.mode) {
            app.ghostly.core.vpn.NetMode.OPEN -> Triple(tr("{0} · без ограничений", type), c.ink3, Icons.Rounded.Wifi)
            app.ghostly.core.vpn.NetMode.WHITELIST -> Triple(tr("{0} · белые списки включены", type), c.accent, Icons.Rounded.Shield)
            app.ghostly.core.vpn.NetMode.OFFLINE -> Triple(tr("Нет интернета даже без VPN"), c.bad, Icons.Rounded.WifiOff)
        }
        Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = tint, modifier = Modifier.size(13.dp))
            Spacer(Modifier.width(5.dp))
            Text(text, style = MaterialTheme.typography.bodySmall, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A server's name without the decoration a plate has no room for: leading emoji, a note in brackets. */
private fun plainName(name: String): String =
    name.replace(Regex("^[^\\p{L}\\p{N}]+"), "").substringBefore(" (").trim().ifEmpty { name }

/** One line of text that cross-fades (with a small rise) when it changes instead of flipping at once. */
@Composable
private fun SwapText(text: String, style: TextStyle, color: Color = Color.Unspecified) {
    AnimatedContent(
        text,
        transitionSpec = {
            slideInVertically(tween(300, easing = Motion.Ease)) { it / 3 } togetherWith
                androidx.compose.animation.ExitTransition.None using SizeTransform(clip = false)
        },
        label = "swap",
    ) { t -> Text(t, modifier = Modifier.pageFade(this, 220, 120), style = style, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis) }
}

/** "Нидерланды" for a server with a flag, otherwise its own title. */
private fun placeName(m: HomeModel): String {
    val s = m.server ?: return tr("Сервер не выбран")
    if (m.mihomoGroups > 0) return tr("Селекторы")
    val t = s.title()
    return t.flag?.let { countryName(it) } ?: plainName(t.title)
}

/** The status headline, letters flying in; shrinks to stay on one line beside the switch. */
@Composable
private fun FittedKinetic(text: String, style: TextStyle, color: Color, maxWidth: Dp, min: androidx.compose.ui.unit.TextUnit) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val fitted = remember(text, style, maxWidth) {
        fun at(size: Float) = style.copy(fontSize = size.sp, lineHeight = (size * 1.08f).sp, letterSpacing = (size * -0.03f).sp)
        // KineticText sets every letter on its own (no kerning between them): measure it the same way.
        fun width(size: Float): Int = text.sumOf { ch -> measurer.measure(ch.toString(), at(size), maxLines = 1, softWrap = false).size.width }
        var size = style.fontSize.value
        val limit = with(density) { maxWidth.toPx() }
        while (size > min.value && width(size) > limit) size -= 1f
        at(size) to (width(size) <= limit)
    }
    // Too long even small (a long error, a long language): two lines of plain text rather than a cut word.
    if (fitted.second) KineticText(text, style = fitted.first, color = color)
    else Text(text, style = fitted.first, color = color, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

/** Where the traffic goes: the server (flag, country, ping) or, on mihomo, its selectors. */
@Composable
private fun ServerPlate(m: HomeModel, onClick: () -> Unit, modifier: Modifier) {
    val c = Ghost.colors
    val server = m.server
    GlassCard(modifier, shape = RoundedCornerShape(22.dp), padding = 14.dp, onClick = onClick) {
        Row(Modifier.fillMaxHeight().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            val t = server?.title()
            when {
                m.mihomoGroups > 0 -> Bubble(Icons.Rounded.AccountTree)
                t?.flag != null -> FlagCircle(t.flag, 30.dp, Modifier.nightColor())
                server?.isAuto == true -> Bubble(Icons.Rounded.AutoAwesome)
                else -> Bubble(Icons.Rounded.Shield)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                val name = when {
                    m.mihomoGroups > 0 -> tr("Селекторы")
                    server == null -> tr("Не выбран")
                    t?.flag != null -> countryName(t.flag)
                    else -> plainName(t?.title.orEmpty())
                }
                SwapText(name, MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp))
                Spacer(Modifier.height(3.dp))
                val sub = when {
                    m.mihomoGroups > 0 -> tr("группы: {0}", m.mihomoGroups)
                    server == null -> tr("Выбрать сервер")
                    else -> {
                        val ms = m.live.ping
                        val ping = when {
                            m.live.pinging -> "···"
                            ms != null && ms > 0 -> tr("{0} мс", ms)
                            else -> null
                        }
                        // The country is the title already: the line names the server itself (or its protocol).
                        val what = if (t?.flag != null) plainName(listOfNotNull(t.title, t.subtitle).joinToString(" · ")) else (server.transportLabel() ?: server.protocolLabel())
                        listOfNotNull(ping, what.ifBlank { null }).joinToString(" · ")
                    }
                }
                SwapText(sub, MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, fontFeatureSettings = "tnum"))
            }
        }
    }
}

@Composable
private fun Bubble(icon: ImageVector) {
    val c = Ghost.colors
    Box(Modifier.size(30.dp).clip(CircleShape).background(lerp(Color.White.copy(alpha = 0.08f), c.accent.copy(alpha = 0.18f), c.lit)), contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = lerp(c.ink2, c.accent, c.lit), modifier = Modifier.size(16.dp))
    }
}

/** How long the subscription lasts: a small ring and the date (or the traffic when there is no end). */
@Composable
private fun SubscriptionPlate(profile: Profile, clock: LongState, controller: GhostlyController, modifier: Modifier) {
    val c = Ghost.colors
    val nav = LocalSubscriptionNav.current
    val view by remember(profile, clock, controller) {
        subscriptionClockView(profile, clock) { controller.platform.utcOffsetMinutes() }
    }
    GlassCard(modifier, shape = RoundedCornerShape(22.dp), padding = 14.dp, onClick = { nav.open(profile.id) }) {
        Row(Modifier.fillMaxHeight().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            val tone = when (view.tone) {
                ExpiryTone.EXPIRED -> c.bad
                ExpiryTone.SOON -> c.warn
                ExpiryTone.NORMAL -> lerp(Color(0xFFBFC4CF), c.accent, c.lit)
            }
            RingProgress(view.fraction, tone, Modifier.size(34.dp), stroke = 3.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                SwapText(view.head, MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp), if (tone == c.bad || tone == c.warn) tone else c.ink)
                Spacer(Modifier.height(3.dp))
                Text(view.sub, style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

internal enum class ExpiryTone { NORMAL, SOON, EXPIRED }
internal data class SubscriptionClockView(val head: String, val sub: String, val fraction: Float, val tone: ExpiryTone)

internal fun subscriptionClockView(profile: Profile, clock: LongState, offsetMinutes: () -> Int): State<SubscriptionClockView> =
    derivedStateOf(structuralEqualityPolicy()) {
        val info = profile.info
        when {
            info == null -> SubscriptionClockView(profile.name, Format.updatedAgo(profile.updatedAt, clock.longValue), 1f, ExpiryTone.NORMAL)
            info.unlimitedTime -> SubscriptionClockView(tr("Бессрочно"), trafficSummary(info), 1f, ExpiryTone.NORMAL)
            else -> {
                val left = info.expire * 1000 - clock.longValue
                val (num, unit, frac) = ringLeft(left)
                val tone = when {
                    left <= 0 -> ExpiryTone.EXPIRED
                    left < 3 * 86_400_000L -> ExpiryTone.SOON
                    else -> ExpiryTone.NORMAL
                }
                SubscriptionClockView(
                    if (left <= 0) tr("Истекла") else "$num $unit",
                    if (left > 0) tr("до {0}", Format.dateShort(info.expire, offsetMinutes())) else trafficSummary(info),
                    frac, tone,
                )
            }
        }
    }

private fun trafficSummary(info: app.ghostly.core.model.SubscriptionInfo): String = if (info.unlimitedTraffic)
    "${Format.bytes(info.used)} · ∞" else tr("{0} из {1}", Format.bytes(info.used), Format.bytes(info.total))

/** Live traffic one way (desktop): the speed rolling, the total, a sparkline. */
@Composable
private fun SpeedPlate(label: String, icon: ImageVector, traffic: State<Traffic>, down: Boolean, history: List<Float>, color: Color, modifier: Modifier) {
    val sample = traffic.value
    val speed = if (down) sample.downSpeed else sample.upSpeed
    val total = if (down) sample.downTotal else sample.upTotal
    val c = Ghost.colors
    GlassCard(modifier, shape = RoundedCornerShape(22.dp), padding = 14.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = color, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(6.dp))
            Text(label, style = MaterialTheme.typography.labelMedium, color = c.ink3, modifier = Modifier.weight(1f))
            Text(tr("всего {0}", Format.bytes(total)), style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.height(6.dp))
        RollingText(Format.speed(speed), style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum"), color = c.ink)
        Spacer(Modifier.height(6.dp))
        Sparkline(history, color, Modifier.fillMaxWidth().height(30.dp))
    }
}

/** One traffic pool: title, used / total and a glowing bar (mint for regular, violet for white lists). */
@Composable
fun PoolBar(p: app.ghostly.core.model.TrafficPool) {
    val c = Ghost.colors
    val frac = if (p.total > 0) p.used.toFloat() / p.total else 0f
    val color = when {
        frac > 0.95f -> c.bad
        frac > 0.8f -> c.warn
        p.isWhitelist -> c.accent
        else -> c.ok
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(8.dp))
        Text(p.title, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
        Text(
            if (p.total > 0) tr("{0} из {1}", Format.bytes(p.used), Format.bytes(p.total)) else "${Format.bytes(p.used)} · ∞",
            style = MaterialTheme.typography.labelMedium, color = c.ink2,
        )
    }
    Spacer(Modifier.height(6.dp))
    GlowBar(frac, color)
}
