package app.ghostly.core

import app.ghostly.core.link.LinkParser
import app.ghostly.core.link.decodeBase64Lenient
import app.ghostly.core.link.percentDecode
import app.ghostly.core.model.ExtraProxy
import app.ghostly.core.model.ExtraProxyMode
import app.ghostly.core.vpn.ExtraSocksReason
import app.ghostly.core.vpn.ExtraSocksStatus
import app.ghostly.core.model.AppSettings
import app.ghostly.core.model.Ping
import app.ghostly.core.model.PingMethod
import app.ghostly.core.model.Profile
import app.ghostly.core.model.Server
import app.ghostly.core.store.FileStore
import app.ghostly.core.sub.SubscriptionClient
import app.ghostly.core.sub.SubscriptionParser
import app.ghostly.core.vpn.HandoverRecovery
import app.ghostly.core.vpn.NetMode
import app.ghostly.core.vpn.NetProbe
import app.ghostly.core.vpn.NetProbeCache
import app.ghostly.core.vpn.NetType
import app.ghostly.core.vpn.PlatformInfo
import app.ghostly.core.vpn.Probe
import app.ghostly.core.vpn.RouteRecovery
import app.ghostly.core.vpn.VpnBackend
import app.ghostly.core.vpn.VpnState
import app.ghostly.core.vpn.tunnelSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import app.ghostly.core.mihomo.forCore
import app.ghostly.core.mihomo.visibleFor
import app.ghostly.core.mihomo.withFetched
import app.ghostly.core.sub.reconcileRoutes
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlin.random.Random
import kotlin.time.Clock
import app.ghostly.i18n.tr

@Serializable
private data class UiState(
    val selectedServerId: String? = null,
    val favorites: Set<String> = emptySet(),
    val pings: Map<String, Ping> = emptyMap(),
    val onboarded: Boolean = false,
    /** Update version the user closed with ✕ — not offered again until a newer one appears. */
    val dismissedUpdate: String? = null,
    /** mihomo selector choices per profile (profileId → group → member): survive reconnects and restarts. */
    val mihomoPicks: Map<String, Map<String, String>> = emptyMap(),
    /** The last hand-over of an update to the installer: bounds what the background updater does by itself. */
    val updateTry: app.ghostly.core.update.InstallTry? = null,
    val pingCacheVersion: Int = 0,
)

class GhostlyController(
    val platform: PlatformInfo,
    val backend: VpnBackend,
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val store = FileStore(platform.dataDir)
    private val profileStore = app.ghostly.core.store.ProfileStore(store, platform.profileProtector)
    private val subs = SubscriptionClient(platform)

    private val _profiles = MutableStateFlow(profileStore.loadOrRecover() ?: emptyList())
    /** Profiles for the chosen core only (see [app.ghostly.core.mihomo.visibleFor]). */
    val profiles: StateFlow<List<Profile>> by lazy {
        kotlinx.coroutines.flow.combine(_profiles, profileCore) { list, core -> list.mapNotNull { it.visibleFor(core) } }
            .stateIn(scope, kotlinx.coroutines.flow.SharingStarted.Eagerly, visibleProfiles())
    }

    private fun visibleProfiles(): List<Profile> = _profiles.value.mapNotNull { it.visibleFor(_settings.value.core) }

    private val _settings = MutableStateFlow(store.load(SETTINGS, AppSettings.serializer()) ?: AppSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()
    private val profileCore = _settings.map { it.core }.distinctUntilChanged()

    /** The accent being dragged on the hue strip: shown live, saved once on release (null = none). */
    val accentPreview = MutableStateFlow<Long?>(null)

    private val _ui = MutableStateFlow(store.load(STATE, UiState.serializer()) ?: UiState())

    private val _selected = MutableStateFlow(_ui.value.selectedServerId)
    val selectedServerId: StateFlow<String?> = _selected.asStateFlow()

    private val _favorites = MutableStateFlow(_ui.value.favorites)
    val favorites: StateFlow<Set<String>> = _favorites.asStateFlow()

    private val pingEpoch = MutableStateFlow(0L)
    private val _pings = MutableStateFlow(_ui.value.pings.takeIf { _ui.value.pingCacheVersion == PING_CACHE_VERSION }.orEmpty())
    val pings: StateFlow<Map<String, Ping>> = _pings.asStateFlow()

    private val _mihomoPicks = MutableStateFlow(_ui.value.mihomoPicks)

    private val _pinging = MutableStateFlow<Set<String>>(emptySet())
    val pinging: StateFlow<Set<String>> = _pinging.asStateFlow()

    private val _refreshing = MutableStateFlow<Set<String>>(emptySet())
    val refreshing: StateFlow<Set<String>> = _refreshing.asStateFlow()

    private var dismissedUpdate: String? = _ui.value.dismissedUpdate
    @kotlin.concurrent.Volatile
    private var updateTry: app.ghostly.core.update.InstallTry? = _ui.value.updateTry

    /** Server-tunable look (glow, parallax, seasonal accent, announcement) — changes without an app update. */
    val design = app.ghostly.core.design.RemoteDesign(store, "GhostlyVPN/${platform.appVersion} (${platform.os})")

    /** Messages from Ghostly (to everyone or to this person), shown in the app window. */
    val notices = app.ghostly.core.notice.Notices(store, platform, "GhostlyVPN/${platform.appVersion} (${platform.os})")

    fun loadNoticeHistory() {
        scope.launch(Dispatchers.IO) { runCatching { notices.loadHistory(_profiles.value) } }
    }

    fun dismissNotice(id: Long) {
        scope.launch(Dispatchers.IO) { runCatching { notices.dismiss(id) } }
    }

    /** Proxy groups (selectors) of the running mihomo core. */
    val mihomoGroups = app.ghostly.core.mihomo.MihomoGroups(backend as? app.ghostly.core.mihomo.DualCoreBackend, scope) { _settings.value.mihomoPingUrl }

    /** App self-update (our server first, GitHub mirror), verified by SHA-256. */
    val updater = app.ghostly.core.update.Updater(
        platform,
        lastTry = { updateTry },
        saveTry = { updateTry = it; saveUi() },
        autoDownloadAllowed = {
            app.ghostly.core.update.Updater.autoNetworkAllowed(platform.isDesktop, _settings.value.autoUpdateWifiOnly, platform.updateNetworkType())
        },
    ) { v -> v == dismissedUpdate }

    private val updateWake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)

    /** The app came to the screen: an update that waits for that can be installed now (see the update loop). */
    fun appShown() {
        updateWake.trySend(Unit)
    }

    /** The log of the last run of [core] (Xray or mihomo), newest lines last; null when empty. */
    suspend fun coreLogs(core: app.ghostly.core.model.CoreType): String? =
        (backend as? app.ghostly.core.mihomo.DualCoreBackend)?.coreLogs(core) ?: backend.coreLogs()

    fun copyDiagnostics() {
        platform.copyToClipboard(supportReport(platform, settings.value, state.value))
        toast(tr("Диагностика скопирована"))
    }

    /** Copies (or shares) the core's log for a support message, headed with what support asks first. */
    fun exportLogs(core: app.ghostly.core.model.CoreType, share: Boolean) {
        scope.launch(Dispatchers.IO) {
            val name = if (core == app.ghostly.core.model.CoreType.MIHOMO) "Mihomo" else "Xray"
            val logs = coreLogs(core)
            if (logs == null) {
                _events.emit(tr("Журнал {0} пуст — сначала попробуй подключиться на этом ядре", name))
                return@launch
            }
            val head = "Ghostly ${platform.appVersion} · ${platform.os} ${platform.osVersion} · ${platform.deviceModel}\n" +
                tr("Ядро: {0} · {1}\n\n", name, backend.coreVersion())
            if (share) platform.share(head + logs)
            else {
                platform.copyToClipboard(head + logs)
                _events.emit(tr("Журнал {0} скопирован — вставь его в чат поддержки", name))
            }
        }
    }

    // ------------------------------------------------------------------ Ghostly account

    private val account = app.ghostly.core.account.GhostlyAccount(platform) { subs.userAgent }

    /** Ghostly's own subscription (the one in use first), or null: the account section is only for ours. */
    fun ghostlyProfile(): Profile? {
        val ours = _profiles.value.filter { p -> p.url?.let { app.ghostly.core.sub.GhostlyDomains.isOurs(it) } == true }
        return ours.firstOrNull { p -> p.servers.any { it.id == _selected.value } } ?: ours.firstOrNull()
    }

    private fun subIdsInApp(): Set<String> =
        _profiles.value.mapNotNull { p -> p.url?.let { app.ghostly.core.account.Cabinet.subIdOf(it) } }.toSet()

    /** Is the Ghostly subscription [subId] added to the app (with any core)? */
    fun hasSubscription(subId: String): Boolean = subId in subIdsInApp()

    /** The Ghostly account inside the app: subscription, balance, devices, purchases (see [app.ghostly.core.account.Cabinet]). */
    val cabinet: app.ghostly.core.account.Cabinet by lazy {
        app.ghostly.core.account.Cabinet(
            platform, store, scope,
            toast = { _events.emit(it) },
            haptic = { haptic(it, fromUser = false) },
            ghostlySub = { ghostlyProfile()?.url },
            appSubIds = ::subIdsInApp,
            importSub = { url -> import(url) },
            refreshSub = { id ->
                _profiles.value.filter { p -> p.url?.let { app.ghostly.core.account.Cabinet.subIdOf(it) } == id }.forEach { refresh(it.id) }
            },
            tunnelPort = { backend.appPort },
        )
    }

    private val _openCabinet = MutableSharedFlow<Unit>(extraBufferCapacity = 4)

    /** Asks the UI to bring the cabinet up (its tab, or the cabinet page over the first screen). */
    val openCabinet: SharedFlow<Unit> = _openCabinet

    /** Opens the in-app cabinet on [section] ("cabinet", "renew", "topup", "devices"), for [subId] when given. */
    fun openAccount(section: String = "cabinet", subId: String? = null) {
        cabinet.request(section, subId)
        _openCabinet.tryEmit(Unit)
    }

    /** The site cabinet in the browser, signed in when the server allows it (for what the app does not show). */
    fun openAccountOnSite(section: String = "cabinet") {
        val url = ghostlyProfile()?.url ?: return platform.openUrl("https://${app.ghostly.core.sub.GhostlyDomains.COM}/#cabinet")
        scope.launch(Dispatchers.IO) {
            val link = runCatching { account.cabinet(url, section, backend.appPort) }.getOrNull()
            platform.openUrl(link?.url ?: app.ghostly.core.account.GhostlyAccount.fallback(url, section))
            app.ghostly.core.account.GhostlyAccount.hint(link)?.let { _events.emit(it) }
        }
    }

    /**
     * Links into Ghostly's own cabinet or bot (a «Продлить» button, a notice's button) open the cabinet in
     * the app; anything else goes to the browser.
     */
    fun openLink(url: String) {
        val target = app.ghostly.core.account.Cabinet.linkTarget(url)
        if (target != null) openAccount(target.first, target.second) else platform.openUrl(url)
    }

    fun dismissUpdate() {
        dismissedUpdate = updater.offer.value?.version
        updater.hide()
        saveUi()
    }

    fun installUpdate(offer: app.ghostly.core.update.UpdateOffer) {
        scope.launch(Dispatchers.IO) { updater.install(offer) }
    }

    fun checkUpdates(manual: Boolean) {
        scope.launch(Dispatchers.IO) {
            val result = runCatching { updater.check(force = manual) }
            if (manual) {
                val message = result.fold(
                    onSuccess = { offer ->
                        offer?.let { tr("Вышла версия {0} — можно обновиться", it.version) } ?: updater.lastCheck.value
                    },
                    onFailure = { if (it is CancellationException) throw it else null },
                )
                _events.emit(message ?: tr("Не удалось проверить обновления"))
            }
        }
    }

    private val _onboarded = MutableStateFlow(_ui.value.onboarded || _profiles.value.isNotEmpty())
    val onboarded: StateFlow<Boolean> = _onboarded.asStateFlow()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 8)
    /** One-shot messages for toasts. */
    val events: SharedFlow<String> = _events

    val state: StateFlow<VpnState> get() = backend.state

    private var failoverAttempts = 0
    @kotlin.concurrent.Volatile private var userWantsConnection = false

    /** Servers that stopped working lately: id → when (see [app.ghostly.core.vpn.Failover]). */
    private val failedAt = MutableStateFlow<Map<String, Long>>(emptyMap())

    /** When «nothing answers, staying» was last said, so a long outage doesn't repeat it every round. */
    private var noneAnsweredSaidAt = 0L

    /** When a failover last found no server that answers (0 = it found one). */
    private var noneAnsweredAt = 0L

    /** Tries on the same server after a failure (see [app.ghostly.core.vpn.ConnectRetry]). */
    private var retryAttempts = 0
    private var retryJob: kotlinx.coroutines.Job? = null

    /** The running tunnel follows server/mode changes; a burst of taps collapses into one reconnect onto the last state. */
    private val applier = app.ghostly.core.vpn.TunnelApplier(
        scope, APPLY_DEBOUNCE_MS,
        live = { userWantsConnection && backend.state.value.let { it is VpnState.Connected || it == VpnState.Connecting } },
        desired = { selectedServer()?.id to tunnelAffecting(_settings.value) },
        reapply = { reconnect() },
    )

    /** Every (re)connect goes through here: one at a time, remembering what the tunnel was built from. */
    private suspend fun connectTo(server: Server) =
        applier.connectSnapshot({
            val settings = _settings.value
            (server.id to tunnelAffecting(settings)) to settings
        }) { settings -> startBackend(server, settings) }

    private suspend fun startBackend(server: Server, settings: AppSettings) {
        connectStarted = server to now()
        val auto = settings.extraProxies.any { it.enabled && it.mode == ExtraProxyMode.FAILOVER }
        // Keep private candidates out of the stored settings/reconnect key, even when a subscription changes.
        val startup = if (!auto) settings else settings.copy(extraProxies = settings.extraProxies.map { x ->
            if (x.mode != ExtraProxyMode.FAILOVER) x else x.copy(outbound = null, split = null,
                autoCandidates = if (x.enabled && extraAutoUnsupported(x, settings, isWindows(), backend.extraSocks != null) == null)
                    x.permittedServers(_profiles.value) else emptyList())
        })
        backend.connect(server, startup)
    }

    /** The connect in progress and when it began: its outcome goes into the quality reports. */
    private var connectStarted: Pair<Server, Long>? = null

    private val quality = app.ghostly.core.telemetry.QualityReports(
        scope, platform.appVersion, platform.os, enabled = { _settings.value.qualityReports }, now = ::now,
    )

    /** One measurement for the anonymous quality reports; only servers of a Ghostly subscription count. */
    private fun report(kind: String, server: Server?, ms: Long, method: String? = null, block: String? = null) {
        if (server == null || !_settings.value.qualityReports) return
        quality.record(kind, server.name, server.protocol, ms, _settings.value.core.name, method, block) {
            val ours = profileOf(server.id)?.url?.let { app.ghostly.core.sub.GhostlyDomains.isOurs(it) } == true
            if (ours) platform.networkType().name else null
        }
    }

    private fun isWindows() = platform.isDesktop && platform.os.equals("Windows", ignoreCase = true)
    private fun runningMihomo() = (backend as? app.ghostly.core.mihomo.DualCoreBackend)?.let {
        it.onMihomo && it.current.state.value is VpnState.Connected
    } == true
    private val extraSupervisor by lazy {
        ExtraSocksSupervisor(scope, backend.extraSocks, isWindows(), { _settings.value }, { _profiles.value }, { _pings.value }, ::now, ::runningMihomo)
    }
    val extraProxyStatus: StateFlow<Map<String, ExtraSocksStatus>> get() = extraSupervisor.status

    init {
        // 0.2.1 switched everyone to mihomo; Xray is the default again — move back once, later choices stick.
        if (!_settings.value.coreXrayRestored) {
            updateSettings { it.copy(core = app.ghostly.core.model.CoreType.XRAY, coreXrayRestored = true) }
        }
        // 0.3.28: Ghostly moved to another domain; subscriptions saved with the previous one follow it.
        if (_profiles.value.any { p -> p.url != null && app.ghostly.core.sub.GhostlyDomains.current(p.url) != p.url }) {
            _profiles.update { list -> list.map { p -> p.url?.let { p.copy(url = app.ghostly.core.sub.GhostlyDomains.current(it)) } ?: p } }
            saveProfiles()
        }
        // 0.3.18: Russian apps (banks, Gosuslugi, MAX, marketplaces) go around the VPN for everyone, once.
        if (!_settings.value.ruAppsBypassApplied) updateSettings { it.withRuAppsBypass() }
        (backend as? app.ghostly.core.mihomo.DualCoreBackend)?.profileOf = ::profileOf
        (backend as? app.ghostly.core.mihomo.DualCoreBackend)?.settingsForPing = { _settings.value }
        (backend as? app.ghostly.core.mihomo.DualCoreBackend)?.picksOf = { id -> _mihomoPicks.value[id] ?: emptyMap() }
        app.ghostly.core.vpn.Probe.method = _settings.value.let { it.pingMethodOf(it.core) }
        // A kill switch left engaged by a crash must never keep the internet blocked.
        platform.killSwitch?.takeIf { it.engaged }?.let { ks -> scope.launch(Dispatchers.IO) { ks.release() } }
        // Local proxy credentials: ghostly_xxxxxx + a random password, generated once.
        if (_settings.value.proxyUser.isBlank() || _settings.value.proxyPass.isBlank()) {
            updateSettings { it.copy(proxyUser = it.proxyUser.ifBlank { randomUser() }, proxyPass = it.proxyPass.ifBlank { randomPassword() }) }
        }
        // Extra proxy bindings are durable; their provider credentials only live in the protected profiles.
        syncExtraProxies()
        extraSupervisor.refresh()
        if (_settings.value.extraProxies.isNotEmpty()) store.save(SETTINGS, AppSettings.serializer(), _settings.value)
        scope.launch {
            backend.state.collect { s ->
                if (_settings.value.extraProxies.any { it.mode == ExtraProxyMode.FAILOVER }) extraSupervisor.refresh()
                when (s) {
                    is VpnState.Connected -> {
                        connectStarted?.let { (srv, at) -> report("connect", srv, (now() - at).coerceAtLeast(1)) }
                        connectStarted = null
                        if (userWantsConnection) haptic(app.ghostly.core.vpn.Haptic.SUCCESS, fromUser = false)
                        retryAttempts = 0
                        releaseKillSwitch()
                        startGuard(s)
                        server(s.serverId)?.let { pingServers(listOf(it)) }
                        // Fresh traffic numbers right after connecting (and through the tunnel if direct is blocked).
                        if (_settings.value.autoUpdateSubs) launch(Dispatchers.IO) { kotlinx.coroutines.delay(3_000); refreshAll() }
                    }
                    is VpnState.Failed -> {
                        connectStarted?.let { (srv, _) -> report("connect", srv, 0) }
                        connectStarted = null
                        stopGuard()
                        if (userWantsConnection) {
                            engageKillSwitch()
                            onConnectionFailed(s)
                        }
                    }
                    else -> stopGuard()
                }
            }
        }
        scope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(4_000)
            var askedAt = 0L
            while (true) {
                val s = _settings.value
                if (s.autoCheckUpdates) {
                    // Coming to the screen wakes this loop early; the servers are still asked once per period.
                    val now = Clock.System.now().toEpochMilliseconds()
                    val offer = if (now - askedAt in 0 until UPDATE_CHECK_MS) updater.offer.value else {
                        askedAt = now
                        runCatching { updater.check() }.getOrNull()
                    }
                    // Android may prepare the file, but only a tap may open its installer.
                    if (offer != null && s.autoInstallUpdates && platform.canAutoDownloadUpdate() && updater.mayAutoDownload(offer.version)) {
                        _events.emit(if (platform.canAutoInstall()) tr("Вышла Ghostly {0} — скачиваю и ставлю сама ♡", offer.version)
                            else tr("Вышло обновление"))
                        runCatching { updater.install(offer, auto = true) }
                    }
                }
                kotlinx.coroutines.withTimeoutOrNull(UPDATE_CHECK_MS) { updateWake.receive() }
            }
        }
        scope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(2_500)
            while (true) {
                runCatching { notices.refresh(_profiles.value) }
                kotlinx.coroutines.delay(45_000L)
            }
        }
        scope.launch(Dispatchers.IO) {
            while (true) {
                runCatching { design.refresh() }
                kotlinx.coroutines.delay(30 * 60_000L)
            }
        }
        // Subscriptions refresh themselves: at start, then every 15 min check whether the provider's
        // interval (profile-update-interval) has passed.
        scope.launch(Dispatchers.IO) {
            // A subscription left in the other core's format (switched before it was kept for both) is
            // invisible here: fetch it now, whatever the interval says.
            _profiles.value.filter { it.url != null && it.visibleFor(_settings.value.core) == null }.forEach { refresh(it.id) }
            while (true) {
                if (_settings.value.autoUpdateSubs) refreshStale()
                kotlinx.coroutines.delay(15 * 60_000L)
            }
        }
    }

    // ------------------------------------------------------------------ lookups

    fun allServers(): List<Server> = visibleProfiles().flatMap { it.servers }

    fun server(id: String?): Server? = id?.let { sid -> allServers().firstOrNull { it.id == sid } }

    fun profileOf(serverId: String): Profile? = _profiles.value.firstOrNull { p -> p.servers.any { it.id == serverId } }

    fun selectedServer(): Server? {
        val wanted = _selected.value
        return if (wanted == null) allServers().firstOrNull() else server(wanted)
    }

    // ------------------------------------------------------------------ import

    private val firstImports = app.ghostly.core.sub.FirstImports()

    /**
     * Accepts anything a user might paste or scan: a subscription URL, share links (one or many),
     * base64 blobs, a JSON config, or deep links (ghostly://, happ://add/, incy://, v2rayng://install-sub?url=).
     */
    fun import(raw: String, onDone: (Boolean) -> Unit = {}) {
        // ghostly://cabinet (back from a payment page) and friends lead into the cabinet, not to an import.
        if (raw.trim().startsWith("ghostly://", ignoreCase = true)) {
            app.ghostly.core.account.Cabinet.linkTarget(raw)?.let { (section, subId) ->
                openAccount(section, subId)
                cabinet.onReturn()
                onDone(true)
                return
            }
        }
        scope.launch(Dispatchers.IO) {
            val ok = runCatching { importInternal(raw.trim()) }
                .onFailure { if (it !is CancellationException) _events.emit(tr("Не получилось добавить: {0}", app.ghostly.core.sub.FetchErrors.describe(it))) }
                .getOrDefault(false)
            onDone(ok)
        }
    }

    private suspend fun importInternal(text: String): Boolean {
        if (text.isEmpty()) {
            _events.emit(tr("Буфер обмена пуст"))
            return false
        }
        // happ://crypt…: the address inside is encrypted with keys that only the Happ app holds — it
        // cannot be read here. Say so instead of the vague "not a link".
        if (app.ghostly.core.link.HappLinks.isEncrypted(text)) {
            _events.emit(app.ghostly.core.link.HappLinks.ENCRYPTED_HINT)
            return false
        }
        unwrapDeepLink(text)?.let { return importInternal(it) }

        val isSubscription = text.startsWith("http://", true) || text.startsWith("https://", true)
        if (isSubscription) return firstImports.run(text.lineSequence().first().trim()) { url ->
            _profiles.value.firstOrNull { it.url == url }?.let {
                refresh(it.id)
                return@run true
            }
            val id = newId()
            _refreshing.update { it + id }
            try {
                val parsed = subs.fetch(url, id, backend.appPort, mihomo = _settings.value.core == app.ghostly.core.model.CoreType.MIHOMO, nodeHosts = nodeHosts(_profiles.value))
                val saved = app.ghostly.core.sub.GhostlyDomains.linkToSave(url, parsed.fetchedFrom, parsed.ownAddressFailed)
                val profile = Profile(
                    id = id,
                    name = parsed.title ?: hostOf(saved),
                    url = saved,
                    info = parsed.info,
                    supportUrl = parsed.supportUrl,
                    webPageUrl = parsed.webPageUrl,
                    announce = parsed.announce,
                    renewUrl = parsed.renewUrl,
                    notice = parsed.notice,
                    block = parsed.block,
                    updateIntervalHours = parsed.updateIntervalHours ?: 12,
                    updatedAt = now(),
                    servers = parsed.servers,
                    mihomo = parsed.mihomo,
                )
                _profiles.update { it + profile }
                saveProfiles()
                if (server(_selected.value) == null) select(profile.servers.first().id)
                markOnboarded()
                _events.emit(tr("Подписка «{0}» добавлена · {1}", profile.name, serverCount(profile.servers.size)))
                pingAll(profile.id)
                true
            } finally {
                _refreshing.update { it - id }
            }
        }

        if (app.ghostly.core.mihomo.MihomoYaml.looksLikeClash(text)) {
            val id = newId()
            val parsed = SubscriptionParser.parse(text, emptyMap(), id)
            if (parsed.servers.isEmpty()) {
                _events.emit(tr("В профиле нет серверов"))
                return false
            }
            _profiles.update { it + Profile(id = id, name = parsed.title ?: tr("Профиль Mihomo"), servers = parsed.servers, mihomo = parsed.mihomo, updatedAt = now()) }
            saveProfiles()
            if (server(_selected.value) == null) select(parsed.servers.first().id)
            markOnboarded()
            _events.emit(tr("Профиль Mihomo добавлен · {0}", serverCount(parsed.servers.size)))
            return true
        }

        if (text.startsWith("{") || text.startsWith("[")) {
            val parsed = SubscriptionParser.parse(text, emptyMap(), newId())
            return addManual(parsed.servers)
        }

        val lines = text.lines().map { it.trim() }.filter { LinkParser.looksLikeLink(it) }
        if (lines.isNotEmpty()) {
            val manual = manualProfile()
            val base = manual?.servers?.size ?: 0
            val servers = lines.mapIndexedNotNull { i, l -> LinkParser.parse(l, "${manual?.id ?: MANUAL}:${base + i}:${Random.nextInt(1 shl 20)}") }
            if (servers.isEmpty()) {
                _events.emit(tr("Ссылка не распознана"))
                return false
            }
            return addManual(servers)
        }

        decodeBase64Lenient(text)?.takeIf { d -> d.lines().any { LinkParser.looksLikeLink(it) } }?.let { return importInternal(it) }

        _events.emit(tr("Не похоже на ссылку или подписку"))
        return false
    }

    private fun unwrapDeepLink(text: String): String? {
        val lower = text.lowercase()
        val prefixes = listOf("ghostly://import/", "ghostly://add/", "happ://add/", "incy://add/", "hiddify://import/", "v2raytun://import/")
        prefixes.firstOrNull { lower.startsWith(it) }?.let { return percentDecode(text.substring(it.length)) }
        if (lower.startsWith("ghostly://") || lower.startsWith("v2rayng://install-sub") || lower.startsWith("sing-box://import-remote-profile")) {
            val query = text.substringAfter('?', "")
            return query.split('&').firstOrNull { it.startsWith("url=") }?.let { percentDecode(it.removePrefix("url=")) }
        }
        return null
    }

    private suspend fun addManual(servers: List<Server>): Boolean {
        if (servers.isEmpty()) return false
        val existing = manualProfile()
        if (existing == null) {
            _profiles.update { it + Profile(id = MANUAL, name = tr("Мои серверы"), servers = servers, updatedAt = now()) }
        } else {
            val known = existing.servers.mapNotNull { it.link }.toSet()
            val fresh = servers.filter { it.link == null || it.link !in known }
            _profiles.update { list -> list.map { if (it.id == MANUAL) it.copy(servers = it.servers + fresh) else it } }
        }
        saveProfiles()
        if (server(_selected.value) == null) select(servers.first().id)
        markOnboarded()
        _events.emit(if (servers.size == 1) tr("Сервер «{0}» добавлен", servers.first().name) else tr("Добавлено серверов: {0}", servers.size))
        // One core at a time: say which core the new servers need when the chosen one can't run them.
        val core = _settings.value.core
        val hidden = servers.filter { s ->
            if (core == app.ghostly.core.model.CoreType.XRAY) s.outbound == null && s.config == null
            else s.link != null && s.protocol in app.ghostly.core.link.LinkParser.XRAY_ONLY
        }
        if (hidden.isNotEmpty()) {
            val names = hidden.map { it.protocol.uppercase() }.distinct().joinToString()
            _events.emit(if (core == app.ghostly.core.model.CoreType.XRAY) tr("{0} работает на ядре Prizrak-Core — переключите ядро в настройках", names)
                         else tr("{0} работает на ядре Xray — переключите ядро в настройках", names))
        }
        pingServers(servers)
        return true
    }

    private fun manualProfile() = _profiles.value.firstOrNull { it.id == MANUAL }

    // ------------------------------------------------------------------ profiles

    /** [manual]: the user pressed "Обновить" and waits for an answer, so success is reported too. */
    /** Since when a Ghostly subscription is answered only by a mirror, not by its own domain (per profile). */
    private val ownDomainDownSince = HashMap<String, Long>()

    /**
     * Seamless domain switch for Ghostly's own subscriptions: when the link's domain has been dead
     * for [app.ghostly.core.sub.GhostlyDomains.SWITCH_AFTER_MS] (blocked by RKN, DNS gone) while a
     * mirror answers, the subscription quietly moves to that mirror. Returns the new link, or null.
     */
    private fun domainFailover(profileId: String, url: String, fetchedFrom: String?): String? {
        val d = app.ghostly.core.sub.GhostlyDomains
        // The white-list CDN name answers in a pinch but is never where a subscription lives.
        if (fetchedFrom == null || fetchedFrom == url || !d.isOurs(url) || d.hostOf(fetchedFrom) == d.LTE) {
            ownDomainDownSince.remove(profileId)
            return null
        }
        val first = profileId !in ownDomainDownSince
        val since = ownDomainDownSince.getOrPut(profileId) { now() }
        if (now() - since < d.SWITCH_AFTER_MS) {
            // Check again soon: a blocked domain shouldn't wait for the usual refresh interval.
            if (first) scope.launch { kotlinx.coroutines.delay(d.SWITCH_AFTER_MS + 5_000); refresh(profileId) }
            return null
        }
        ownDomainDownSince.remove(profileId)
        return fetchedFrom
    }

    /**
     * The nodes a subscription can be asked from directly when its domains don't answer: the addresses of the
     * regular servers in [profiles] (white-list ones sit behind someone else's CDN). See [app.ghostly.core.sub.GhostlyDomains.doorsOf].
     */
    private fun nodeHosts(profiles: List<Profile>): List<String> =
        profiles.flatMap { it.servers }.filter { !it.isAuto && it.autoPriority == 0 }.mapNotNull { it.host }.distinct()

    fun refresh(profileId: String, manual: Boolean = false) {
        val profile = _profiles.value.firstOrNull { it.id == profileId } ?: return
        val url = profile.url ?: return
        // Claim before dispatch: an auto refresh and a tap can both arrive before IO starts.
        if (profileId in _refreshing.getAndUpdate { it + profileId }) return
        scope.launch(Dispatchers.IO) {
            try {
                val parsed = subs.fetch(url, profileId, backend.appPort, mihomo = _settings.value.core == app.ghostly.core.model.CoreType.MIHOMO, nodeHosts = nodeHosts(listOf(profile)))
                val movedTo = domainFailover(profileId, url, parsed.fetchedFrom)
                var reconciled = parsed
                var previous = profile
                _profiles.update { list ->
                    list.map {
                        if (it.id != profileId) return@map it
                        previous = it
                        reconciled = parsed.copy(servers = it.reconcileRoutes(parsed.servers, parsed.mihomo != null))
                        it.withFetched(reconciled.servers, parsed.mihomo).copy(
                            url = movedTo ?: it.url,
                            name = parsed.title ?: it.name,
                            info = parsed.info ?: it.info,
                            supportUrl = parsed.supportUrl ?: it.supportUrl,
                            webPageUrl = parsed.webPageUrl ?: it.webPageUrl,
                            // The note follows the provider: gone from the headers means gone here too.
                            announce = parsed.announce,
                            renewUrl = parsed.renewUrl,
                            notice = parsed.notice,
                            block = parsed.block,
                            updateIntervalHours = parsed.updateIntervalHours ?: it.updateIntervalHours,
                            updatedAt = now(),
                        )
                    }
                }
                saveProfiles()
                hiddenRetries.remove(profileId)
                if (_settings.value.core == app.ghostly.core.model.CoreType.MIHOMO && parsed.mihomo == null && parsed.servers.all { it.config != null } && warnedXrayOnly.add(profileId)) {
                    _events.emit(tr("«{0}»: провайдер отдаёт только формат Xray — на ядре Mihomo эта подписка не показывается", profile.name))
                }
                val prior = if ((previous.mihomo != null) == (reconciled.mihomo != null)) previous.servers
                    else previous.stash?.takeIf { (it.mihomo != null) == (reconciled.mihomo != null) }?.servers.orEmpty()
                val updated = reconciled.servers.associateBy { it.id }
                val removed = prior.filter { it.id !in updated }.mapTo(mutableSetOf()) { it.id }
                val changed = prior.filter { updated[it.id] != it || (parsed.mihomo != null && previous.mihomo != parsed.mihomo) }.mapTo(mutableSetOf()) { it.id }
                if (changed.isNotEmpty()) { _pings.update { it - changed }; failedAt.update { it - changed } }
                if (removed.isNotEmpty()) _favorites.update { it - removed }
                if (changed.isNotEmpty() || removed.isNotEmpty()) saveUi()
                val wanted = _selected.value
                if (wanted == null) reconciled.servers.firstOrNull()?.let { select(it.id) }
                else if (wanted in removed && server(wanted) == null) {
                    // Keep the unresolved manual ID as a tombstone; never silently dial the new row at its index.
                    _events.emit(tr("Сервера «{0}» больше нет в подписке — выбери другой", prior.first { it.id == wanted }.name))
                }
                // The provider changed what the running tunnel is built from (an entry address moved, a node
                // was added): apply it now. Otherwise the core keeps the old config until the user reconnects.
                else if (backend.state.value is VpnState.Connected && tunnelChanged(previous, reconciled)) {
                    val t = now()
                    if (t - (appliedAt[profileId] ?: 0L) > 10 * 60_000L) {
                        appliedAt[profileId] = t
                        _events.emit(tr("Провайдер обновил серверы — переподключаюсь на свежие настройки"))
                        applier.request(force = true)
                    }
                }
                if (manual) _events.emit(tr("Подписка «{0}» обновлена · {1}", parsed.title ?: profile.name, serverCount(parsed.servers.size)))
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _events.emit(tr("Не удалось обновить «{0}»: {1}", profile.name, app.ghostly.core.sub.FetchErrors.describe(e)))
                retryHidden(profileId)
            }
        }.invokeOnCompletion {
            // Also release when the scope was cancelled before the coroutine body could start.
            _refreshing.update { it - profileId }
        }
    }

    private val hiddenRetries = mutableMapOf<String, Int>()

    /**
     * A subscription stored only in the other core's format is invisible on this one until a fetch
     * succeeds, and a fetch right after a core switch often fails (the tunnel is restarting). Try again
     * a few times instead of waiting hours for the next scheduled refresh.
     */
    private fun retryHidden(profileId: String) {
        val p = _profiles.value.firstOrNull { it.id == profileId } ?: return
        if (p.visibleFor(_settings.value.core) != null) { hiddenRetries.remove(profileId); return }
        val attempt = (hiddenRetries[profileId] ?: 0) + 1
        if (attempt > 5) return
        hiddenRetries[profileId] = attempt
        scope.launch { kotlinx.coroutines.delay(attempt * 5_000L); refresh(profileId) }
    }

    /** Last time a refreshed subscription was applied to the running tunnel, per profile (no reconnect loops). */
    private val appliedAt = mutableMapOf<String, Long>()

    /** Did the refresh change anything the connected server's tunnel is built from? Labels don't count. */
    private fun tunnelChanged(old: Profile, parsed: app.ghostly.core.sub.ParsedSubscription): Boolean {
        val cur = _selected.value ?: return false
        val before = old.servers.firstOrNull { it.id == cur } ?: return false
        val after = parsed.servers.firstOrNull { it.id == cur } ?: return false
        if (_settings.value.core == app.ghostly.core.model.CoreType.MIHOMO && old.mihomo != parsed.mihomo) return true
        fun JsonObject?.bare() = this?.let { JsonObject(it - "remarks") }
        return before.config.bare() != after.config.bare() || before.outbound != after.outbound ||
            before.host != after.host || before.port != after.port
    }

    private fun serverCount(n: Int): String {
        val m10 = n % 10
        val m100 = n % 100
        val word = when {
            m10 == 1 && m100 != 11 -> tr("сервер")
            m10 in 2..4 && m100 !in 12..14 -> tr("сервера")
            else -> tr("серверов")
        }
        return "$n $word"
    }

    /** Profiles already reported as "Xray format only" on mihomo (once per run, not on every auto-refresh). */
    private val warnedXrayOnly = mutableSetOf<String>()

    fun refreshAll() = _profiles.value.filter { it.url != null }.forEach { refresh(it.id) }

    private fun refreshStale() {
        val t = now()
        _profiles.value.filter { it.url != null && t - it.updatedAt > it.updateIntervalHours.coerceAtLeast(1) * 3_600_000L }
            .forEach { refresh(it.id) }
    }

    fun renameProfile(profileId: String, name: String) {
        _profiles.update { list -> list.map { if (it.id == profileId) it.copy(name = name.trim().ifEmpty { it.name }) else it } }
        saveProfiles()
    }

    fun deleteProfile(profileId: String) {
        _profiles.update { list -> list.filterNot { it.id == profileId } }
        saveProfiles()
        if (server(_selected.value) == null) _selected.value = allServers().firstOrNull()?.id
        saveUi()
    }

    fun deleteServer(serverId: String) {
        _profiles.update { list -> list.map { p -> p.copy(servers = p.servers.filterNot { it.id == serverId }) }.filter { it.servers.isNotEmpty() || it.url != null } }
        saveProfiles()
        if (_selected.value == serverId) select(allServers().firstOrNull()?.id)
    }

    // ------------------------------------------------------------------ selection

    /** Last server picked in each subscription, so switching back to it lands where the user left. */
    private val lastInProfile = mutableMapOf<String, String>()

    /**
     * Make [profileId] the active subscription: its last picked server, else its «Авто», else its
     * first server. Used by the subscription switcher on Home.
     */
    fun switchProfile(profileId: String) {
        val profile = visibleProfiles().firstOrNull { it.id == profileId } ?: return
        if (profile.servers.any { it.id == _selected.value }) return
        val target = lastInProfile[profileId]?.takeIf { id -> profile.servers.any { it.id == id } }
            ?: profile.servers.firstOrNull { it.isAuto }?.id
            ?: profile.servers.firstOrNull()?.id
            ?: return
        select(target)
    }

    fun select(serverId: String?) {
        val previous = _selected.value
        previous?.let { id -> profileOf(id)?.let { lastInProfile[it.id] = id } }
        // A server picked on purpose is trusted again, even if it failed a minute ago.
        if (serverId != null) failedAt.update { it - serverId }
        _selected.value = serverId
        if (serverId != null && _settings.value.core == app.ghostly.core.model.CoreType.MIHOMO) {
            // Picking a server is also a selector choice — remember it, so reconnects keep it.
            val target = server(serverId)
            val profile = target?.let { profileOf(it.id) }
            if (target != null && profile != null) rememberPicks(profile, picksAsChoices(target, profile))
        }
        saveUi()
        if (serverId != null && serverId != previous) {
            if (backend.state.value is VpnState.Connected) scope.launch {
                // mihomo: same profile → just move the selector, no reconnect.
                val target = server(serverId)
                if (target != null && applier.inPlace { backend.switchInPlace(target) }) {
                    applier.markApplied(serverId to tunnelAffecting(_settings.value))
                } else {
                    applier.request()
                }
            } else {
                applier.request()
            }
        }
    }

    // ------------------------------------------------------------------ mihomo selectors

    /** Saved selector choices of a profile (group → member). */
    fun mihomoPicksOf(profileId: String): Map<String, String> = _mihomoPicks.value[profileId] ?: emptyMap()

    /** What connecting to [server] would set the selectors to, as group → member names. */
    private fun picksAsChoices(server: Server, profile: Profile): Map<String, String> {
        val provided = profile.mihomo
        return if (provided != null) {
            if (server.mihomo != null) app.ghostly.core.mihomo.MihomoProfiles.selectPath(provided, server.name).toMap() else emptyMap()
        } else mapOf(app.ghostly.core.mihomo.MihomoConfigBuilder.MAIN_GROUP to server.name)
    }

    private fun rememberPicks(profile: Profile, choices: Map<String, String>) {
        if (choices.isEmpty()) return
        _mihomoPicks.update { all -> all + (profile.id to ((all[profile.id] ?: emptyMap()) + choices)) }
        saveUi()
    }

    /**
     * The user picked [member] in selector [group] (from the list, running core or not). The choice is
     * saved, applied to the running core when there is one, and the selected server follows it.
     */
    fun pickGroup(group: String, member: String, profileId: String? = null) {
        val profile = profileId?.let { id -> visibleProfiles().firstOrNull { it.id == id } } ?: groupOwner(group) ?: return
        if (activeProfile()?.id != profile.id) {
            // A selector of another subscription: that subscription becomes the active one
            // (reconnecting onto it when connected), with this choice kept.
            val s = profile.servers.firstOrNull { it.name == member }
            if (s != null) select(s.id) else switchProfile(profile.id)
            rememberPicks(profile, mapOf(group to member))
            return
        }
        rememberPicks(profile, mapOf(group to member))
        // The row on the Home screen follows the pick when it names a server of the profile.
        profile.servers.firstOrNull { it.name == member }?.let { s ->
            _selected.value = s.id
            saveUi()
        }
        mihomoGroups.select(group, member)
    }

    /** The subscription the core runs: the one holding the selected server, else the first. */
    private fun activeOf(list: List<Profile>, selected: String?): Profile? =
        list.firstOrNull { p -> p.servers.any { it.id == selected } } ?: list.firstOrNull()

    /** The active subscription (see [activeOf]); its selectors are the ones drawn and applied. */
    fun activeProfile(): Profile? = activeOf(visibleProfiles(), _selected.value)

    /** The visible profile a selector belongs to: by its groups for Clash profiles, the link profile otherwise. */
    private fun groupOwner(group: String): Profile? {
        val all = visibleProfiles()
        val selected = _selected.value
        // Same group names ("Авто", "Выбор") can exist in several subscriptions: the active one wins.
        val active = activeOf(all, selected)
        val visible = listOfNotNull(active) + all.filter { it.id != active?.id }
        visible.firstOrNull { p -> p.mihomo?.let { group in app.ghostly.core.mihomo.MihomoProfiles.groups(it).keys } == true }?.let { return it }
        val links = visible.filter { it.mihomo == null && it.servers.any { s -> s.link != null && s.config == null } }
        return links.firstOrNull { p -> p.servers.any { it.id == selected } } ?: links.firstOrNull()
    }

    /**
     * Selector groups drawn before the core runs (and while it starts): the same groups the running
     * core would report, built from the profiles, with saved choices as `now` and TCP pings as delays.
     */
    /** Selectors of every subscription (profile id → groups), so each one shows its own before it is active. */
    val staticMihomoGroupsByProfile: StateFlow<Map<String, List<app.ghostly.core.mihomo.ProxyGroupInfo>>> by lazy {
        kotlinx.coroutines.flow.combine(profiles, _mihomoPicks, _selected, _pings, profileCore) { list, picks, selected, pings, core ->
            if (core != app.ghostly.core.model.CoreType.MIHOMO) emptyMap()
            else {
                // All link profiles share one template owner for this emission.
                val owner by lazy(LazyThreadSafetyMode.NONE) {
                    groupOwner(app.ghostly.core.mihomo.MihomoConfigBuilder.MAIN_GROUP)?.id
                }
                list.associate { p -> p.id to staticGroups(p, picks[p.id] ?: emptyMap(), selected, pings) { owner } }
                    .filterValues { it.isNotEmpty() }
            }
        }.stateIn(scope, kotlinx.coroutines.flow.SharingStarted.Eagerly, emptyMap())
    }

    val staticMihomoGroups: StateFlow<List<app.ghostly.core.mihomo.ProxyGroupInfo>> by lazy {
        kotlinx.coroutines.flow.combine(profiles, _mihomoPicks, _selected, _pings, profileCore) { list, picks, selected, pings, core ->
            // Only the active subscription runs on the core, so only its selectors are shown:
            // two Clash subscriptions must not glue their groups into one list.
            if (core != app.ghostly.core.model.CoreType.MIHOMO) emptyList()
            else activeOf(list, selected)?.let { p ->
                staticGroups(p, picks[p.id] ?: emptyMap(), selected, pings) {
                    groupOwner(app.ghostly.core.mihomo.MihomoConfigBuilder.MAIN_GROUP)?.id
                }
            }.orEmpty()
        }.stateIn(scope, kotlinx.coroutines.flow.SharingStarted.Eagerly, emptyList())
    }

    private fun staticGroups(
        profile: Profile, picks: Map<String, String>, selected: String?, pings: Map<String, Ping>, linkOwner: () -> String?,
    ): List<app.ghostly.core.mihomo.ProxyGroupInfo> {
        val delays = profile.servers.mapNotNull { s -> pings[s.id]?.takeIf(Ping::ok)?.let { s.name to it.ms.toInt() } }.toMap()
        val provided = profile.mihomo
        if (provided != null) {
            val groups = app.ghostly.core.mihomo.MihomoProfiles.groups(provided)
            // Groups the config marks `hidden: true` work under the hood (through the visible groups'
            // selectors) but never show as rows, like mihomo's own clients draw it.
            return groups.filterValues { !it.hidden }.map { (name, g) ->
                val type = g.type
                val members = g.members
                app.ghostly.core.mihomo.ProxyGroupInfo(
                    name = name,
                    type = when (type) {
                        "select" -> "Selector"
                        "url-test" -> "URLTest"
                        "fallback" -> "Fallback"
                        "load-balance" -> "LoadBalance"
                        "relay" -> "Relay"
                        else -> type.replaceFirstChar { it.uppercase() }
                    },
                    now = picks[name] ?: members.firstOrNull().takeIf { type == "select" },
                    members = members,
                    delays = delays.filterKeys { it in members },
                    nestedGroups = members.filter { it in groups.keys }.toSet(),
                )
            }
        }
        // Link profiles: the template's groups. Shown only for the profile the selection is in (they all look alike).
        val links = profile.servers.filter { it.link != null && it.config == null }.sortedBy { it.autoPriority }
        if (links.isEmpty()) return emptyList()
        if (linkOwner() != profile.id) return emptyList()
        val names = links.map { it.name }
        val auto = app.ghostly.core.mihomo.MihomoConfigBuilder.AUTO_GROUP
        val fallback = app.ghostly.core.mihomo.MihomoConfigBuilder.FALLBACK_GROUP
        val now = picks[app.ghostly.core.mihomo.MihomoConfigBuilder.MAIN_GROUP]
            ?: links.firstOrNull { it.id == selected }?.name ?: names.firstOrNull()
        return listOf(
            app.ghostly.core.mihomo.ProxyGroupInfo(app.ghostly.core.mihomo.MihomoConfigBuilder.MAIN_GROUP, "Selector", now, listOf(auto, fallback) + names, delays, setOf(auto, fallback)),
            app.ghostly.core.mihomo.ProxyGroupInfo(auto, if (links.first().autoPriority == links.last().autoPriority) "URLTest" else "Fallback", null, names, delays, emptySet()),
            app.ghostly.core.mihomo.ProxyGroupInfo(fallback, "Fallback", null, names, delays, emptySet()),
        )
    }

    fun toggleFavorite(serverId: String) {
        _favorites.update { if (serverId in it) it - serverId else it + serverId }
        saveUi()
    }

    /**
     * The server to recommend (the «Лучший сейчас» card, failover): among those that answer, regular
     * servers before white lists and public reserves, the lowest ping inside the pool. No protocol or
     * country is favoured: the measured ping is the only thing that ranks servers. One that failed a
     * moment ago is not recommended, whatever its last ping said.
     */
    fun bestServer(exclude: Set<String> = emptySet()): Server? {
        val p = _pings.value
        val boxed = penalised()
        val alive = allServers().filter { !it.isAuto && it.id !in exclude && it.id !in boxed && p[it.id]?.ok == true }
        return alive.minWithOrNull(compareBy({ it.autoPriority }, { p[it.id]!!.ms }))
    }

    // ------------------------------------------------------------------ ping

    fun pingAll(profileId: String? = null) {
        val servers = if (profileId == null) allServers() else _profiles.value.firstOrNull { it.id == profileId }?.servers.orEmpty()
        pingServers(servers)
    }

    fun ping(serverId: String) {
        server(serverId)?.let { pingServers(listOf(it)) }
    }

    private val _groupsPinging = MutableStateFlow<Set<String>>(emptySet())
    /**
     * Selector groups being tested before the core runs, as [groupTestKey]s (the live core reports its
     * own, see [MihomoGroups.testing]).
     */
    val groupsPinging: StateFlow<Set<String>> = _groupsPinging.asStateFlow()

    fun groupTestKey(profileId: String, group: String) = "$profileId\u0000$group"

    /**
     * The ping button of a selector group. With the core running it asks the core to test the group;
     * without it the group's servers (through nested groups too) are pinged like any other server —
     * on Android that briefly loads a ping-only core, so the delays are real ones, not handshakes.
     */
    fun testGroup(group: String, profileId: String? = null) {
        val profile = profileId?.let { id -> visibleProfiles().firstOrNull { it.id == id } } ?: groupOwner(group) ?: return
        // The running core only knows the active subscription's groups.
        if (mihomoGroups.groups.value.isNotEmpty() && activeProfile()?.id == profile.id) {
            mihomoGroups.test(group)
            return
        }
        val key = groupTestKey(profile.id, group)
        if (key in _groupsPinging.value) return
        val defs = profile.mihomo?.let { app.ghostly.core.mihomo.MihomoProfiles.groups(it) }.orEmpty()
        val listed = staticMihomoGroupsByProfile.value[profile.id].orEmpty().associate { it.name to it.members }
        val names = HashSet<String>()
        val seen = HashSet<String>()
        fun walk(g: String) {
            if (!seen.add(g)) return
            (defs[g]?.members ?: listed[g]).orEmpty().forEach { m -> if (m in defs || m in listed) walk(m) else names += m }
        }
        walk(group)
        val job = pingServers(profile.servers.filter { it.name in names }) ?: return
        _groupsPinging.update { it + key }
        job.invokeOnCompletion { _groupsPinging.update { it - key } }
    }

    private fun pingServers(servers: List<Server>): kotlinx.coroutines.Job? {
        val targets = servers.filter { it.canPing && it.id !in _pinging.value }
        if (targets.isEmpty()) return null
        val ids = targets.map { it.id }.toSet()
        _pinging.update { it + ids }
        val settings = _settings.value
        val method = settings.pingMethodOf(settings.core)
        val url = settings.pingUrlOf(settings.core)
        val session = backend.state.value
        val previous = _pings.value
        val profilesAtStart = _profiles.value
        val expected = targets.associateBy { it.id }
        val stamp = pingEpoch.value
        fun publish(id: String, ms: Long?) {
            val current = _settings.value
            if (id !in expected || stamp != pingEpoch.value || (profilesAtStart !== _profiles.value &&
                (server(id) != expected[id] || profilesAtStart.firstOrNull { p -> p.servers.any { it.id == id } }?.mihomo != profileOf(id)?.mihomo))) return
            if (ms == null || backend.state.value != session ||
                current.core != settings.core || current.pingMethodOf(current.core) != method ||
                current.pingUrlOf(current.core) != url) {
                // A concurrent measurement may have already published a fresh result.
                _pings.update { if (it[id] == previous[id]) it - id else it }
            } else {
                pinged(id, ms, method)
            }
        }
        return scope.launch(Dispatchers.IO) {
            try {
                when (method) {
                    PingMethod.TCP, PingMethod.ICMP -> {
                        if (backend.directProbesBypassTunnel) pingDirect(targets, method, ::publish)
                        else targets.forEach { publish(it.id, null) }
                    }
                    else -> kotlinx.coroutines.coroutineScope {
                        val connected = session as? VpnState.Connected
                        val active = targets.firstOrNull { it.id == connected?.serverId && it.id == _selected.value }
                        val independent = targets.filterNot { it == active }
                        if (active != null) launch {
                            val ms = Probe.measure(url) { target -> backend.pingRunning(active, target) }
                            if (ms != null) publish(active.id, ms.takeIf { it > 0 })
                            else Probe.measureServers(listOf(active), url, backend::pingMany) { id, delay ->
                                publish(id, delay?.takeIf { it > 0 })
                            }
                        }
                        if (independent.isNotEmpty()) launch {
                            val canTestDirectly = backend.directProbesBypassTunnel
                            // Auto waits for the observatory. A refresh may replace its profile
                            // under the same ID, or the physical network may change while idle.
                            val previews = independent.filter { it.isAuto }.associateBy { it.id }
                            val network = if (previews.isEmpty()) null else platform.probeNetwork()
                            Probe.measureServers(independent, url, backend::pingMany) { id, ms ->
                                val source = previews[id]
                                val current = source == null || (network == platform.probeNetwork() &&
                                    (profilesAtStart === _profiles.value || server(id) == source))
                                publish(id, ms?.takeIf { current && (it > 0 || canTestDirectly) })
                            }
                        }
                    }
                }
            } finally {
                _pinging.update { it - ids }
                saveUi()
            }
        }
    }

    private val blockChecking = MutableStateFlow<Set<String>>(emptySet())

    /**
     * A final ping result. A server that doesn't answer gets a direct check (outside the tunnel): is
     * its IP blocked, is TLS cut by SNI, or does the TSPU freeze it after ~16 KB — shown instead of «нет».
     * Skipped while connected through the tunnel on platforms where the app's sockets would go into it.
     */
    private fun pinged(id: String, ms: Long, method: PingMethod) {
        val result = Ping(ms, now())
        _pings.update { it + (id to result) }
        _pinging.update { it - id }
        server(id)?.let { s -> report("ping", s, ms, method = method.name) }
        if (ms > 0 || !_settings.value.blockCheck) return
        val target = server(id)?.let { app.ghostly.core.vpn.BlockCheck.target(it) } ?: return
        if (backend.state.value is VpnState.Connected && !backend.directProbesBypassTunnel) return
        var fresh = false
        blockChecking.update { fresh = id !in it; it + id }
        if (!fresh) return
        scope.launch(Dispatchers.IO) {
            try {
                val verdict = platform.blockCheck(target) ?: return@launch
                if (_pings.value[id] != result || server(id)?.let { app.ghostly.core.vpn.BlockCheck.target(it) } != target) return@launch
                report("block", server(id), 0, block = verdict.name)
                _pings.update { m -> if (m[id] == result) m + (id to result.copy(block = verdict)) else m }
            } finally {
                blockChecking.update { it - id }
            }
        }
    }

    private suspend fun pingDirect(targets: List<Server>, method: PingMethod, publish: (String, Long?) -> Unit) {
        val udp = setOf("hysteria", "tuic", "wireguard", "hysteria2")
        val gate = Semaphore(24)
        kotlinx.coroutines.coroutineScope {
            targets.forEach { server ->
                launch {
                    val host = server.host
                    val ms = when {
                        // Auto inherits an arbitrary member's endpoint for display. A direct
                        // handshake to it says nothing about the route the balancer would pick.
                        server.isAuto -> null
                        host == null || host.endsWith(".invalid") -> null
                        method == PingMethod.ICMP -> gate.withPermit { platform.icmpPing(host, 2500) }
                        server.port > 0 && server.protocol !in udp -> gate.withPermit { platform.tcpPing(host, server.port, 2500) }
                        else -> null
                    }
                    publish(server.id, ms)
                }
            }
        }
    }

    // ------------------------------------------------------------------ connection

    fun toggle() {
        scope.launch {
            when (backend.state.value) {
                is VpnState.Connected, VpnState.Connecting -> disconnect()
                else -> connect()
            }
        }
    }

    suspend fun connect() {
        val server = selectedServer()
        if (server == null) {
            _events.emit(if (allServers().isNotEmpty()) tr("Выбери сервер в приложении") else tr("Сначала добавь подписку ♡"))
            return
        }
        if (backend.needsPermission() && !backend.requestPermission()) {
            _events.emit(tr("Без разрешения на VPN подключиться нельзя"))
            return
        }
        userWantsConnection = true
        retryJob?.cancel()
        retryAttempts = 0
        failoverAttempts = 0
        resolvePortConflicts()
        // While our own core runs it is the one holding those ports.
        if (backend.state.value is VpnState.Idle || backend.state.value is VpnState.Failed) dropBusyExtraProxies()
        // «Авто» from the subscription is an Xray balancer that already includes white-list servers:
        // switching away from it would just fight the balancer.
        val target = if (_settings.value.saveWhitelist && !server.isAuto) chooseForNetwork(server) else server
        if (_selected.value != target.id) {
            _selected.value = target.id
            saveUi()
        }
        runCatching { connectTo(target) }
            .onFailure { _events.emit(it.message ?: tr("Не удалось подключиться")) }
    }

    fun toast(message: String) {
        scope.launch { _events.emit(message) }
    }

    private fun engageKillSwitch() {
        val ks = platform.killSwitch ?: return
        if (!_settings.value.killSwitch || ks.engaged) return
        scope.launch(Dispatchers.IO) {
            if (ks.engage()) _events.emit(tr("Kill switch: VPN упал — интернет заблокирован, пока туннель не вернётся. Отключи VPN, чтобы снять блок"))
        }
    }

    private fun releaseKillSwitch() {
        val ks = platform.killSwitch ?: return
        if (ks.engaged) scope.launch(Dispatchers.IO) { ks.release() }
    }

    /**
     * The platform brought the tunnel up on its own, not through [connect]: Android's always-on VPN, start on
     * boot, or the system restarting the VPN service after it killed the app. The user still wants it, so it
     * follows server changes like any other: without this the guard moved the selection (white lists on LTE)
     * while the tunnel stayed on the old server, and the widget showed one server and the app another.
     */
    fun adoptTunnel(serverId: String) {
        userWantsConnection = true
        applier.markApplied(serverId to tunnelAffecting(_settings.value))
        // A selection that moved while the tunnel was starting is applied now.
        if (_selected.value != serverId) applier.request()
    }

    /** «Переподключить» from the notification: the same server again, or a plain connect when it's down. */
    suspend fun restart() {
        if (backend.state.value is VpnState.Connected) {
            userWantsConnection = true
            reconnect()
        } else {
            connect()
        }
    }

    /** The favourite after the current server (see [app.ghostly.core.vpn.QuickSwitch]), null if none. */
    fun nextFavorite(): Server? =
        server(app.ghostly.core.vpn.QuickSwitch.next(allServers().map { it.id }, _favorites.value, _selected.value))

    suspend fun disconnect() {
        userWantsConnection = false
        stopGuard()
        retryJob?.cancel()
        platform.killSwitch?.takeIf { it.engaged }?.release()
        backend.disconnect()
    }

    /** If another app holds our local proxy ports, move ours to free ones instead of failing. */
    private suspend fun resolvePortConflicts() {
        val s = _settings.value
        if (!platform.isDesktop && !s.localProxy) return
        val listen = if (s.allowLan) "0.0.0.0" else "127.0.0.1"
        fun pick(port: Int, avoid: Int): Int {
            if (platform.isPortFree(port, listen)) return port
            var p = port + 10
            while (p < 65000 && (p == avoid || !platform.isPortFree(p, listen))) p += 10
            return p
        }
        val socks = pick(s.socksPort, -1)
        val http = pick(s.httpPort, socks)
        if (socks != s.socksPort || http != s.httpPort) {
            updateSettings { it.copy(socksPort = socks, httpPort = http) }
            _events.emit(tr("Порты {0}/{1} заняты другой программой — Ghostly перешёл на {2}/{3}", s.socksPort, s.httpPort, socks, http))
        }
    }

    /** An additional proxy whose port another program holds would stop the whole core: it sits this connect out. */
    private suspend fun dropBusyExtraProxies() {
        val s = _settings.value
        val listen = if (s.allowLan) "0.0.0.0" else "127.0.0.1"
        val busy = s.extraProxies.filter { it.ready && !platform.isPortFree(it.port, listen) }
        if (busy.isEmpty()) return
        updateSettings { st -> st.copy(extraProxies = st.extraProxies.map { x -> if (busy.any { it.id == x.id }) x.copy(enabled = false) else x }) }
        _events.emit(tr("Порт {0} занят другой программой — дополнительный прокси на нём выключен", busy.joinToString { it.port.toString() }))
    }

    private suspend fun reconnect() {
        val server = selectedServer() ?: return
        runCatching { connectTo(server) }
            .onFailure { _events.emit(it.message ?: tr("Не удалось переподключиться")) }
    }

    /** A local core/TUN startup error is not evidence that the remote server is down. */
    private suspend fun onConnectionFailed(failure: VpnState.Failed) {
        val retry = app.ghostly.core.vpn.ConnectRetry
        retryJob?.cancel()
        if (retry.shouldRetry(retryAttempts, failure.retryable)) {
            val attempt = ++retryAttempts
            if (attempt == 1) _events.emit(tr("Не подключилось — пробую ещё раз"))
            retryJob = scope.launch {
                kotlinx.coroutines.delay(retry.delayMs(attempt))
                // A later failure (or a new connect) owns its own retry.
                if (userWantsConnection && backend.state.value == failure) reconnect()
            }
            return
        }
        haptic(app.ghostly.core.vpn.Haptic.ERROR, fromUser = false)
        _events.emit(failure.message)
    }

    // ------------------------------------------------------------------ connection guard

    private suspend fun routeHealth(settings: AppSettings, server: Server): Long {
        val ms = try {
            Probe.measure(settings.pingUrlOf(settings.core), backend::healthCheck) ?: Probe.UNAVAILABLE
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            -1L
        }
        if (ms != Probe.UNAVAILABLE) report("health", server, ms)
        return ms
    }

    /** A local listener can be up even when the route is down. Never promote an untested reserve. */
    private suspend fun recoverStartup(session: VpnState.Connected, cur: Server, net: NetType, s: AppSettings): Boolean {
        if (noneAnsweredAt != 0L && now() - noneAnsweredAt < NONE_ANSWERED_BACKOFF_MS) return false
        val mode = if (canProbeNet()) probeNet() ?: return false else null
        if (mode == NetMode.OFFLINE) return false
        val pool = allServers().filter {
            !it.isAuto && it.id != cur.id && (mode != NetMode.WHITELIST || it.isWhitelist)
        }
        if (pool.isEmpty()) return false
        fun current() = userWantsConnection && backend.state.value == session &&
            selectedServer() == cur && platform.networkType() == net && _settings.value == s
        val next = RouteRecovery.confirm(
            budgetMs = FAST_GUARD_DELAY_MS,
            current = ::current,
            recheck = { routeHealth(s, cur) },
            reserve = { pickReplacement(cur, pool, firstBatchOnly = true).server },
        )
        if (next != null && current() && server(next.id) == next) {
            failoverAttempts++
            markFailed(cur.id)
            select(next.id)
            _events.emit(tr("«{0}» не отвечает — пробую «{1}»", cur.name, next.name))
        }
        return true
    }

    /** Rebind the existing selection, not another server. The new session will cancel the old guard. */
    private suspend fun rebindRoute(server: Server, settings: AppSettings, current: () -> Boolean): Boolean {
        val guard = currentCoroutineContext()
        // The guard waits for the decision, but Connecting must not cancel an admitted start.
        return scope.async {
            applier.inPlace {
                if (!guard.isActive || !current()) return@inPlace false
                try {
                    startBackend(server, settings)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _events.emit(e.message ?: tr("Не удалось переподключиться"))
                }
                true
            }
        }.await()
    }

    private var guardJob: kotlinx.coroutines.Job? = null

    private fun stopGuard() {
        guardJob?.cancel()
        guardJob = null
    }

    /**
     * While connected: check that traffic really passes through the tunnel (not just "connected").
     * When it stops, the network itself is asked first ([probeNet]: Yandex / VK against Google /
     * Cloudflare, straight past the tunnel) instead of guessing from pings to our own servers:
     * - only Russian sites answer → the white lists came on → a white-list (LTE) server at once;
     * - foreign sites answer → the internet is fine, the server is the problem → another regular one
     *   after two failures (a single hiccup is noise);
     * - nothing answers → no internet at all: say so once and switch nothing.
     * On a white-list server the guard goes back to a regular one only after the network has been
     * open several checks in a row (three on mobile data, where white lists live) and our regular
     * servers answer — a single good probe used to bounce people off LTE onto a dead route.
     * Where the network can't be probed (TUN on the desktop, iOS) the old ping rules stay.
     */
    private fun startGuard(session: VpnState.Connected) {
        stopGuard()
        guardJob = scope.launch(Dispatchers.IO) {
            var first = true
            var fails = 0
            var regularBack = 0
            var offlineSaid = false
            val handover = HandoverRecovery()
            // First check almost immediately: the tunnel needs a moment, but 12 s of silence made the
            // guard notice a blocked network much later than it had to.
            kotlinx.coroutines.delay(FIRST_GUARD_DELAY_MS)
            while (true) {
                var delayMs = GUARD_DELAY_MS
                val s = _settings.value
                val cur = selectedServer()
                // Connected means the local inbound is ready, not that the route passes traffic.
                val startup = first && s.autoFailover && RouteRecovery.eligible(backend.state.value, cur, failoverAttempts)
                first = false
                if ((s.smartGuard || startup) && cur != null) {
                    // A mihomo selector can change in place without replacing the session's serverId.
                    val link = if (s.smartGuard && s.autoReconnect && cur.id == session.serverId) platform.handoverLink() else null
                    val net = link?.network?.type ?: platform.networkType()
                    val netChanged = lastNet != null && net != lastNet
                    lastNet = net
                    if (netChanged) {
                        fails = 0
                        regularBack = 0
                        offlineSaid = false
                    }
                    val ms = routeHealth(s, cur)
                    // Never bind a traffic result to a path or selection that replaced it during the probe.
                    fun current() = userWantsConnection && backend.state.value == session && session.serverId == cur.id &&
                        selectedServer() == cur && _settings.value == s &&
                        (link == null || platform.handoverLink() == link)
                    if (link != null && !current()) {
                        handover.invalidateSample()
                        kotlinx.coroutines.delay(FAST_GUARD_DELAY_MS)
                        continue
                    }
                    if (ms > 0) failoverAttempts = 0
                    val move = handover.observe(link, ms)
                    // Do not defer the existing first-failure switch to an available LTE pool.
                    val checkPool = move == HandoverRecovery.Action.RETRY && !cur.isAuto && !cur.isWhitelist &&
                        s.saveWhitelist && canProbeNet() && hasWhitelistServers()
                    if (move != HandoverRecovery.Action.NORMAL && !checkPool) {
                        fails = 0
                        regularBack = 0
                        if (move == HandoverRecovery.Action.REBIND && !rebindRoute(cur, s, ::current)) {
                            handover.rebindSkipped()
                        }
                        kotlinx.coroutines.delay(FAST_GUARD_DELAY_MS)
                        continue
                    }
                    if (startup && RouteRecovery.failed(ms) && recoverStartup(session, cur, net, s)) {
                        kotlinx.coroutines.delay(FAST_GUARD_DELAY_MS)
                        continue
                    }
                    if (!s.smartGuard || ms == Probe.UNAVAILABLE) {
                        fails = 0
                        kotlinx.coroutines.delay(delayMs)
                        continue
                    }
                    if (ms > 0) {
                        fails = 0
                        offlineSaid = false
                    } else if (!cur.isAuto) {
                        fails++
                    }
                    if (canProbeNet() && !cur.isAuto) {
                        val wl = s.saveWhitelist && hasWhitelistServers()
                        if (fails > 0) {
                            when (probeNet()) {
                                null -> {
                                    fails = 0
                                    regularBack = 0
                                    delayMs = FAST_GUARD_DELAY_MS
                                }
                                NetMode.OFFLINE -> {
                                    // Switching servers can't help when even Yandex is silent.
                                    if (!offlineSaid) _events.emit(tr("Нет соединения даже без VPN — проверьте, что интернет оплачен и мобильные данные включены"))
                                    offlineSaid = true
                                    fails = 0
                                    delayMs = FAST_GUARD_DELAY_MS
                                }
                                NetMode.WHITELIST -> {
                                    if (wl && !cur.isWhitelist) {
                                        fails = 0
                                        regularBack = 0
                                        preferredWhitelist(whitelistServers())?.let { next ->
                                            _events.emit(tr("Похоже, включились белые списки — перешла на «{0}»", next.name))
                                            select(next.id)
                                        }
                                        kotlinx.coroutines.delay(FAST_GUARD_DELAY_MS)
                                        continue
                                    }
                                    if (fails >= 2) {
                                        fails = 0
                                        guardFailover(cur, NetMode.WHITELIST)
                                        kotlinx.coroutines.delay(15_000)
                                        continue
                                    }
                                    delayMs = FAST_GUARD_DELAY_MS
                                }
                                NetMode.OPEN -> {
                                    if (fails >= 2) {
                                        fails = 0
                                        guardFailover(cur, NetMode.OPEN)
                                        kotlinx.coroutines.delay(15_000)
                                        continue
                                    }
                                    delayMs = FAST_GUARD_DELAY_MS
                                }
                            }
                        } else if (wl) {
                            when {
                                // On a regular server over mobile data (white lists may come on any moment)
                                // or right after a network change: look before the tunnel dies.
                                !cur.isWhitelist && (netChanged || net == NetType.CELLULAR) -> {
                                    if (probeNet() == NetMode.WHITELIST) {
                                        preferredWhitelist(whitelistServers())?.let { next ->
                                            _events.emit(tr("Похоже, включились белые списки — перешла на «{0}»", next.name))
                                            select(next.id)
                                        }
                                    }
                                    regularBack = 0
                                    if (net == NetType.CELLULAR) delayMs = FAST_GUARD_DELAY_MS
                                }
                                cur.isWhitelist -> {
                                    val open = probeNet() == NetMode.OPEN && regularReachable()
                                    regularBack = if (open) regularBack + 1 else 0
                                    if (regularBack >= if (net == NetType.CELLULAR) 3 else 2) {
                                        regularBack = 0
                                        preferredRegular(regularServers())?.let { next ->
                                            _events.emit(tr("Белые списки выключились — вернулась на «{0}»", next.name))
                                            select(next.id)
                                        }
                                    }
                                    if (regularBack > 0) delayMs = FAST_GUARD_DELAY_MS
                                }
                                else -> regularBack = 0
                            }
                        }
                        kotlinx.coroutines.delay(delayMs)
                        continue
                    }
                    // A single ambiguous timeout isn't enough to switch, even on mobile.
                    val fastFail = net == NetType.CELLULAR && !cur.isWhitelist && !cur.isAuto
                    if (fails >= 2) {
                        fails = 0
                        guardFailover(cur)
                        kotlinx.coroutines.delay(if (fastFail) FAST_GUARD_DELAY_MS else 15_000)
                        continue
                    }
                    if (!cur.isAuto && s.saveWhitelist && backend.directProbesBypassTunnel && hasWhitelistServers()) {
                        when {
                            // Switched Wi-Fi -> mobile while on a regular server: re-check right away.
                            netChanged && net == NetType.CELLULAR && !cur.isWhitelist && !regularStable() -> {
                                preferredWhitelist(whitelistServers())?.let { next ->
                                    _events.emit(tr("Мобильный интернет — перешла на белые списки «{0}»", next.name))
                                    select(next.id)
                                }
                                regularBack = 0
                            }
                            cur.isWhitelist -> {
                                // Wi-Fi: back as soon as regular servers answer. Mobile: only when they are
                                // stable three checks in a row — a flaky regular route is worse.
                                val ok = if (net == NetType.CELLULAR) regularStable() else regularReachable()
                                regularBack = if (ok) regularBack + 1 else 0
                                val need = if (net == NetType.CELLULAR) 3 else 2
                                if (regularBack >= need) {
                                    regularBack = 0
                                    preferredRegular(regularServers())?.let { next ->
                                        _events.emit(tr("Обычный интернет стабилен — перешла на «{0}», чтобы не тратить трафик белых списков", next.name))
                                        select(next.id)
                                    }
                                }
                            }
                            else -> regularBack = 0
                        }
                        // Mobile on a regular server (white lists may come on any moment) or halfway
                        // back to regular: look more often, a late switch is the whole complaint.
                        if ((net == NetType.CELLULAR && !cur.isWhitelist) || regularBack > 0) delayMs = FAST_GUARD_DELAY_MS
                    } else {
                        regularBack = 0
                    }
                }
                kotlinx.coroutines.delay(delayMs)
            }
        }
    }

    private var lastNet: NetType? = null

    /** Is the network probe possible here: direct sockets that don't end up in our own tunnel. */
    private fun canProbeNet() = platform.canProbeNet && backend.directProbesBypassTunnel

    private val netProbeCache = NetProbeCache(
        scope = scope,
        current = { if (canProbeNet()) platform.probeNetwork() else null },
        now = { now() },
        measure = { NetProbe.run { host, timeout -> platform.tlsProbe(host, timeout) } },
        publish = { verdict -> _network.value = verdict?.let { NetStatus(it.network.type, it.mode) } },
    )

    private suspend fun probeNet(): NetMode? = netProbeCache.get()

    /** The network under the tunnel and what it lets through, for the home screen; null = not known here. */
    data class NetStatus(val type: NetType, val mode: NetMode)

    private val _network = MutableStateFlow<NetStatus?>(null)
    val network: StateFlow<NetStatus?> = _network.asStateFlow()

    /** Fresh [network] (the home screen asks while it is shown). */
    suspend fun refreshNetwork() {
        probeNet()
    }

    private fun whitelistServers() = allServers().filter { !it.isAuto && it.isWhitelist }
    private fun regularServers() = allServers().filter { !it.isAuto && it.autoPriority == 0 }
    private fun hasWhitelistServers() = whitelistServers().isNotEmpty()

    /** The regular server to move to: the lowest ping among those that answer. */
    private fun preferredRegular(list: List<Server>): Server? = bestOf(list)

    /** The white-list server to move to: the lowest ping among those that answer. */
    private fun preferredWhitelist(list: List<Server>): Server? = bestOf(list)

    /**
     * Pick the pool for the current network before connecting (rules from real-life testing):
     * Wi-Fi/cable -> regular servers, lowest ping. Mobile data -> white lists, unless regular servers
     * answer every probe with an even ping.
     */
    private suspend fun chooseForNetwork(server: Server): Server {
        if (!hasWhitelistServers() || !backend.directProbesBypassTunnel) return server
        if (canProbeNet()) {
            val net = platform.networkType()
            return when (probeNet()) {
                null -> server
                NetMode.WHITELIST -> if (server.isWhitelist) server else preferredWhitelist(whitelistServers())?.also {
                    _events.emit(tr("Включены белые списки — подключаюсь через «{0}»", it.name))
                } ?: server
                // Open network: Wi-Fi/cable goes regular at once; mobile data keeps a chosen LTE server
                // (the guard moves it once the network has stayed open for a while).
                NetMode.OPEN -> if (server.isWhitelist && net != NetType.CELLULAR && regularReachable()) {
                    preferredRegular(regularServers())?.also {
                        _events.emit(tr("Белых списков нет — подключаюсь через «{0}»", it.name))
                    } ?: server
                } else server
                NetMode.OFFLINE -> server.also {
                    _events.emit(tr("Нет соединения даже без VPN — проверьте, что интернет оплачен и мобильные данные включены"))
                }
            }
        }
        return when (platform.networkType()) {
            NetType.CELLULAR -> when {
                server.isWhitelist -> server
                regularStable() -> server
                else -> preferredWhitelist(whitelistServers())?.also {
                    _events.emit(tr("Мобильный интернет: белые списки сейчас надёжнее — подключаюсь через «{0}»", it.name))
                } ?: server
            }
            NetType.WIFI, NetType.ETHERNET -> when {
                !server.isWhitelist -> server
                regularReachable() -> preferredRegular(regularServers())?.also {
                    _events.emit(tr("Wi-Fi: обычные серверы доступны — подключаюсь через «{0}»", it.name))
                } ?: server
                else -> server
            }
            NetType.UNKNOWN -> server
        }
    }

    /**
     * Regular route is usable, not just alive: 3 rounds x up to 3 servers, every probe must answer and
     * the slowest reply may not exceed 3x the fastest (throttled mobile networks show huge jitter).
     */
    private suspend fun regularStable(): Boolean {
        val regular = regularServers().filter { it.protocol != "hysteria" && it.host != null && it.port > 0 }
            .distinctBy { it.host to it.port }.take(3)
        if (regular.isEmpty()) return false
        val samples = mutableListOf<Long>()
        for (round in 0 until 3) {
            for (r in regular) {
                val ms = platform.tcpPing(r.host!!, r.port, 2000)
                if (ms <= 0) return false
                samples += ms
            }
            if (round < 2) kotlinx.coroutines.delay(700)
        }
        val min = samples.minOrNull() ?: return false
        val max = samples.maxOrNull() ?: return false
        return max <= maxOf(min * 3, min + 150)
    }

    /** Direct TCP to a few regular servers: does the network let normal VPN traffic through? */
    private suspend fun regularReachable(): Boolean {
        val regular = regularServers().filter { it.protocol != "hysteria" && it.host != null && it.port > 0 }
            .distinctBy { it.host to it.port }.take(3)
        if (regular.isEmpty()) return false
        return regular.any { platform.tcpPing(it.host!!, it.port, 2500) > 0 }
    }

    /** The lowest ping among those that answer; servers that failed a moment ago only when nothing else is left. */
    private fun bestOf(list: List<Server>): Server? {
        val p = _pings.value
        val boxed = penalised()
        val usable = list.filter { it.id !in boxed }.ifEmpty { list }
        return usable.filter { p[it.id]?.ok == true }.minByOrNull { p[it.id]!!.ms } ?: usable.firstOrNull()
    }

    private fun markFailed(id: String) {
        val at = now()
        failedAt.update { app.ghostly.core.vpn.Failover.active(it, at) + (id to at) }
    }

    private fun penalised(): Set<String> = app.ghostly.core.vpn.Failover.active(failedAt.value, now()).keys

    /** A failover pick: [server] passes traffic right now; [measured] = false when no candidate could be measured at all. */
    private data class Pick(val server: Server?, val measured: Boolean)

    /**
     * The server to move to from [cur] inside [pool]: candidates in [app.ghostly.core.vpn.Failover.rank] order,
     * measured now through the core a few at a time (other countries and addresses first, so a blocked
     * address isn't walked entry by entry); the fastest that answers in the first batch where anything
     * does. These probes are for failover, independent of the measurement selected for the list.
     */
    private suspend fun pickReplacement(cur: Server, pool: List<Server>, firstBatchOnly: Boolean = false): Pick {
        val batches = app.ghostly.core.vpn.Failover.batches(pool, cur, _pings.value, failedAt.value, now())
        if (batches.isEmpty()) return Pick(null, measured = false)
        val url = _settings.value.let { it.pingUrlOf(it.core) }
        var measured = false
        for (batch in batches) {
            val got = MutableStateFlow<Map<String, Long>>(emptyMap())
            // Not a child: a probe blocked in a socket can't be cut short, and waiting for it is what the
            // grace below avoids.
            val job = scope.launch(Dispatchers.IO) {
                runCatching {
                    backend.pingMany(batch, url) { id, ms ->
                        if (ms != Probe.UNAVAILABLE) got.update { m -> m + (id to ms) }
                    }
                }
            }
            // Dead candidates take the whole timeout to fail: once one works, the rest get a short grace.
            val until = now() + FAILOVER_BATCH_MS
            var graceUntil = Long.MAX_VALUE
            try {
                while (job.isActive && now() < minOf(until, graceUntil)) {
                    if (graceUntil == Long.MAX_VALUE && got.value.values.any { it > 0 }) graceUntil = now() + FAILOVER_GRACE_MS
                    kotlinx.coroutines.delay(100)
                }
            } finally {
                job.cancel()
            }
            val results = got.value
            if (results.isNotEmpty()) measured = true
            val ok = results.filterValues { it > 0 }
            batch.filter { it.id in ok }.minByOrNull { ok.getValue(it.id) }?.let { return Pick(it, measured = true) }
            if (firstBatchOnly) break
        }
        return Pick(null, measured)
    }

    /**
     * The current server stopped passing traffic: move to one that works now. [mode] — what [probeNet] saw;
     * null where the network can't be probed (old ping rules). When the candidates are measured and none of
     * them answers, the tunnel stays where it is (the guard keeps checking) instead of hopping onto a dead
     * route; only when they can't be measured at all the old choice by the last pings is used.
     */
    private suspend fun guardFailover(cur: Server, mode: NetMode? = null) {
        val others = allServers().filter { !it.isAuto && it.id != cur.id }
        if (others.isEmpty()) return
        markFailed(cur.id)
        // Nothing answered a moment ago: give the outage a minute before measuring everyone again.
        if (now() - noneAnsweredAt < NONE_ANSWERED_BACKOFF_MS) return
        // White-list mode: regular servers can't be reached directly, only white-listed routes work.
        // An open network whose ISP blocks our regular addresses also needs the CDN route.
        val whitelistMode = others.any { it.isWhitelist } && backend.directProbesBypassTunnel && when (mode) {
            NetMode.WHITELIST -> true
            NetMode.OPEN -> !regularReachable()
            else -> platform.networkType() == NetType.CELLULAR || !regularReachable()
        }
        val pick = pickReplacement(cur, others)
        var next = pick.server
        if (next == null) {
            val owned = others.filter { !it.isPublicReserve && it.name != cur.name }
            // LTE probes can fail on white lists even when the tunnel passes user traffic.
            if (whitelistMode) next = app.ghostly.core.vpn.Failover.rank(
                owned.filter { it.isWhitelist }, cur, _pings.value, failedAt.value, now(),
            ).firstOrNull()
            if (next == null && !pick.measured) next =
                preferredRegular(owned.filter { !it.isWhitelist }) ?: preferredWhitelist(owned.filter { it.isWhitelist })
        }
        if (next == null) {
            noneAnsweredAt = now()
            if (now() - noneAnsweredSaidAt > NONE_ANSWERED_REPEAT_MS) {
                noneAnsweredSaidAt = now()
                _events.emit(tr("Сейчас не отвечает ни один сервер — остаюсь на «{0}» и проверю снова", cur.name))
            }
            return
        }
        noneAnsweredAt = 0L
        _events.emit(
            when {
                next.isWhitelist && whitelistMode && mode != NetMode.OPEN -> tr("Похоже, включились белые списки — перешла на «{0}»", next.name)
                next.isWhitelist -> tr("Обычные серверы не отвечают в этой сети — перешла на «{0}»", next.name)
                else -> tr("«{0}» перестал пропускать трафик — перешла на «{1}»", cur.name, next.name)
            },
        )
        select(next.id)
    }

    // ------------------------------------------------------------------ settings

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        val before = _settings.value
        val after = transform(before)
        if (after == before) return
        if (before.qualityReports != after.qualityReports) quality.setEnabled(after.qualityReports)
        _settings.value = after
        if (before.core != after.core || before.pingMethodOf(before.core) != after.pingMethodOf(after.core) ||
            before.pingUrlOf(before.core) != after.pingUrlOf(after.core)) {
            pingEpoch.update { it + 1 }
            _pings.value = emptyMap()
            saveUi()
        }
        if ((before.extraProxies.any { it.mode == ExtraProxyMode.FAILOVER } || after.extraProxies.any { it.mode == ExtraProxyMode.FAILOVER }) &&
            (before.extraProxies != after.extraProxies || before.allowLan != after.allowLan || before.core != after.core ||
                before.pingUrlOf(before.core) != after.pingUrlOf(after.core))) extraSupervisor.refresh()
        app.ghostly.core.vpn.Probe.method = after.pingMethodOf(after.core)
        store.save(SETTINGS, AppSettings.serializer(), after)
        if (before.startOnBoot != after.startOnBoot) runCatching { platform.setStartOnBoot(after.startOnBoot) }
        // Providers send another format to mihomo (Clash YAML with groups): fetch subscriptions again.
        if (before.core != after.core) {
            // The other core's format is kept with each subscription: use it right away, then refetch.
            _profiles.update { list -> list.map { it.forCore(after.core) } }
            saveProfiles()
            if (server(_selected.value) == null) {
                _selected.value = visibleProfiles().firstOrNull()?.servers?.let { s -> s.firstOrNull { it.isAuto } ?: s.firstOrNull() }?.id
                saveUi()
            }
            refreshAll()
        }
        // Also while a reconnect is still running: the applier lands on whatever was picked last.
        if (tunnelAffecting(before) != tunnelAffecting(after)) applier.request(quietMs = SETTINGS_SETTLE_MS)
    }

    /** Settings that only change the look don't require a reconnect. */
    private fun tunnelAffecting(s: AppSettings) = s.tunnelSettings()

    private var lastHover = 0L

    /** Hover note, at most one per 55 ms like on the site (sliding over a list stays a soft ripple). */
    /** A page changes: the soft whoosh under the transition (respects the sound setting). */
    fun whoosh() {
        val s = _settings.value
        // The tab may also change by itself (a tab disappearing): treated as a background event.
        if (feedback(fromUser = false).sound) platform.playWhoosh(s.soundVolume * 0.35f)
    }

    fun hoverSound() {
        val s = _settings.value
        if (!s.sounds) return
        val t = now()
        if (t - lastHover < 55) return
        lastHover = t
        if (feedback(fromUser = true).sound) platform.playHover(s.soundVolume)
    }

    private fun feedback(fromUser: Boolean): app.ghostly.core.vpn.Feedback {
        val s = _settings.value
        if (!s.haptics && !s.sounds) return app.ghostly.core.vpn.Feedback.NONE
        val env = runCatching { platform.feedbackEnv() }.getOrNull()
        return app.ghostly.core.vpn.FeedbackPolicy.decide(fromUser, s.haptics, s.sounds, env)
    }

    /**
     * Vibration + UI sound of [kind]. [fromUser] = false for anything that is not a tap in the open app
     * (connected after a failover, a failure, a payment confirmed): those stay silent while the phone is
     * locked, the screen is off or the app is not on screen, and follow the ringer / «Не беспокоить».
     */
    fun haptic(kind: app.ghostly.core.vpn.Haptic = app.ghostly.core.vpn.Haptic.CLICK, fromUser: Boolean = true) {
        val s = _settings.value
        val f = feedback(fromUser)
        if (f.vibrate) platform.haptic(kind, s.hapticStrength)
        if (f.sound) {
            if (kind == app.ghostly.core.vpn.Haptic.TICK) platform.playSound(app.ghostly.core.vpn.Haptic.CLICK, s.soundVolume * 0.6f)
            else platform.playSound(kind, s.soundVolume)
        }
    }

    fun markOnboarded() {
        if (_onboarded.value) return
        _onboarded.value = true
        saveUi()
    }

    // ------------------------------------------------------------------ export

    private fun protectedServer(serverId: String): Boolean =
        profileOf(serverId)?.url?.let { app.ghostly.core.sub.GhostlyDomains.isOurs(it) } == true

    fun shareLink(serverId: String): String? = if (protectedServer(serverId)) null else server(serverId)?.let { s -> s.link ?: s.config?.let { JsonPretty.encodeToString(JsonObject.serializer(), it) } }

    fun exportConfig(serverId: String): String? = if (protectedServer(serverId)) null else server(serverId)?.let {
        JsonPretty.encodeToString(JsonObject.serializer(), app.ghostly.core.xray.XrayConfigBuilder.build(it, _settings.value, app.ghostly.core.xray.Ingress.Proxy(app.ghostly.core.xray.XrayConfigBuilder.localProxy(_settings.value), 0)))
    }

    // ------------------------------------------------------------------ persistence

    private fun saveProfiles() {
        // Do not wait on disk I/O or for the next guard tick to revoke a removed/rotated candidate.
        if (_settings.value.extraProxies.any { it.mode == ExtraProxyMode.FAILOVER }) extraSupervisor.refresh()
        profileStore.save(_profiles.value)
        syncExtraProxies()
    }

    private fun saveUi() = store.save(
        STATE, UiState.serializer(),
        UiState(_selected.value, _favorites.value, _pings.value, _onboarded.value, dismissedUpdate, _mihomoPicks.value, updateTry, pingCacheVersion = PING_CACHE_VERSION),
    )

    private fun randomUser(): String = "ghostly_" + secureToken("abcdefghijkmnpqrstuvwxyz23456789", 6)

    private fun randomPassword(): String = secureToken("ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789", 20)

    /** Random string from a cryptographically secure source (Uuid.random uses the platform CSPRNG). */
    @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
    private fun secureToken(alphabet: String, length: Int): String {
        val bytes = (0 until (length + 15) / 16 + 1).flatMap { kotlin.uuid.Uuid.random().toByteArray().asList() }
        return (0 until length).joinToString("") { alphabet[(bytes[it].toInt() and 0xFF) % alphabet.length].toString() }
    }

    fun regenerateProxyCredentials() = updateSettings { it.copy(proxyUser = randomUser(), proxyPass = randomPassword()) }

    // ------------------------------------------------------------------ additional proxies

    /** Servers an additional proxy can be bound to: real ones the Xray core can dial («Авто» is a balancer). */
    fun extraProxyServers(): List<Server> = _profiles.value.flatMap { it.servers }
        .filter { app.ghostly.core.xray.XrayConfigBuilder.proxyOutbound(it) != null }

    /** The server an additional proxy is bound to, if its subscription still has it. */
    fun extraProxyServer(x: app.ghostly.core.model.ExtraProxy): Server? =
        _profiles.value.firstOrNull { it.id == x.profileId }?.servers?.firstOrNull { it.name == x.serverName }

    fun extraProxyFailoverUnavailable(x: ExtraProxy): ExtraSocksReason? {
        extraAutoUnsupported(x, _settings.value, isWindows(), backend.extraSocks != null && !runningMihomo())?.let { return it }
        if (x.mode == ExtraProxyMode.FAILOVER && x.autoCountry != null && x.autoKind != null) return null
        val anchor = extraProxyServer(x) ?: return ExtraSocksReason.SELECT_SERVER
        if (anchor.autoCandidateKind() == null) return ExtraSocksReason.UNSUPPORTED_CONFIG
        return if (anchor.exitCountryFlag() == null) ExtraSocksReason.UNKNOWN_COUNTRY else null
    }

    /** Explicit mode changes can rebuild listeners. Automatic winner changes never call updateSettings(). */
    fun setExtraProxyMode(id: String, mode: ExtraProxyMode): Boolean {
        val x = _settings.value.extraProxies.firstOrNull { it.id == id } ?: return false
        if (mode == x.mode) return true
        if (mode == ExtraProxyMode.FAILOVER && extraProxyFailoverUnavailable(x) != null) return false
        val anchor = extraProxyServer(x)
        val next = when (mode) {
            ExtraProxyMode.MANUAL -> x.copy(mode = mode, autoCountry = null, autoKind = null, autoCandidates = emptyList(),
                outbound = anchor?.let { app.ghostly.core.xray.XrayConfigBuilder.proxyOutbound(it) }, split = anchor?.let { app.ghostly.core.xray.ExtraSocksRoutes.split(it) })
            ExtraProxyMode.FAILOVER -> {
                val server = anchor ?: return false
                x.copy(mode = mode, autoCountry = server.exitCountryFlag() ?: return false, autoKind = server.autoCandidateKind() ?: return false,
                    outbound = null, split = null, autoCandidates = emptyList())
            }
        }
        // Never overwrite another edit that landed after the anchor was resolved.
        if (_settings.value.extraProxies.firstOrNull { it.id == id } != x) return false
        updateExtraProxy(id) { if (it == x) next else it }
        return _settings.value.extraProxies.firstOrNull { it.id == id } == next
    }

    /** A new additional proxy: the next free port, no password, a random regular server to start with. */
    fun addExtraProxy() {
        val s = _settings.value
        val used = s.extraProxies.map { it.port }.toSet() + s.socksPort + s.httpPort
        val listen = if (s.allowLan) "0.0.0.0" else "127.0.0.1"
        var port = 11080
        while (port < 65000 && (port in used || !platform.isPortFree(port, listen))) port++
        val pool = extraProxyServers().let { all -> all.filter { !it.isWhitelist && it.id != _selected.value }.ifEmpty { all } }
        val x = app.ghostly.core.model.ExtraProxy(id = newId(), port = port, user = randomUser(), pass = randomPassword())
        updateSettings { it.copy(extraProxies = it.extraProxies + bound(x, pool.randomOrNull())) }
    }

    fun updateExtraProxy(id: String, transform: (app.ghostly.core.model.ExtraProxy) -> app.ghostly.core.model.ExtraProxy) =
        updateSettings { s -> s.copy(extraProxies = s.extraProxies.map { if (it.id == id) transform(it) else it }) }

    fun removeExtraProxy(id: String) = updateSettings { s -> s.copy(extraProxies = s.extraProxies.filterNot { it.id == id }) }

    fun bindExtraProxy(id: String, serverId: String) {
        bindExtraProxies(setOf(id), serverId)
    }

    /** One settings transaction for a whole selection: one persistence write and one delayed apply. */
    fun bindExtraProxies(ids: Set<String>, serverId: String) {
        val manualTarget by lazy { extraProxyServers().firstOrNull { it.id == serverId } }
        updateSettings { s -> s.copy(extraProxies = s.extraProxies.map { x ->
            if (x.id !in ids) x else {
                val target = if (x.mode == ExtraProxyMode.FAILOVER) x.explicitAutoTarget(_profiles.value, serverId) else manualTarget
                if (target == null) x else bound(x, target)
            }
        }) }
    }

    fun bindExtraProxyCountry(ids: Set<String>, flag: String) {
        val candidates = extraProxyServers().filter { it.name.contains(flag) }
        var unavailable = 0
        updateSettings { s -> s.copy(extraProxies = s.extraProxies.map { x ->
            if (x.id !in ids) x else {
                val old = extraProxyServer(x)
                val target = if (x.mode == ExtraProxyMode.FAILOVER) {
                    x.copy(autoCountry = flag).permittedServers(_profiles.value).firstOrNull()
                } else old?.let {
                    extraProxyCountryTarget(it, candidates.sortedBy { candidate -> profileOf(candidate.id)?.id != x.profileId })
                }
                if (target == null) {
                    unavailable++
                    x
                } else bound(x, target)
            }
        }) }
        if (unavailable > 0) toast(tr("Для {0} прокси нет такого типа сервера в выбранной стране", unavailable))
    }

    fun enableExtraProxies(ids: Set<String>, enabled: Boolean) = updateSettings { s ->
        s.copy(extraProxies = s.extraProxies.map { if (it.id in ids) it.copy(enabled = enabled) else it })
    }

    private fun bound(x: ExtraProxy, server: Server?): ExtraProxy {
        if (x.mode == ExtraProxyMode.FAILOVER) {
            val target = server ?: return x
            val provider = _profiles.value.singleOrNull { p -> p.id == x.profileId && target in p.servers } ?: return x
            val exit = target.exitCountryFlag() ?: return x
            return x.copy(profileId = provider.id, serverName = target.name, autoCountry = exit, autoKind = target.autoCandidateKind() ?: return x, outbound = null, split = null)
        }
        return x.copy(
            profileId = server?.let { profileOf(it.id)?.id },
            serverName = server?.name,
            outbound = server?.let { app.ghostly.core.xray.XrayConfigBuilder.proxyOutbound(it) },
            split = server?.let { app.ghostly.core.xray.ExtraSocksRoutes.split(it) },
        )
    }

    /** Subscriptions changed: the additional proxies follow their servers' new keys and addresses. */
    private fun syncExtraProxies() {
        if (_settings.value.extraProxies.isEmpty()) return
        updateSettings { s ->
            s.copy(extraProxies = s.extraProxies.map { x ->
                if (x.mode == ExtraProxyMode.FAILOVER || x.serverName == null) x
                else extraProxyServer(x)?.let { bound(x, it) } ?: x.copy(outbound = null, split = null)
            })
        }
    }

    private fun hostOf(url: String) = url.substringAfter("://").substringBefore('/').substringBefore(':')

    private fun newId() = "p" + now().toString(36) + Random.nextInt(1 shl 16).toString(36)

    companion object {
        private const val PING_CACHE_VERSION = 2
        private const val PROFILES = "profiles.json"
        private const val SETTINGS = "settings.json"
        private const val STATE = "state.json"
        const val MANUAL = "manual"

        /** How often the update servers are asked for a newer build. */
        private const val UPDATE_CHECK_MS = 2 * 60_000L

        /** Normal poll of the connection guard. */
        private const val GUARD_DELAY_MS = 20_000L

        /** Poll while a switch is pending (mobile on a regular server, or heading back to regular). */
        private const val FAST_GUARD_DELAY_MS = 6_000L

        /** First look at the freshly raised tunnel — long enough to be a real check, short enough to matter. */
        private const val FIRST_GUARD_DELAY_MS = 1_500L
        /** Quiet time after the last mode/server tap before the tunnel is rebuilt. */
        private const val APPLY_DEBOUNCE_MS = 350L
        private const val SETTINGS_SETTLE_MS = 900L

        /** Failover: one batch of candidates is measured for at most this long (a dead one times out). */
        private const val FAILOVER_BATCH_MS = 15_000L

        /** Failover: after the first candidate that works, the others of the batch get this long to beat it. */
        private const val FAILOVER_GRACE_MS = 1_500L

        /** «Nothing answers, staying» is said at most this often during one outage. */
        private const val NONE_ANSWERED_REPEAT_MS = 3 * 60_000L

        /** After a failover that found nothing alive, the next search waits this long. */
        private const val NONE_ANSWERED_BACKOFF_MS = 60_000L

        /** Scripted renders (the desktop showcase reel) run the app on their own clock; null = the real one. */
        var clock: (() -> Long)? = null

        fun now(): Long = clock?.invoke() ?: Clock.System.now().toEpochMilliseconds()
    }
}
