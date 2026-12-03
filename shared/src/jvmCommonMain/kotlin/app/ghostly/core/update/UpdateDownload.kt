package app.ghostly.core.update

import app.ghostly.i18n.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.security.MessageDigest

/**
 * Fetches a release file into [target] and returns its path only when its SHA-256 equals [sha256].
 *
 * - A file that is already there and intact is returned as it is: an install that did not go through
 *   must not cost another 70–180 MB (Android used to fetch the whole APK again on every attempt).
 * - A download that broke off continues from where it stopped. The unfinished part lives next to
 *   [target] under a name bound to [sha256], so a part of another release is never continued.
 * - Mirrors are tried in order; whatever they serve is checked against the same hash, and a part that
 *   does not add up to it is thrown away.
 */
suspend fun downloadVerifiedTo(
    target: File, urls: List<String>, sha256: String, size: Long, onProgress: (Float) -> Unit,
): String = downloadVerifiedTo(target, urls, sha256, size, onProgress, socksPort = null)

suspend fun downloadVerifiedTo(
    target: File, urls: List<String>, sha256: String, size: Long, onProgress: (Float) -> Unit,
    socksPort: Int?,
): String = withContext(Dispatchers.IO) {
    val want = sha256.trim().lowercase()
    ensureParentDirectory(target)
    if (target.isFile && (size <= 0 || target.length() == size) && sha256Of(target) == want) {
        onProgress(1f)
        return@withContext target.path
    }
    val part = File(target.path + "." + want.take(16) + ".part")
    // Parts of other releases (and the fixed "<file>.part" of older builds) are of no use any more.
    target.parentFile?.listFiles()?.forEach {
        if (it != part && it.name.startsWith(target.name + ".") && it.name.endsWith(".part")) it.delete()
    }
    var last: Exception? = null
    // Xray excludes its own Android package from the TUN to prevent recursion. App requests
    // need the authenticated loopback proxy explicitly, even while the system says VPN is on.
    val routes: List<Proxy?> = if (socksPort != null) {
        listOf(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort)), null)
    } else listOf(null)
    for (proxy in routes) for (url in urls) {
        try {
            try {
                fetchInto(part, url, want, size, onProgress, proxy)
            } catch (e: FileNotFoundException) {
                // Android may evict a cache directory while we await a response. A resumed part
                // can disappear too: retry this mirror once, recalculating its Range from disk.
                if (part.exists()) throw e
                fetchInto(part, url, want, size, onProgress, proxy)
            }
            target.delete()
            if (!part.renameTo(target)) throw IOException(tr("Не удалось сохранить файл обновления"))
            onProgress(1f)
            return@withContext target.path
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Next mirror: it continues the same part, and the result is verified against the same hash.
            last = if (e is FileNotFoundException) IOException(tr("Не удалось сохранить файл обновления"), e) else e
        }
    }
    throw last ?: IOException(tr("Не удалось скачать обновление"))
}

/**
 * Brings [part] up to the whole file from [url] (continuing what is already there) and checks the hash.
 * Returns normally only for a complete, matching file. A broken connection keeps the part for the next
 * try; anything that shows the part itself is wrong deletes it, so a bad part can never block updates.
 */
private fun fetchInto(part: File, url: String, want: String, size: Long, onProgress: (Float) -> Unit, proxy: Proxy?) {
    ensureParentDirectory(part)
    var have = if (part.isFile) part.length() else 0L
    if (size > 0 && have >= size) {
        // Everything arrived last time and only the rename is missing — or it is not our file at all.
        if (have == size && sha256Of(part) == want) return
        part.delete()
        have = 0L
    }
    val address = URI(url).toURL()
    val c = (if (proxy == null) address.openConnection() else address.openConnection(proxy)) as HttpURLConnection
    try {
        c.connectTimeout = 10_000
        c.readTimeout = 20_000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "GhostlyVPN-updater")
        // Offsets below are offsets in the file itself, never in a compressed stream.
        c.setRequestProperty("Accept-Encoding", "identity")
        if (have > 0) c.setRequestProperty("Range", "bytes=$have-")
        val code = c.responseCode
        val continued = have > 0 && code == HttpURLConnection.HTTP_PARTIAL
        if (continued && !c.getHeaderField("Content-Range").orEmpty().trim().startsWith("bytes $have-")) {
            part.delete()
            throw IOException("HTTP 206: unexpected Content-Range")
        }
        if (code == 416) part.delete()
        if (code !in 200..299 || (code == HttpURLConnection.HTTP_PARTIAL && !continued)) throw IOException("HTTP $code")
        // A server that ignores Range answers 200 with the whole file: start over.
        if (!continued) have = 0L
        val md = MessageDigest.getInstance("SHA-256")
        if (continued) digestFile(md, part)
        val body = c.contentLengthLong
        val total = if (size > 0) size else if (body > 0) have + body else 0L
        var done = have
        val resumeProgress = if (total > 0) (done.toFloat() / total).coerceIn(0f, 0.99f) else 0f
        if (resumeProgress > 0f) onProgress(resumeProgress)
        c.inputStream.use { input ->
            // mkdirs at the beginning of a download is too early: connecting can take seconds.
            ensureParentDirectory(part)
            if (continued && (!part.isFile || part.length() != have)) throw FileNotFoundException(part.path)
            FileOutputStream(part, continued).use { out ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    md.update(buf, 0, n)
                    done += n
                    // Also checks cancellation/network policy on slow or unknown-length transfers.
                    onProgress(if (total > 0) (done.toFloat() / total).coerceIn(0f, 0.99f) else 0f)
                }
            }
        }
        // A connection closed early does not always raise an error: count the bytes ourselves.
        if (total > 0 && done < total) throw IOException(tr("Не удалось скачать обновление"))
        // The streamed digest includes a resumed prefix. If that file was evicted before opening
        // the output stream, never mistake the downloaded suffix for the complete verified APK.
        if (part.length() != done) {
            part.delete()
            throw FileNotFoundException(part.path)
        }
        val got = md.digest().joinToString("") { "%02x".format(it) }
        if (got != want) {
            part.delete()
            throw IOException(tr("Контрольная сумма не совпала — файл повреждён или подменён, установка отменена"))
        }
    } finally {
        c.disconnect()
    }
}

private fun ensureParentDirectory(file: File) {
    val parent = file.parentFile ?: return
    if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
        throw IOException(tr("Не удалось сохранить файл обновления"))
    }
}

private fun digestFile(md: MessageDigest, file: File) {
    file.inputStream().use { input ->
        val buf = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
    }
}

private fun sha256Of(file: File): String = runCatching {
    val md = MessageDigest.getInstance("SHA-256")
    digestFile(md, file)
    md.digest().joinToString("") { "%02x".format(it) }
}.getOrDefault("")
