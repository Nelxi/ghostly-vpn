package app.ghostly.core.update

import app.ghostly.core.update.Updater.Companion.compareVersions

/** Both endpoints serve one publisher's manifest. Source order is not a tie-breaker for identity. */
internal sealed interface ManifestDecision {
    data class Accepted(val candidate: UpdateOffer) : ManifestDecision
    data class Missing(val release: String) : ManifestDecision
    data object Conflict : ManifestDecision
}

/** One updater for one platform asset; all accesses are serialized by Updater. */
internal class ManifestSelection {
    private var highest: UpdateOffer? = null
    private var disputed: String? = null

    fun decide(asset: String, manifests: List<ReleaseManifest>): ManifestDecision {
        // Same numeric release format and per-file upper bound as tools/release/mirror-dl.py.
        if (manifests.any { !validVersion(it.version) }) return ManifestDecision.Conflict
        val latest = manifests.maxWith { a, b -> compareVersions(a.version, b.version) }.version
        val builds = manifests.mapNotNull { manifest ->
            val file = manifest.files[asset] ?: return@mapNotNull null
            val version = file.version ?: manifest.version
            if (!validVersion(version) || compareVersions(version, manifest.version) > 0 ||
                file.size < 0 || !digest.matches(file.sha256)
            ) return ManifestDecision.Conflict
            manifest.version to UpdateOffer(version, asset, file.sha256.lowercase(), file.size, file.notes)
        }
        // Never fall back to an older release when the current release omits this platform.
        val selected = builds.filter { it.first == latest }.map { it.second }
            .maxWithOrNull { a, b -> compareVersions(a.version, b.version) }
            ?: return ManifestDecision.Missing(latest)
        val version = selected.version
        if (disputed?.let { compareVersions(version, it) < 0 } == true) return ManifestDecision.Conflict
        val seen = builds.map { it.second } + listOfNotNull(highest)
        if (seen.any { compareVersions(it.version, version) > 0 }) return ManifestDecision.Conflict

        val same = seen.filter { it.version == version }
        val sizes = same.map { it.size }.filter { it > 0 }.distinct()
        if (same.any { it.sha256 != selected.sha256 } || sizes.size > 1) {
            disputed = version
            return ManifestDecision.Conflict
        }
        // A disappearing endpoint must not clear a conflict. Require agreement or a newer build.
        if (version == disputed && builds.count { it.second.version == version } < 2) {
            return ManifestDecision.Conflict
        }
        disputed = null
        val result = selected.copy(size = sizes.singleOrNull() ?: 0L)
        highest = result
        return ManifestDecision.Accepted(result)
    }

    private fun validVersion(version: String): Boolean {
        val parts = version.split('.')
        return parts.size == 3 && parts.all { part ->
            val number = part.toIntOrNull()
            number != null && number >= 0 && number.toString() == part
        }
    }

    private val digest = Regex("[0-9a-fA-F]{64}")
}
