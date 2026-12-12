package app.ghostly.vpn

import android.annotation.SuppressLint
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.VibrationEffect
import app.ghostly.core.vpn.Haptic
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import app.ghostly.core.GhostlyController
import app.ghostly.core.vpn.AppEntry
import app.ghostly.core.vpn.PlatformInfo
import app.ghostly.vpn.trial.AndroidTrialAttestation
import app.ghostly.vpn.service.AndroidVpn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.ghostly.i18n.tr

class GhostlyApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        // The `:mihomo` process runs only the mihomo core: no Xray (a second Go runtime), no controller.
        if (isMihomoProcess()) {
            com.github.kr328.clash.common.Global.init(this)
            return
        }
        app.ghostly.core.vpn.LoopbackAuthenticator.install()
        AndroidVpn.init(this)
        app.ghostly.vpn.service.AndroidMihomo.init(this)
        platform.preloadSounds()
        // First install/update can unpack tens of MB. Warm up off the launch thread;
        // every consumer waits on the same synchronized initializer and can retry a failed warm-up.
        controller.scope.launch(Dispatchers.IO) {
            runCatching { AndroidVpn.ensureCore() }
                .onFailure { android.util.Log.e("GhostlyVpn", "Core warm-up failed", it) }
        }
        // Translations before the first notification or screen (a small asset read).
        kotlinx.coroutines.runBlocking { app.ghostly.i18n.L10n.load(controller.settings.value.language) }
        app.ghostly.vpn.service.GhostlyWidget.watch(this)
        app.ghostly.vpn.service.NotificationActions.watchFailures(this)
    }

    private fun isMihomoProcess(): Boolean {
        val name = if (android.os.Build.VERSION.SDK_INT >= 28) Application.getProcessName()
        else runCatching { java.io.File("/proc/self/cmdline").readText().trim(Char(0)) }.getOrDefault("")
        return name.endsWith(":mihomo")
    }

    val platform by lazy { AndroidPlatform(this) }

    val controller by lazy {
        GhostlyController(platform, app.ghostly.core.mihomo.DualCoreBackend(AndroidVpn, app.ghostly.vpn.service.AndroidMihomo))
    }

    companion object {
        lateinit var instance: GhostlyApplication
            private set
    }
}

/** Up to here the slider uses the system primitives; above it, plain pulses (they can go much harder). */
private const val PRIMITIVE_MAX = 0.7f

class AndroidPlatform(private val context: Context) : PlatformInfo {
    override val os = "Android"
    override val osVersion: String = Build.VERSION.RELEASE
    override val deviceModel: String = listOf(Build.MANUFACTURER.replaceFirstChar { it.uppercase() }, Build.MODEL)
        .distinct().joinToString(" ")

    @SuppressLint("HardwareIds")
    override val hwid: String = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        ?.takeIf { it.length >= 8 } ?: "ghostly-${Build.FINGERPRINT.hashCode().toUInt()}"

    override suspend fun attestKey(challenge: ByteArray): List<String>? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        AndroidTrialAttestation.attest(challenge)
    }

    override fun rootSigns(): List<String> = AndroidTrialAttestation.rootSigns(context)

    override val appVersion: String = BuildConfig.VERSION_NAME
    override val dataDir: String = context.filesDir.absolutePath
    override val profileProtector = AndroidProfileProtection
    override val supportsPerAppSplit = true

    /** Set by the visible activity: QR scanner needs an activity to launch from. */
    var activityQrScanner: ((onResult: (String) -> Unit) -> Unit)? = null

    override val qrScanner: ((onResult: (String) -> Unit) -> Unit)?
        get() = activityQrScanner

    /** The ghost sings along with the music playing on the phone. */
    override val stage: app.ghostly.vpn.stage.AndroidStage by lazy { app.ghostly.vpn.stage.AndroidStage(context) }

    override val systemVpnSettings: (() -> Unit) = {
        context.startActivity(Intent(Settings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override fun openUrl(url: String) {
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    override fun copyToClipboard(text: String) {
        val cm = context.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("Ghostly", text))
    }

    override fun readClipboard(): String? {
        val cm = context.getSystemService(ClipboardManager::class.java)
        return cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
    }

    override fun share(text: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** The visible activity's window, for system haptics (set by MainActivity). */
    @Volatile var hapticView: java.lang.ref.WeakReference<android.view.View>? = null

    override fun feedbackEnv(): app.ghostly.core.vpn.FeedbackEnv? = runCatching {
        val power = context.getSystemService(android.os.PowerManager::class.java)
        val keyguard = context.getSystemService(android.app.KeyguardManager::class.java)
        val audio = context.getSystemService(android.media.AudioManager::class.java)
        val notifications = context.getSystemService(android.app.NotificationManager::class.java)
        val filter = notifications?.currentInterruptionFilter ?: android.app.NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        app.ghostly.core.vpn.FeedbackEnv(
            screenOn = power?.isInteractive ?: true,
            locked = keyguard?.isKeyguardLocked ?: false,
            appShown = onScreen,
            ringer = when (audio?.ringerMode) {
                android.media.AudioManager.RINGER_MODE_SILENT -> app.ghostly.core.vpn.Ringer.SILENT
                android.media.AudioManager.RINGER_MODE_VIBRATE -> app.ghostly.core.vpn.Ringer.VIBRATE
                else -> app.ghostly.core.vpn.Ringer.NORMAL
            },
            // UNKNOWN (no answer) counts as off; priority-only, alarms-only and total silence as on.
            dnd = filter != android.app.NotificationManager.INTERRUPTION_FILTER_ALL &&
                filter != android.app.NotificationManager.INTERRUPTION_FILTER_UNKNOWN,
        )
    }.getOrNull()

    override fun haptic(kind: Haptic, strength: Float) {
        if (strength <= 0f) return
        if (vibrate(kind, strength.coerceIn(0f, 1f))) return
        val view = hapticView?.get() ?: return
        val run = Runnable {
            @Suppress("DEPRECATION")
            view.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY, android.view.HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) run.run() else view.post(run)
    }

    private val vibrator: Vibrator? by lazy {
        if (Build.VERSION.SDK_INT >= 31) context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        else @Suppress("DEPRECATION") context.getSystemService(Vibrator::class.java)
    }

    /**
     * Linear motors (Nothing, Pixel, Samsung flagships) get composed system primitives — crisp; others a
     * pulse of a set amplitude. Tagged as hardware feedback, which the ROM's "touch feedback" setting
     * doesn't mute. The primitives top out at what the ROM tuned them to (very soft on Nothing), so the
     * upper part of the strength slider switches to plain pulses: longer and at full amplitude.
     */
    private fun vibrate(kind: Haptic, strength: Float): Boolean {
        val v = vibrator ?: return false
        if (!v.hasVibrator()) return false
        return runCatching {
            val e = effect(v, kind, strength)
            if (Build.VERSION.SDK_INT >= 33) {
                v.vibrate(e, android.os.VibrationAttributes.createForUsage(android.os.VibrationAttributes.USAGE_HARDWARE_FEEDBACK))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(e, android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).build())
            }
        }.isSuccess
    }

    private fun effect(v: Vibrator, kind: Haptic, strength: Float): VibrationEffect {
        // A linear motor (Nothing, Pixel, Samsung…) always gets the system primitives — that crisp
        // "tap" is what these phones are for; the rough pulse below is only for motors without them.
        // The slider scales them, and its upper part stacks a second, heavier primitive right on top
        // (a tap you really feel on soft-tuned ROMs), instead of switching to a buzz.
        if (Build.VERSION.SDK_INT >= 30) {
            fun has(vararg p: Int) = v.areAllPrimitivesSupported(*p)
            val click = VibrationEffect.Composition.PRIMITIVE_CLICK
            val tick = VibrationEffect.Composition.PRIMITIVE_TICK
            if (has(click, tick)) {
                val thud = if (Build.VERSION.SDK_INT >= 31 && has(VibrationEffect.Composition.PRIMITIVE_THUD)) VibrationEffect.Composition.PRIMITIVE_THUD else click
                val k = (0.15f + strength / PRIMITIVE_MAX * 0.85f).coerceIn(0.05f, 1f)
                // 0 below PRIMITIVE_MAX, up to 1 at the right end: weight of the stacked body.
                val boost = ((strength - PRIMITIVE_MAX) / (1f - PRIMITIVE_MAX)).coerceIn(0f, 1f)
                val comp = VibrationEffect.startComposition()
                fun tap(p: Int, scale: Float, delay: Int = 0) {
                    comp.addPrimitive(p, scale, delay)
                    if (boost > 0f) comp.addPrimitive(if (p == tick) click else thud, boost, 0)
                }
                when (kind) {
                    Haptic.TICK -> tap(tick, k)
                    Haptic.CLICK -> tap(click, k)
                    Haptic.HEAVY -> { tap(thud, k); comp.addPrimitive(click, k, 20) }
                    Haptic.SUCCESS -> { tap(click, 0.7f * k); tap(thud, k, 70) }
                    Haptic.ERROR -> { tap(click, k); tap(click, k, 60); tap(click, k, 60) }
                }
                return comp.compose()
            }
        }
        val amp = v.hasAmplitudeControl()
        // Longer and harder pulses as the slider goes up; without amplitude control only the length changes.
        val len = 0.6f + strength * 1.6f
        fun ms(base: Int) = (base * len).toLong().coerceAtLeast(4)
        fun a(base: Int) = if (amp) (base * (0.35f + 0.65f * strength)).toInt().coerceIn(1, 255) else VibrationEffect.DEFAULT_AMPLITUDE
        fun pulse(base: Int, amplitude: Int) = VibrationEffect.createOneShot(ms(base), a(amplitude))
        return when (kind) {
            Haptic.TICK -> pulse(12, 200)
            Haptic.CLICK -> pulse(20, 255)
            Haptic.HEAVY -> pulse(40, 255)
            Haptic.SUCCESS -> VibrationEffect.createWaveform(longArrayOf(0, ms(20), 70, ms(40)), if (amp) intArrayOf(0, a(180), 0, a(255)) else intArrayOf(0, 255, 0, 255), -1)
            Haptic.ERROR -> VibrationEffect.createWaveform(longArrayOf(0, ms(25), 50, ms(25), 50, ms(25)), if (amp) intArrayOf(0, a(255), 0, a(255), 0, a(255)) else intArrayOf(0, 255, 0, 255, 0, 255), -1)
        }
    }

    // Several takes per action (like the site): the same action never sounds exactly the same twice.
    private val sounds: Pair<android.media.SoundPool, Map<Haptic, List<Int>>> by lazy {
        val pool = android.media.SoundPool.Builder().setMaxStreams(8).setAudioAttributes(
            android.media.AudioAttributes.Builder()
                // USAGE_GAME plays on the media stream: the "notification/system" stream the sonification
                // usage went to is silent or very low on many phones, so the sounds were never heard.
                .setUsage(android.media.AudioAttributes.USAGE_GAME)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build(),
        ).build()
        fun load(vararg ids: Int) = ids.map { pool.load(context, it, 1) }
        pool to mapOf(
            Haptic.CLICK to load(R.raw.ui_click_0, R.raw.ui_click_1, R.raw.ui_click_2),
            Haptic.HEAVY to load(R.raw.ui_press_0, R.raw.ui_press_1, R.raw.ui_press_2, R.raw.ui_press_3),
            Haptic.SUCCESS to load(R.raw.ui_success_0, R.raw.ui_success_1, R.raw.ui_success_2, R.raw.ui_success_3),
            Haptic.ERROR to load(R.raw.ui_error_0, R.raw.ui_error_1),
            // not a haptic: the page-change whoosh rides along in the same pool
            Haptic.TICK to load(R.raw.ui_whoosh_0),
        )
    }

    /** SoundPool loads asynchronously: load at start so the first taps aren't silent. */
    fun preloadSounds() { Thread { runCatching { sounds } }.apply { isDaemon = true }.start() }

    override fun playWhoosh(volume: Float) = playSound(Haptic.TICK, volume)

    private var ambient: android.media.MediaPlayer? = null

    // The ambient asked by the UI, kept so it can pause while the app is hidden and come back when it is shown.
    private var ambientWanted: Pair<ByteArray, Float>? = null

    /** MainActivity started / stopped: the ambient loop must not keep playing behind other apps or a locked screen. */
    fun ambientVisible(shown: Boolean) {
        val want = ambientWanted
        if (shown && want != null && ambient == null) startAmbient(want.first, want.second)
        if (!shown) releaseAmbient()
    }

    override fun playAmbient(wav: ByteArray, volume: Float) {
        ambientWanted = wav to volume
        releaseAmbient()
        startAmbient(wav, volume)
    }

    private fun startAmbient(wav: ByteArray, volume: Float) {
        if (!app.ghostly.core.vpn.FeedbackPolicy.ambientAllowed(feedbackEnv())) return
        runCatching {
            // MediaPlayer wants a file or a URI, not bytes: the track goes to the cache once
            val file = java.io.File(context.cacheDir, "ambient_${wav.size}.wav")
            if (!file.isFile || file.length() != wav.size.toLong()) file.writeBytes(wav)
            ambient = android.media.MediaPlayer().apply {
                setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_GAME)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build(),
                )
                setDataSource(file.absolutePath)
                isLooping = true
                val v = volume.coerceIn(0f, 1f)
                setVolume(v, v)
                setOnPreparedListener { it.start() }
                prepareAsync()
            }
        }
    }

    override fun stopAmbient() {
        ambientWanted = null
        releaseAmbient()
    }

    private fun releaseAmbient() {
        ambient?.let { p -> runCatching { p.stop() }; runCatching { p.release() } }
        ambient = null
    }

    override fun playSound(kind: Haptic, volume: Float) {
        val (pool, ids) = sounds
        val id = ids[kind]?.randomOrNull() ?: return
        val v = volume.coerceIn(0f, 1f)
        if (v > 0f) pool.play(id, v, v, 1, 0, 1f)
    }

    /** Material You: the wallpaper's primary accent, a light tone that reads on the dark UI. */
    override fun systemAccent(): Long? =
        if (Build.VERSION.SDK_INT >= 31) runCatching { context.getColor(android.R.color.system_accent1_200).toLong() and 0xFFFFFFFFL }.getOrNull()
        else null

    /** The app is excluded from its own tunnel, so these sockets go straight to the network. */
    override suspend fun blockCheck(target: app.ghostly.core.vpn.BlockTarget) = app.ghostly.core.vpn.JvmBlockCheck.run(target)

    override fun lanAddress(): String? = runCatching {
        // Real Wi-Fi/Ethernet address: skip loopback, down and virtual adapters (our own TUN too).
        val virtual = Regex("(?i)tun|tap|xray|ghostly|wintun|utun|vbox|vmware|veth|docker|br-|virtual|hyper-v|loopback|zerotier|tailscale|radmin|hamachi")
        java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())
            .filter { it.isUp && !it.isLoopback && !virtual.containsMatchIn(it.name + " " + (it.displayName ?: "")) }
            .flatMap { java.util.Collections.list(it.inetAddresses) }
            .filterIsInstance<java.net.Inet4Address>()
            .map { it.hostAddress }
            .filter { it.startsWith("192.168.") || it.startsWith("10.") || Regex("""^172\.(1[6-9]|2\d|3[01])\.""").containsMatchIn(it) }
            .filterNot { it.startsWith("172.19.0.") } // our tunnel subnet
            .sortedBy { if (it.startsWith("192.168.")) 0 else 1 }
            .firstOrNull()
    }.getOrNull()

    /** System ping (ICMP): /system/bin/ping works for apps without root. */
    override suspend fun icmpPing(host: String, timeoutMs: Int): Long = withContext(Dispatchers.IO) {
        runCatching {
            val p = ProcessBuilder("/system/bin/ping", "-c", "1", "-W", "${(timeoutMs / 1000).coerceAtLeast(1)}", host)
                .redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            app.ghostly.core.vpn.Probe.parsePingOutput(out)
        }.getOrDefault(-1L)
    }

    override fun isPortFree(port: Int, listen: String): Boolean = runCatching {
        java.net.ServerSocket().use { it.reuseAddress = false; it.bind(java.net.InetSocketAddress(listen, port)) }
        // 0.0.0.0 can bind next to another app's 127.0.0.1 listener on Windows — check loopback too.
        if (listen == "0.0.0.0") java.net.ServerSocket().use { it.bind(java.net.InetSocketAddress("127.0.0.1", port)) }
        true
    }.getOrDefault(false)

    override suspend fun tcpPing(host: String, port: Int, timeoutMs: Int): Long = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching {
            val addr = java.net.InetSocketAddress(host, port) // DNS outside the timer
            if (addr.isUnresolved) return@runCatching -1L
            java.net.Socket().use { s ->
                val t0 = System.nanoTime()
                s.connect(addr, timeoutMs)
                ((System.nanoTime() - t0) / 1_000_000).coerceAtLeast(1)
            }
        }.getOrDefault(-1L)
    }

    // The app is excluded from its own tunnel, so these sockets go straight to the network.
    override val canProbeNet: Boolean get() = true

    override suspend fun tlsProbe(host: String, timeoutMs: Int): Long = app.ghostly.core.vpn.JvmNetProbe.tls(host, timeoutMs)

    override fun pinnedClient(host: String, address: String, configure: io.ktor.client.HttpClientConfig<*>.() -> Unit) =
        app.ghostly.core.vpn.PinnedEngine.client(host, address, configure)

    override fun networkType() = probeNetwork().type

    override fun probeNetwork() = context.physicalNetwork().network

    override fun handoverLink() = context.physicalNetwork()

    override fun updateNetworkType(): app.ghostly.core.vpn.NetType = runCatching {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return@runCatching app.ghostly.core.vpn.NetType.UNKNOWN
        when {
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) -> app.ghostly.core.vpn.NetType.UNKNOWN
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> app.ghostly.core.vpn.NetType.WIFI
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> app.ghostly.core.vpn.NetType.ETHERNET
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> app.ghostly.core.vpn.NetType.CELLULAR
            else -> app.ghostly.core.vpn.NetType.UNKNOWN
        }
    }.getOrDefault(app.ghostly.core.vpn.NetType.UNKNOWN)

    override fun utcOffsetMinutes(): Int = java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000

    // The Play build updates only through Google Play (store policy).
    override val updateAsset: String? = if (BuildConfig.BUILD_TYPE == "play") null else when (Build.SUPPORTED_ABIS.firstOrNull()) {
        "arm64-v8a" -> "Ghostly-Android.apk"
        "armeabi-v7a" -> "Ghostly-Android-armv7.apk"
        else -> "Ghostly-Android-universal.apk"
    }

    override suspend fun downloadVerified(urls: List<String>, sha256: String, size: Long, onProgress: (Float) -> Unit): String {
        val tunnelPort = when {
            AndroidVpn.state.value is app.ghostly.core.vpn.VpnState.Connected -> AndroidVpn.appPort
            app.ghostly.vpn.service.AndroidMihomo.state.value is app.ghostly.core.vpn.VpnState.Connected ->
                app.ghostly.vpn.service.AndroidMihomo.appPort
            else -> null
        }
        check(urls.isNotEmpty() && urls.all { it.startsWith("https://") })
        val target = updateTarget(sha256, size)
        return app.ghostly.core.update.downloadVerifiedTo(
            target, urls, sha256, size, onProgress, socksPort = tunnelPort,
        ).also {
            check(target.length() == size) { tr("Не удалось скачать обновление") }
        }
    }

    override fun clearDownloadedUpdate() {
        java.io.File(context.cacheDir, "updates").deleteRecursively()
    }

    /** The main screen is shown right now (set by MainActivity). */
    @Volatile
    var onScreen = false

    @Volatile
    var updateResumed = false

    override fun canAutoDownloadUpdate(): Boolean =
        updateAsset != null && onScreen && context.packageManager.canRequestPackageInstalls()

    override fun canAutoInstall(): Boolean = false

    // A later release must never replace bytes behind an already granted content URI.
    private fun updateTarget(digest: String, size: Long): java.io.File {
        val asset = checkNotNull(updateAsset) { tr("Не удалось скачать обновление") }
        check(size > 0 && digest.matches(Regex("[0-9a-f]{64}"))) { tr("Не удалось скачать обновление") }
        val file = java.io.File(context.cacheDir.canonicalFile, "updates/$digest/$asset")
        check(file.canonicalFile == file) { tr("Не удалось скачать обновление") }
        return file
    }

    @Suppress("DEPRECATION")
    private fun samePublisher(file: java.io.File, version: String): Boolean {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val local = pm.getPackageInfo(context.packageName, flags)
        val apk = pm.getPackageArchiveInfo(file.path, flags) ?: return false
        if (apk.packageName != context.packageName || apk.versionName != version) return false
        // This distribution has a single current signer. Key rotation needs a separate reviewed migration.
        if (Build.VERSION.SDK_INT >= 28) {
            val signer = local.signingInfo?.apkContentsSigners?.singleOrNull() ?: return false
            return apk.longVersionCode > local.longVersionCode && apk.signingInfo?.apkContentsSigners?.singleOrNull() == signer
        }
        val signer = local.signatures?.singleOrNull() ?: return false
        return apk.versionCode > local.versionCode && apk.signatures?.singleOrNull() == signer
    }

    override suspend fun installUpdate(path: String, offer: app.ghostly.core.update.UpdateOffer) {
        val file = updateTarget(offer.sha256, offer.size)
        val message = tr("Не удалось запустить установку")
        check(onScreen && updateResumed && offer.file == updateAsset && path == file.path) { message }
        check(file.isFile && file.length() == offer.size && file.setReadOnly()) { message }
        val hash = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                hash.update(buffer, 0, n)
            }
        }
        val actual = hash.digest().joinToString("") { "%02x".format(it) }
        check(actual == offer.sha256 && samePublisher(file, offer.version)) { message }
        check(onScreen && updateResumed) { message }
        val needsPermission = Build.VERSION.SDK_INT >= 26 && !context.packageManager.canRequestPackageInstalls()
        val intent = if (needsPermission) {
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        // Serialize the last visibility check and dispatch with MainActivity.onPause/onStop.
        withContext(Dispatchers.Main.immediate) {
            check(onScreen && updateResumed) { message }
            context.startActivity(intent)
        }
        if (needsPermission) {
            throw IllegalStateException(tr("Разрешите Ghostly устанавливать приложения и нажмите «Обновить» ещё раз"))
        }
    }

    override suspend fun installedApps(): List<AppEntry> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        pm.getInstalledApplications(0)
            .filter { it.packageName != context.packageName }
            .map { info ->
                AppEntry(
                    packageName = info.packageName,
                    label = info.loadLabel(pm).toString(),
                    isSystem = info.flags and ApplicationInfo.FLAG_SYSTEM != 0 && info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP == 0,
                )
            }
    }
}
