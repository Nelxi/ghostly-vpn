package app.ghostly.core.vpn

import kotlinx.coroutines.launch

import app.ghostly.core.model.AppSettings
import app.ghostly.core.model.Server
import kotlinx.coroutines.flow.StateFlow

sealed interface VpnState {
    data object Idle : VpnState
    data object Connecting : VpnState
    data class Connected(val since: Long, val serverId: String) : VpnState
    data object Disconnecting : VpnState
    /**
     * [retryable]: false when trying again can't help (no admin rights for TUN, the core binary is
     * missing). [nonce] makes every failure a distinct value: the same message twice in a row must still
     * reach collectors of the state flow, or a retry chain would stall on the second identical error.
     */
    data class Failed(
        val message: String,
        val retryable: Boolean = true,
        val nonce: Long = kotlin.random.Random.nextLong(),
    ) : VpnState
}

/** Bytes per second through the proxy (sum over proxy outbounds) and totals for the session. */
data class Traffic(
    val upSpeed: Long = 0,
    val downSpeed: Long = 0,
    val upTotal: Long = 0,
    val downTotal: Long = 0,
)

/** Platform part: owns the tunnel and the core. Implemented by Android VpnService, desktop process, iOS NE. */
interface VpnBackend {
    /** Optional Windows Xray extra-proxy data plane. Never points to a different core. */
    val extraSocks: ExtraSocksControl? get() = null

    val state: StateFlow<VpnState>
    val traffic: StateFlow<Traffic>

    /** Needs a one-time OS consent (Android VPN dialog, macOS/iOS profile)? */
    fun needsPermission(): Boolean = false

    /** Ask for it; the result arrives through [state] or the returned flag. */
    suspend fun requestPermission(): Boolean = true

    suspend fun connect(server: Server, settings: AppSettings)

    suspend fun disconnect()

    /** Latency of one server through the core, millis; negative on failure. */
    suspend fun ping(server: Server, url: String): Long

    /** Real latency for many servers; reports each result as it arrives. Backends may batch. */
    suspend fun pingMany(servers: List<Server>, url: String, onResult: (serverId: String, ms: Long) -> Unit) {
        kotlinx.coroutines.coroutineScope {
            val gate = kotlinx.coroutines.sync.Semaphore(8)
            servers.forEach { s ->
                launch {
                    gate.acquire()
                    try {
                        onResult(s.id, runCatching { ping(s, url) }.getOrDefault(-1))
                    } finally {
                        gate.release()
                    }
                }
            }
        }
    }

    /** Delay through the running proxy for this server, or null if the backend cannot isolate it. */
    suspend fun pingRunning(server: Server, url: String): Long? = null

    /** Round-trip through the RUNNING tunnel, ms; negative when traffic doesn't pass. */
    suspend fun healthCheck(url: String): Long = -1

    /**
     * True when the app's own sockets bypass the tunnel (Android excludes the app; desktop proxy mode),
     * so a direct TCP probe tells us about the real network, not the VPN.
     */
    val directProbesBypassTunnel: Boolean get() = true

    /** Loopback SOCKS port into the running core for the app's own requests; null when down. */
    val appPort: Int? get() = null

    /** Version string of the embedded core. */
    fun coreVersion(): String

    /** Switch the running tunnel to [server] without reconnecting (mihomo selectors); false = reconnect instead. */
    suspend fun switchInPlace(server: Server): Boolean = false

    /** The core's log of the last run, newest lines last; null when there is none. */
    suspend fun coreLogs(): String? = null
}

/** Things only the host platform knows. */
interface PlatformInfo {
    val os: String
    val osVersion: String
    val deviceModel: String
    /** [deviceModel] for HTTP headers: printable ASCII only (a PC can be named «комп»). */
    val deviceModelHeader: String get() = app.ghostly.core.headerSafe(deviceModel)
    /** Stable device id, sent as x-hwid to subscription servers (Happ-compatible). */
    val hwid: String
    val appVersion: String
    val dataDir: String
    val profileProtector: app.ghostly.core.store.ProfileProtector? get() = null
    val supportsPerAppSplit: Boolean get() = false

    /**
     * Hardware key attestation (Android): the certificate chain (DER in base64, leaf first) of a fresh
     * key bound to [challenge]. Null where the platform has nothing of the kind; throws when the
     * device should be able to but can't.
     */
    suspend fun attestKey(challenge: ByteArray): List<String>? = null

    /** Signs of a rooted device, reported as they are (empty: none found, or not applicable). */
    fun rootSigns(): List<String> = emptyList()
    val isDesktop: Boolean get() = false

    /**
     * Demo script for screenshots / promo capture: "tabs:<ms>" cycles the tabs every <ms>.
     * Desktop reads it from the GHOSTLY_DEMO environment variable; null (always, on phones) = off.
     */
    val demo: String? get() = null

    fun openUrl(url: String)
    fun copyToClipboard(text: String)
    fun readClipboard(): String?
    fun share(text: String) = copyToClipboard(text)
    /** Vibration of the given kind; [strength] 0..1 is the user's slider (no-op where there is no motor). */
    fun haptic(kind: Haptic = Haptic.CLICK, strength: Float = 0.6f) {}

    /** Screen, lock, ringer and «Не беспокоить» right now (see [FeedbackPolicy]); null = not tracked here (desktop). */
    fun feedbackEnv(): FeedbackEnv? = null

    /**
     * A short UI sound for the same moments as [haptic]: CLICK a tick, HEAVY the ghost press,
     * SUCCESS connected, ERROR failed (TICK stays silent: switches would be too chatty). [volume] 0..1.
     */
    fun playSound(kind: Haptic, volume: Float) {}

    /** The quiet hover note (desktop only: touch screens have no hover). */
    fun playHover(volume: Float) {}

    /** The page-change whoosh (the transition ported from Kasane's menu). */
    fun playWhoosh(volume: Float) {}

    /** Loops [wav] (16-bit PCM WAV bytes) as background music at [volume] 0..1 until [stopAmbient]; no-op where unsupported. */
    fun playAmbient(wav: ByteArray, volume: Float) {}

    fun stopAmbient() {}

    /** The system's wallpaper accent (Android 12+ Monet), ARGB; null where there is none. */
    fun systemAccent(): Long? = null

    /** Material You on the desktop: a seed colour read from the wallpaper image, null where not available. */
    fun wallpaperAccent(): Long? = null

    /** Direct check of why a server doesn't answer (IP / SNI / 16 KB block); null where unsupported. */
    suspend fun blockCheck(target: BlockTarget): BlockVerdict? = null

    /** Release file name for this platform/ABI ("Ghostly-Android.apk", "Ghostly-Windows.exe"); null = no self-update. */
    val updateAsset: String? get() = null

    /** A manual update opens the HTTPS download in the browser instead of installing packages. */
    val updateInBrowser: Boolean get() = false

    /** Called only by an explicit update tap, never by the automatic updater. */
    suspend fun openUpdateDownload(url: String) {
        throw UnsupportedOperationException("browser updates are not supported here")
    }

    /**
     * Downloads the first reachable of [urls], hashing while it streams; returns the local path only
     * if SHA-256 equals [sha256], otherwise deletes it and throws.
     */
    suspend fun downloadVerified(urls: List<String>, sha256: String, size: Long, onProgress: (Float) -> Unit): String =
        throw UnsupportedOperationException("updates are not supported here")

    /** The ability to prepare bytes is not consent to launch an installer. */
    fun canAutoDownloadUpdate(): Boolean = canAutoInstall()
    fun canAutoInstall(): Boolean = true

    /** Hands a verified update to the OS installer (Android package installer / Windows setup). */
    fun installUpdate(path: String) {}

    /** Platforms with an archive verifier also need the exact offer selected for this hand-off. */
    suspend fun installUpdate(path: String, offer: app.ghostly.core.update.UpdateOffer) = installUpdate(path)

    /** Removes a downloaded update once it's no longer needed (the app is already up to date). */
    fun clearDownloadedUpdate() {}

    /** Local time zone offset from UTC, minutes (greetings, local clock). */
    fun utcOffsetMinutes(): Int = 180

    /** The physical network under the tunnel (drives white-list decisions). */
    fun networkType(): NetType = NetType.UNKNOWN

    /** An in-memory identity only. A replacement network can have the same transport type. */
    fun probeNetwork(): ProbeNetwork = ProbeNetwork(networkType())

    /** Physical path and OS reachability sampled together, without sending traffic outside the tunnel. */
    fun handoverLink(): HandoverLink? = null

    /** Network this app actually downloads through; do not infer it from an unused Wi-Fi adapter. */
    fun updateNetworkType(): NetType = networkType()

    /** This device's address in the local network (Wi-Fi/Ethernet), for sharing the proxy. */
    fun lanAddress(): String? = null

    /** Can we listen on this local port? (Another VPN client often sits on 10808/10809.) */
    fun isPortFree(port: Int, listen: String): Boolean = true

    /** System ping (ICMP) of [host] in ms, negative on failure or when the platform can't. */
    suspend fun icmpPing(host: String, timeoutMs: Int): Long = -1

    /** TCP handshake time to host:port in ms, negative on failure (the "quick ping"). */
    suspend fun tcpPing(host: String, port: Int, timeoutMs: Int): Long = -1

    /** Can [tlsProbe] run here (direct sockets that bypass the tunnel)? Drives [NetProbe]. */
    val canProbeNet: Boolean get() = false

    /** TLS handshake time to host:443 in ms on a direct socket, negative on failure. */
    suspend fun tlsProbe(host: String, timeoutMs: Int): Long = -1

    /**
     * An HTTP client that sends requests for [host] to [address] (an IP or another name) and keeps [host] as the
     * TLS name and Host header: asks one of Ghostly's nodes directly. Null where the platform can't pin.
     */
    fun pinnedClient(
        host: String,
        address: String,
        configure: io.ktor.client.HttpClientConfig<*>.() -> Unit,
    ): io.ktor.client.HttpClient? = null

    /** Launch at login / on boot (desktop autostart entry; Android uses a boot receiver). */
    fun setStartOnBoot(enabled: Boolean) {}

    /** QR scanning (camera). Null when the platform has none. */
    val qrScanner: ((onResult: (String) -> Unit) -> Unit)? get() = null

    /** Installed apps for per-app split tunnelling (Android). */
    suspend fun installedApps(): List<AppEntry> = emptyList()

    /** Returns the path picked in the native file dialog. */
    suspend fun pickAppFile(title: String): String? = null

    /** Resolves an absolute path to an executable supported by desktop app routing. */
    suspend fun resolveAppPath(path: String): String? = null

    /** Music on the computer: audio analysis + now playing (desktop "stage mode"). */
    val stage: app.ghostly.core.stage.StageSource? get() = null

    /** Windows TCP receive-window auto-tuning (null elsewhere): when it is off, every connection is capped. */
    val tcpTuning: TcpTuning? get() = null

    /** App-level kill switch (desktop); Android uses the system one via [systemVpnSettings]. */
    val killSwitch: KillSwitch? get() = null

    /** Opens the OS page with always-on VPN / "block connections without VPN" (kill switch). */
    val systemVpnSettings: (() -> Unit)? get() = null
}

/**
 * Windows with "Receive Window Auto-Tuning" disabled (a common "tweak") sends SYNs without window scaling, so
 * each TCP connection is stuck at 64 KB per round trip — ~8 Mbit/s at 65 ms, however fast the line and the VPN.
 */
interface TcpTuning {
    /** True when auto-tuning is off or restricted. */
    suspend fun capped(): Boolean

    /** Turns it back to normal (asks for admin rights); true when it worked. */
    suspend fun fix(): Boolean
}

/** Blocks traffic outside the tunnel while it is down (desktop firewall based). */
interface KillSwitch {
    val engaged: Boolean
    /** Null when it can work right now, otherwise a human reason. */
    fun unavailableReason(): String?
    fun engage(): Boolean
    fun release()
}

enum class NetType { WIFI, CELLULAR, ETHERNET, UNKNOWN }

data class AppEntry(val packageName: String, val label: String, val isSystem: Boolean)


/** How hard a touch should be felt. */
enum class Haptic {
    /** Switches, rows, small touches. */
    TICK,
    /** Tabs, picking a server or a selector member, buttons. */
    CLICK,
    /** The big connect / disconnect button — a solid thump. */
    HEAVY,
    /** Connected: a double knock. */
    SUCCESS,
    /** Connection failed: a short rattle. */
    ERROR,
}
