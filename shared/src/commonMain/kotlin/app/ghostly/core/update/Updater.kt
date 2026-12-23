package app.ghostly.core.update

import app.ghostly.core.JsonX
import app.ghostly.core.vpn.PlatformInfo
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import app.ghostly.i18n.tr

@Serializable
data class ReleaseFile(
    val size: Long = 0,
    val sha256: String,
    /**
     * Version of this very file. A release that changes one platform only reuses the other one's
     * previous build, which still reports its own version — comparing against the release number
     * would offer that same file forever. Absent in manifests before 0.2.7 → the release version.
     */
    val version: String? = null,
    /** Publisher-authored changes for this platform, shown before the user starts an update. */
    val notes: List<String> = emptyList(),
)

/** `/dl/latest.json`, published next to every release. */
@Serializable
data class ReleaseManifest(val version: String, val files: Map<String, ReleaseFile> = emptyMap(), val github: String? = null)

data class UpdateOffer(val version: String, val file: String, val sha256: String, val size: Long, val notes: List<String> = emptyList())

/**
 * The latest hand-over of [version] to the system installer: [count] of them were started by the app
 * itself (not by a tap on «Обновить»), the last one at [atMs]. Kept across restarts.
 */
@Serializable
data class InstallTry(val version: String, val count: Int = 0, val atMs: Long = 0)

sealed interface UpdateStep {
    data object Idle : UpdateStep
    data class Downloading(val progress: Float) : UpdateStep
    data object Verifying : UpdateStep
    data object Installing : UpdateStep
    data class Failed(val message: String) : UpdateStep
}

/**
 * Checks our server (both domains, then GitHub) for a newer build of this platform's file,
 * downloads it and only hands it to the installer after the SHA-256 matches the manifest.
 */
class Updater(
    private val platform: PlatformInfo,
    /** Reads / stores the last hand-over to the installer (the store must have written before it returns). */
    private val lastTry: () -> InstallTry? = { null },
    private val saveTry: (InstallTry?) -> Unit = {},
    private val nowMs: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
    private val autoDownloadAllowed: () -> Boolean = { true },
    private val isDismissed: (String) -> Boolean,
) {

    private val http = HttpClient {
        install(HttpTimeout) { requestTimeoutMillis = 15_000; connectTimeoutMillis = 8_000 }
        expectSuccess = false
    }

    private val decisions = Mutex()
    private val selection = ManifestSelection()

    private val _offer = MutableStateFlow<UpdateOffer?>(null)
    val offer: StateFlow<UpdateOffer?> = _offer.asStateFlow()

    private val _step = MutableStateFlow<UpdateStep>(UpdateStep.Idle)
    val step: StateFlow<UpdateStep> = _step.asStateFlow()

    private val _lastCheck = MutableStateFlow<String?>(null)
    /** Human-readable result of the latest check, shown in "О приложении" (so it's visible whether updates work). */
    val lastCheck: StateFlow<String?> = _lastCheck.asStateFlow()

    /** @return the offer if a newer version exists (ignores the user's "✕" unless [force]). */
    suspend fun check(force: Boolean = false): UpdateOffer? {
        val asset = platform.updateAsset ?: run {
            _lastCheck.value = tr("Эта сборка не обновляется сама (портативная или из исходников)")
            return null
        }
        // Ask every mirror at once and trust the newest answer: a CDN edge can hold a stale manifest.
        val manifests = kotlinx.coroutines.coroutineScope {
            MANIFESTS.map { url ->
                async {
                    runCatching {
                        // A changing query: the CDN keeps files under /dl/ for a long time, and a manifest
                        // it stored before a release must not hide that release.
                        val r = http.get("$url?t=${kotlin.time.Clock.System.now().toEpochMilliseconds() / 60_000}") {
                            header("User-Agent", "GhostlyVPN/${platform.appVersion} (${platform.os})")
                        }
                        if (r.status.isSuccess()) JsonX.decodeFromString(ReleaseManifest.serializer(), r.bodyAsText()) else null
                    }.getOrNull()
                }
            }.awaitAll().filterNotNull()
        }
        if (manifests.isEmpty()) {
            _lastCheck.value = tr("{0}: сервер обновлений недоступен", stamp())
            return null
        }
        return decisions.withLock { consider(asset, manifests, force) }
    }

    /** Called under decisions after all replies, so manual and automatic checks share one policy. */
    internal fun consider(asset: String, manifests: List<ReleaseManifest>, force: Boolean = false): UpdateOffer? {
        val candidate = when (val choice = selection.decide(asset, manifests)) {
            is ManifestDecision.Accepted -> choice.candidate
            is ManifestDecision.Missing -> {
                _offer.value = null
                _lastCheck.value = tr("{0}: в версии {1} нет файла {2}", stamp(), choice.release, asset)
                return null
            }
            ManifestDecision.Conflict -> {
                _offer.value = null
                _lastCheck.value = tr("{0}: данные обновления расходятся. Установка приостановлена", stamp())
                return null
            }
        }
        val latest = candidate.version
        _lastCheck.value = tr("{0}: на сервере {1}, у тебя {2}", stamp(), latest, platform.appVersion) +
            if (compareVersions(latest, platform.appVersion) > 0) tr(" — есть обновление") else tr(" — всё свежее")
        val newer = compareVersions(latest, platform.appVersion) > 0
        // Up to date: the installer that got us here (66–180 MB) has done its job. While an update is
        // still pending it stays, so a failed install is retried without downloading it again.
        if (!newer) clearObsoleteDownload()
        // offer.version also picks the download folder (/dl/<version>/, GitHub v<version>): a reused file lives in its own.
        val offer = if (newer && (force || !isDismissed(latest))) candidate else null
        _offer.value = offer
        return offer
    }

    private fun stamp(): String {
        val m = (kotlin.time.Clock.System.now().toEpochMilliseconds() / 60_000 + platform.utcOffsetMinutes()) % (24 * 60)
        return "${(m / 60).toString().padStart(2, '0')}:${(m % 60).toString().padStart(2, '0')}"
    }

    fun hide() {
        _offer.value = null
    }

    /** Failed downloads/verifications per version, this run: auto-updates give up after two. */
    private val failures = HashMap<String, Int>()

    /** True when [version] already failed twice: the background updater stops retrying it (no 98% -> 1% loop). */
    fun gaveUp(version: String): Boolean = (failures[version] ?: 0) >= 2

    /**
     * May the background updater start the installer for [version] by itself right now? Not after two
     * failed downloads in this run, and not shortly after the installer was already given this version:
     * nobody tells us whether the install went through (Android shows a system dialog the user may close,
     * the desktop installer may fail and start the old app again), so without this the same version was
     * downloaded and launched again every two minutes. It is offered again after [AUTO_GAP_MS], at most
     * [AUTO_TRIES] times per version; the banner's «Обновить» always works.
     */
    fun mayAutoInstall(version: String): Boolean = !platform.updateInBrowser && !gaveUp(version) && autoAllowed(version, lastTry(), nowMs())

    @kotlin.concurrent.Volatile
    private var pausedVersion: String? = null

    /** Keep the verified/partial download; a manual tap resumes it, without an immediate automatic retry. */
    fun pauseDownload() { pausedVersion = downloadingVersion ?: _offer.value?.version }

    @kotlin.concurrent.Volatile
    private var downloadingVersion: String? = null

    fun mayAutoDownload(version: String): Boolean = !platform.updateInBrowser && pausedVersion != version &&
        (preparedVersion != version || platform.canAutoInstall()) && autoDownloadAllowed() && mayAutoInstall(version)

    /** One download / hand-over at a time, whoever asked (the background loop or a tap). */
    private val busy = Mutex()

    /** A stale/in-flight manifest check must never remove an active download or a staged installer. */
    internal fun clearObsoleteDownload() {
        if (!busy.tryLock()) return
        try {
            val pending = preparedVersion ?: lastTry()?.version
            if (pending != null && compareVersions(pending, platform.appVersion) > 0) return
            runCatching { platform.clearDownloadedUpdate() }
        } finally {
            busy.unlock()
        }
    }

    @kotlin.concurrent.Volatile
    private var preparedVersion: String? = null

    /**
     * Downloads [offer] (or takes the file that is already there), verifies it and starts the installer.
     * [auto] = asked by the background loop rather than by a tap: the installer is then started only if
     * the platform still allows it once the file is ready, and the try is counted.
     */
    suspend fun install(offer: UpdateOffer, auto: Boolean = false) {
        if (_offer.value != offer || compareVersions(offer.version, platform.appVersion) <= 0) return
        if (auto && !mayAutoDownload(offer.version)) return
        if (!busy.tryLock()) return
        if (!auto) pausedVersion = null
        downloadingVersion = offer.version
        var handedOver = false
        try {
            if (platform.updateInBrowser) {
                // A background check may offer an update, but only a user tap may open the browser.
                if (auto) return
                decisions.withLock {
                    if (_offer.value != offer) return
                    try {
                        platform.openUpdateDownload("${SERVERS.first()}${offer.version}/${offer.file}")
                        _step.value = UpdateStep.Idle
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        _step.value = UpdateStep.Failed(e.message ?: tr("Не удалось открыть ссылку обновления"))
                    }
                }
                return
            }
            _step.value = UpdateStep.Downloading(0f)
            // Versioned folders first: a URL that never changes can't be served stale by a cache.
            val urls = (SERVERS.map { it + offer.version + "/" + offer.file } +
                "https://github.com/Nelxi/ghostly-vpn/releases/download/v${offer.version}/${offer.file}" +
                MIRRORS.map { it + offer.file }).distinct()
            var nextNetworkCheck = 0L
            val path = try {
                platform.downloadVerified(urls, offer.sha256, offer.size) { p ->
                    if (pausedVersion == offer.version) throw kotlinx.coroutines.CancellationException("Update paused by user")
                    if (auto && p < 1f && nowMs() >= nextNetworkCheck) {
                        nextNetworkCheck = nowMs() + 500
                        if (!autoDownloadAllowed()) throw kotlinx.coroutines.CancellationException("Automatic update network changed")
                    }
                    // The transport reports each chunk for cancellation, the UI only needs whole percent steps.
                    _step.value = if (p >= 1f) UpdateStep.Verifying else UpdateStep.Downloading((p * 100).toInt() / 100f)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                _step.value = UpdateStep.Idle
                throw e
            } catch (e: Exception) {
                failures[offer.version] = (failures[offer.version] ?: 0) + 1
                _step.value = UpdateStep.Failed(e.message ?: tr("Не удалось скачать обновление"))
                return
            }
            preparedVersion = offer.version
            // Keep the verified bytes when a tap is required or the platform left the foreground.
            if (auto && !(platform.canAutoInstall() && mayAutoInstall(offer.version))) {
                _step.value = UpdateStep.Idle
                return
            }
            // A second manifest check may have revoked this offer while it was downloading.
            decisions.withLock {
                if (_offer.value != offer) {
                    _step.value = UpdateStep.Idle
                    return
                }
                _step.value = UpdateStep.Installing
                val before = lastTry()
                val autoTries = before?.takeIf { it.version == offer.version }?.count ?: 0
                // Written down before the hand-over: the desktop app quits inside installUpdate.
                saveTry(InstallTry(offer.version, autoTries + if (auto) 1 else 0, nowMs()))
                try {
                    platform.installUpdate(path, offer)
                    handedOver = true
                } catch (e: Exception) {
                    // The installer never started (no permission yet, nothing to show it): not a try.
                    saveTry(before)
                    _step.value = UpdateStep.Failed(e.message ?: tr("Не удалось запустить установку"))
                }
            }
        } finally {
            downloadingVersion = null
            busy.unlock()
        }
        if (handedOver) {
            // Android hands the APK to the system installer and stays alive: if the user cancels it,
            // the banner must come back to "Обновить" instead of hanging on "Запускаю установку".
            // (Desktop quits for the installer before this fires.)
            kotlinx.coroutines.delay(6_000)
            if (_step.value == UpdateStep.Installing) _step.value = UpdateStep.Idle
        }
    }

    fun reset() {
        _step.value = UpdateStep.Idle
    }

    companion object {
        fun autoNetworkAllowed(desktop: Boolean, wifiOnly: Boolean, network: app.ghostly.core.vpn.NetType): Boolean =
            desktop || !wifiOnly || network == app.ghostly.core.vpn.NetType.WIFI || network == app.ghostly.core.vpn.NetType.ETHERNET
        // GitHub carries the same manifest with every release: updates are still seen where the site itself
        // doesn't open (a blocked address, a resolver stuck on an old one).
        private val MANIFESTS = listOf(
            "https://ghostlyvpn.com/dl/latest.json",
            "https://github.com/Nelxi/ghostly-vpn/releases/latest/download/latest.json",
        )
        private val SERVERS = listOf(
            "https://ghostlyvpn.com/dl/",
        )
        private val MIRRORS = listOf(
            "https://ghostlyvpn.com/dl/",
            "https://github.com/Nelxi/ghostly-vpn/releases/latest/download/",
        )

        /** How many times the background updater starts the installer for one version by itself. */
        const val AUTO_TRIES = 3

        /** The least time between two hand-overs of the same version that nobody asked for. */
        const val AUTO_GAP_MS = 6 * 3600_000L

        /** See [mayAutoInstall]; [last] is the stored hand-over, of whatever version. */
        fun autoAllowed(version: String, last: InstallTry?, nowMs: Long): Boolean {
            if (last == null || last.version != version) return true
            if (last.count >= AUTO_TRIES) return false
            // A clock that was set back must not lock the update out: the count still bounds the tries.
            return nowMs - last.atMs !in 0 until AUTO_GAP_MS
        }

        /** "0.1.10" > "0.1.9"; suffixes like "-dev" are ignored. */
        fun compareVersions(a: String, b: String): Int {
            fun parts(v: String) = v.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
            val x = parts(a)
            val y = parts(b)
            for (i in 0 until maxOf(x.size, y.size)) {
                val d = (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 })
                if (d != 0) return d
            }
            return 0
        }
    }
}
