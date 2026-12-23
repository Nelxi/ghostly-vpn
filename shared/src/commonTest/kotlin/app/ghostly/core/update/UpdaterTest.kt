package app.ghostly.core.update

import app.ghostly.core.vpn.PlatformInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The background updater used to download the whole build and start the installer again every two
 * minutes for as long as the install did not happen (an Android app that is not on screen can't show the
 * installer at all): tens of gigabytes a day for one phone. These are the rules that bound it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UpdaterTest {

    private class FakePlatform : PlatformInfo {
        override val os = "Android"
        override val osVersion = "14"
        override val deviceModel = "Test"
        override val hwid = "0123456789abcdef"
        override val appVersion = "1.0.0"
        override val dataDir = ""
        override fun openUrl(url: String) {}
        override fun copyToClipboard(text: String) {}
        override fun readClipboard(): String? = null

        var onScreen = true
        var downloads = 0
        var downloadUrls = emptyList<String>()
        var launches = 0
        var cleanups = 0
        var download: suspend () -> Unit = {}
        var launch: () -> Unit = {}
        var browserUpdates = false
        var browserUrls = mutableListOf<String>()
        var browserFailure = false
        override val updateInBrowser: Boolean get() = browserUpdates

        override suspend fun openUpdateDownload(url: String) {
            check(!browserFailure) { "No browser available" }
            browserUrls += url
        }

        override suspend fun downloadVerified(urls: List<String>, sha256: String, size: Long, onProgress: (Float) -> Unit): String {
            downloads++
            downloadUrls = urls
            download()
            onProgress(0.5f)
            onProgress(1f)
            return "update.apk"
        }

        override fun canAutoInstall(): Boolean = onScreen

        override fun installUpdate(path: String) {
            launch()
            launches++
        }

        override fun clearDownloadedUpdate() { cleanups++ }
    }

    private class Rig {
        val platform = FakePlatform()
        var stored: InstallTry? = null
        var now = 1_800_000_000_000L
        var networkAllowed = true
        val updater = Updater(platform, lastTry = { stored }, saveTry = { stored = it }, nowMs = { now }, autoDownloadAllowed = { networkAllowed }) { false }
        val asset = "Ghostly-Android.apk"
        val manifest = ReleaseManifest("1.1.0", mapOf(asset to ReleaseFile(10, "a".repeat(64))))
        val offer = checkNotNull(updater.consider(asset, listOf(manifest)))

        /** One turn of the background loop, as GhostlyController does it. */
        suspend fun tick() {
            if (platform.canAutoInstall() && updater.mayAutoInstall(offer.version)) updater.install(offer, auto = true)
        }
    }

    private fun release(
        version: String = "1.1.0",
        file: String? = null,
        digest: String = "a".repeat(64),
        size: Long = 10,
    ) = ReleaseManifest(version, mapOf("Ghostly-Android.apk" to ReleaseFile(size, digest, file)))

    @Test
    fun browserUpdateRequiresTapAndNeverDownloadsOrStartsInstaller() = runTest {
        val rig = Rig()
        rig.platform.browserUpdates = true
        assertFalse(rig.updater.mayAutoInstall(rig.offer.version))
        assertFalse(rig.updater.mayAutoDownload(rig.offer.version))
        rig.updater.install(rig.offer, auto = true)
        assertTrue(rig.platform.browserUrls.isEmpty())
        rig.updater.install(rig.offer)
        assertEquals(1, rig.platform.browserUrls.size)
        assertTrue(rig.platform.browserUrls.single().endsWith("/dl/1.1.0/Ghostly-Android.apk"))
        assertEquals("https://ghostlyvpn.com/dl/1.1.0/Ghostly-Android.apk", rig.platform.browserUrls.single())
        assertEquals(0, rig.platform.downloads)
        assertEquals(0, rig.platform.launches)
        assertNull(rig.stored)
        assertEquals(UpdateStep.Idle, rig.updater.step.value)
    }

    @Test
    fun browserFailureIsVisibleAndManualRetryWorksWithoutInstaller() = runTest {
        val rig = Rig()
        rig.platform.browserUpdates = true
        rig.platform.browserFailure = true
        rig.updater.install(rig.offer)
        assertIs<UpdateStep.Failed>(rig.updater.step.value)
        rig.platform.browserFailure = false
        rig.updater.install(rig.offer)
        assertEquals(1, rig.platform.browserUrls.size)
        assertEquals(UpdateStep.Idle, rig.updater.step.value)
        assertEquals(0, rig.platform.downloads)
        assertEquals(0, rig.platform.launches)
    }

    @Test
    fun revokedBrowserOfferCannotOpenDownloadLink() = runTest {
        val rig = Rig()
        rig.platform.browserUpdates = true
        rig.updater.consider(rig.asset, listOf(release(digest = "b".repeat(64))), force = true)
        rig.updater.install(rig.offer)
        assertTrue(rig.platform.browserUrls.isEmpty())
    }

    @Test
    fun tiedReleasesChooseNewestFileInEitherOrderAndKeepOneMetadataRecord() {
        val stale = release(file = "1.0.5", digest = "b".repeat(64), size = 8)
        val current = release(file = "1.1.0")
        for (pair in listOf(listOf(stale, current), listOf(current, stale))) {
            val result = ManifestSelection().decide("Ghostly-Android.apk", pair)
            assertEquals(UpdateOffer("1.1.0", "Ghostly-Android.apk", "a".repeat(64), 10), assertIs<ManifestDecision.Accepted>(result).candidate)
        }
    }

    @Test
    fun versionedFilesMayBeReusedAndLegacyEntriesStillUseReleaseVersion() {
        val selector = ManifestSelection()
        val asset = "Ghostly-Android.apk"
        val first = assertIs<ManifestDecision.Accepted>(selector.decide(asset, listOf(release(size = 0))))
        val reused = release(version = "1.2.0", file = "1.1.0", digest = "A".repeat(64))
        val next = assertIs<ManifestDecision.Accepted>(selector.decide(asset, listOf(release(), reused)))
        assertEquals(first.candidate.copy(size = 10), next.candidate)
        val missing = ReleaseManifest("1.3.0")
        assertIs<ManifestDecision.Missing>(selector.decide(asset, listOf(reused, missing)))
        assertIs<ManifestDecision.Accepted>(ManifestSelection().decide(asset, listOf(missing, release(version = "1.3.0"))))
    }

    @Test
    fun conflictCannotBeClearedBySourceOrderManualCheckOrLossOfOneSource() {
        val good = release()
        val bad = release(digest = "f".repeat(64))
        val asset = "Ghostly-Android.apk"
        for (pair in listOf(listOf(bad, good), listOf(good, bad))) {
            val selector = ManifestSelection()
            assertIs<ManifestDecision.Conflict>(selector.decide(asset, pair))
            assertIs<ManifestDecision.Conflict>(selector.decide(asset, listOf(good)))
            assertIs<ManifestDecision.Conflict>(selector.decide(asset, listOf(release("1.0.5"))))
            assertIs<ManifestDecision.Accepted>(selector.decide(asset, listOf(good, good)))
            assertIs<ManifestDecision.Conflict>(selector.decide(asset, listOf(bad, bad)))
            assertIs<ManifestDecision.Accepted>(selector.decide(asset, listOf(release("1.2.0"))))
        }
        val rig = Rig()
        assertNull(rig.updater.consider(asset, listOf(good, bad), force = true))
        assertNull(rig.updater.offer.value)
        assertTrue(rig.updater.lastCheck.value.orEmpty().isNotBlank())
    }

    @Test
    fun invalidFutureAndContradictoryMetadataAreNotOffers() {
        val asset = "Ghostly-Android.apk"
        val invalid = listOf(release(file = "1.2.0"), release(size = -1), release(digest = "0"),
            release(digest = "g".repeat(64)), release(file = "0.1.0/other"), release(version = "1.1.0-extra"))
        for (entry in invalid) assertIs<ManifestDecision.Conflict>(ManifestSelection().decide(asset, listOf(entry)))
        for (other in listOf(release(size = 12), release("1.2.0", "1.1.0", digest = "b".repeat(64)))) {
            assertIs<ManifestDecision.Conflict>(ManifestSelection().decide(asset, listOf(release(), other)))
        }
    }

    @Test
    fun previousFileCannotBeDowngradedOrLaunchedAfterRevocation() = runTest {
        val rig = Rig()
        val current = release("1.2.0")
        val offer = checkNotNull(rig.updater.consider(rig.asset, listOf(current)))
        rig.updater.install(rig.offer)
        assertEquals(0, rig.platform.downloads)
        assertNull(rig.updater.consider(rig.asset, listOf(rig.manifest), force = true))
        rig.updater.install(offer, auto = true)
        assertEquals(0, rig.platform.downloads)
        assertNull(Updater(FakePlatform()) { false }.consider(rig.asset, listOf(release("1.0.0")), force = true))
    }

    @Test
    fun conflictDuringDownloadStopsHandOverEvenWhenForceIsTrue() = runTest {
        val rig = Rig()
        val gate = CompletableDeferred<Unit>()
        rig.platform.download = { gate.await() }
        val job = launch { rig.updater.install(rig.offer) }
        runCurrent()
        assertEquals(1, rig.platform.downloads)
        assertNull(rig.updater.consider(rig.asset, listOf(rig.manifest, release(digest = "f".repeat(64))), true))
        gate.complete(Unit)
        job.join()
        assertNull(rig.stored)
        assertEquals(0, rig.platform.launches)
        assertEquals(UpdateStep.Idle, rig.updater.step.value)
    }

    private val hour = 3600_000L

    @Test
    fun anIndependentVersionedMirrorComesBeforeAliasesOfTheBlockedSite() = runTest {
        val r = Rig()
        r.updater.install(r.offer)
        assertEquals(listOf(
            "https://ghostlyvpn.com/dl/1.1.0/Ghostly-Android.apk",
            "https://github.com/Nelxi/ghostly-vpn/releases/download/v1.1.0/Ghostly-Android.apk",
        ), r.platform.downloadUrls.take(2))
    }

    @Test
    fun cleanupCannotDeleteAnActiveDownloadOrPreparedInstaller() = runTest {
        val r = Rig()
        r.updater.clearObsoleteDownload()
        assertEquals(1, r.platform.cleanups)
        val ready = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        r.platform.download = { ready.complete(Unit); proceed.await() }
        val job = launch { r.updater.install(r.offer) }
        ready.await()
        r.updater.clearObsoleteDownload()
        assertEquals(1, r.platform.cleanups)
        proceed.complete(Unit)
        job.join()
        r.updater.clearObsoleteDownload()
        assertEquals(1, r.platform.cleanups)
        assertEquals(1, r.platform.launches)
    }

    @Test
    fun cleanupPreservesAnInstallerHandedOverInAPreviousRun() = runTest {
        val r = Rig()
        r.stored = InstallTry("1.1.0", 1, r.now)
        r.updater.clearObsoleteDownload()
        assertEquals(0, r.platform.cleanups)
        r.stored = InstallTry("1.0.0", 1, r.now)
        r.updater.clearObsoleteDownload()
        assertEquals(1, r.platform.cleanups)
    }

    @Test
    fun cellularWaitsButManualDownloadStillWorks() = runTest {
        val r = Rig()
        r.networkAllowed = false
        r.tick()
        assertEquals(0, r.platform.downloads)
        r.updater.install(r.offer)
        assertEquals(1, r.platform.launches)
    }

    @Test
    fun pauseKeepsTheOfferFromAutomaticallyRestartingAndManualTapResumes() = runTest {
        val r = Rig()
        r.platform.download = { r.updater.pauseDownload() }
        try { r.tick() } catch (_: kotlinx.coroutines.CancellationException) { }
        assertEquals(0, r.platform.launches)
        assertEquals(UpdateStep.Idle, r.updater.step.value)
        assertFalse(r.updater.mayAutoDownload(r.offer.version))
        assertFalse(r.updater.gaveUp(r.offer.version))
        r.platform.download = {}
        r.updater.install(r.offer)
        assertEquals(1, r.platform.launches)
    }

    @Test
    fun automaticNetworkPolicyTreatsUnknownMobileNetworksConservatively() {
        val mobile = app.ghostly.core.vpn.NetType.CELLULAR
        val unknown = app.ghostly.core.vpn.NetType.UNKNOWN
        assertFalse(Updater.autoNetworkAllowed(false, true, mobile))
        assertFalse(Updater.autoNetworkAllowed(false, true, unknown))
        assertTrue(Updater.autoNetworkAllowed(false, true, app.ghostly.core.vpn.NetType.WIFI))
        assertTrue(Updater.autoNetworkAllowed(false, true, app.ghostly.core.vpn.NetType.ETHERNET))
        assertTrue(Updater.autoNetworkAllowed(false, false, mobile))
        assertTrue(Updater.autoNetworkAllowed(true, true, unknown))
    }

    @Test
    fun losingWifiPausesWithoutConsumingFailureRetries() = runTest {
        val r = Rig()
        r.platform.download = { r.networkAllowed = false }
        try { r.tick() } catch (_: kotlinx.coroutines.CancellationException) { }
        assertEquals(0, r.platform.launches)
        assertEquals(UpdateStep.Idle, r.updater.step.value)
        assertFalse(r.updater.gaveUp(r.offer.version))
        r.networkAllowed = true
        r.platform.download = {}
        r.tick()
        assertEquals(1, r.platform.launches)
    }

    @Test
    fun olderManifestsRemainReadableAndPlatformNotesAreOptional() {
        val old = app.ghostly.core.JsonX.decodeFromString(ReleaseManifest.serializer(), """{"version":"1.2.0","files":{"Ghostly-Android.apk":{"sha256":"abc","version":"1.1.0"}}}""")
        assertEquals("1.1.0", old.files.getValue("Ghostly-Android.apk").version)
        assertTrue(old.files.getValue("Ghostly-Android.apk").notes.isEmpty())
        val fresh = app.ghostly.core.JsonX.decodeFromString(ReleaseManifest.serializer(), """{"version":"1.2.0","files":{"Ghostly-Android.apk":{"sha256":"abc","notes":["Faster scene"]}}}""")
        assertEquals(listOf("Faster scene"), fresh.files.getValue("Ghostly-Android.apk").notes)
    }

    @Test
    fun aVersionIsHandedOverOnceAndThenLeftAlone() = runTest {
        val r = Rig()
        r.tick()
        assertEquals(1, r.platform.launches)
        assertEquals(InstallTry("1.1.0", 1, r.now), r.stored)
        // The old loop: every two minutes, for hours.
        repeat(200) {
            r.now += 2 * 60_000L
            r.tick()
        }
        // 400 minutes later: the first one plus one more after the six-hour gap.
        assertEquals(2, r.platform.launches)
        assertEquals(2, r.platform.downloads)
    }

    @Test
    fun threeTriesPerVersionAndNoMore() = runTest {
        val r = Rig()
        repeat(10) {
            r.tick()
            r.now += 7 * hour
        }
        assertEquals(Updater.AUTO_TRIES, r.platform.launches)
        r.now += 365 * 24 * hour
        assertFalse(r.updater.mayAutoInstall("1.1.0"))
        // The next release starts from zero.
        assertTrue(r.updater.mayAutoInstall("1.1.1"))
    }

    @Test
    fun theButtonAlwaysWorksAndIsNotCountedAsATry() = runTest {
        val r = Rig()
        r.stored = InstallTry("1.1.0", Updater.AUTO_TRIES, r.now)
        r.now += hour
        r.updater.install(r.offer)
        assertEquals(1, r.platform.launches)
        assertEquals(InstallTry("1.1.0", Updater.AUTO_TRIES, r.now), r.stored)
    }

    @Test
    fun afterATapTheBackgroundUpdaterWaitsToo() = runTest {
        val r = Rig()
        r.updater.install(r.offer)
        assertEquals(InstallTry("1.1.0", 0, r.now), r.stored)
        r.now += 2 * 60_000L
        r.tick()
        assertEquals(1, r.platform.launches)
        r.now += 6 * hour
        r.tick()
        assertEquals(2, r.platform.launches)
    }

    @Test
    fun anAppThatLeftTheScreenKeepsTheFileAndInstallsWhenItIsBack() = runTest {
        val r = Rig()
        r.platform.download = { r.platform.onScreen = false }
        r.tick()
        assertEquals(1, r.platform.downloads)
        assertEquals(0, r.platform.launches)
        assertNull(r.stored)
        assertEquals(UpdateStep.Idle, r.updater.step.value)
        // Not on screen: the loop does not even start a download.
        r.platform.download = {}
        r.now += 2 * 60_000L
        r.tick()
        assertEquals(1, r.platform.downloads)
        // Opened again.
        r.platform.onScreen = true
        r.tick()
        assertEquals(1, r.platform.launches)
        assertEquals(1, r.stored?.count)
    }

    @Test
    fun anInstallerThatDidNotStartIsNotATry() = runTest {
        val r = Rig()
        r.platform.launch = { throw IllegalStateException("no permission yet") }
        r.tick()
        assertEquals(0, r.platform.launches)
        assertNull(r.stored)
        assertEquals("no permission yet", assertIs<UpdateStep.Failed>(r.updater.step.value).message)
        assertTrue(r.updater.mayAutoInstall("1.1.0"))
    }

    @Test
    fun twoFailedDownloadsStopTheBackgroundUpdaterForThisRun() = runTest {
        val r = Rig()
        r.platform.download = { throw RuntimeException("HTTP 502") }
        repeat(5) { r.tick() }
        assertEquals(2, r.platform.downloads)
        assertTrue(r.updater.gaveUp("1.1.0"))
        assertIs<UpdateStep.Failed>(r.updater.step.value)
        // A tap still tries.
        r.platform.download = {}
        r.updater.install(r.offer)
        assertEquals(1, r.platform.launches)
    }

    @Test
    fun aSecondRequestDoesNotStartASecondDownload() = runTest {
        val r = Rig()
        val gate = CompletableDeferred<Unit>()
        r.platform.download = { gate.await() }
        val first = launch { r.updater.install(r.offer, auto = true) }
        runCurrent()
        assertIs<UpdateStep.Downloading>(r.updater.step.value)
        r.updater.install(r.offer)
        assertEquals(1, r.platform.downloads)
        gate.complete(Unit)
        first.join()
        assertEquals(1, r.platform.launches)
        assertEquals(UpdateStep.Idle, r.updater.step.value)
    }

    @Test
    fun theRuleItself() {
        val t = 1_800_000_000_000L
        assertTrue(Updater.autoAllowed("2.0.0", null, t))
        assertTrue(Updater.autoAllowed("2.0.0", InstallTry("1.9.0", 3, t), t))
        assertFalse(Updater.autoAllowed("2.0.0", InstallTry("2.0.0", 1, t), t))
        assertFalse(Updater.autoAllowed("2.0.0", InstallTry("2.0.0", 1, t), t + Updater.AUTO_GAP_MS - 1))
        assertTrue(Updater.autoAllowed("2.0.0", InstallTry("2.0.0", 1, t), t + Updater.AUTO_GAP_MS))
        assertFalse(Updater.autoAllowed("2.0.0", InstallTry("2.0.0", Updater.AUTO_TRIES, t), t + 100 * Updater.AUTO_GAP_MS))
        // A clock that went back does not lock the update out.
        assertTrue(Updater.autoAllowed("2.0.0", InstallTry("2.0.0", 1, t), t - 1))
    }
}
