package com.hinoesean.lk21

import android.util.Base64
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Abyss / Hydrax embed extractor, written for this provider.
 *
 * The embed page carries a base64 `datas` blob. Decoded, it is JSON whose
 * `media` field is AES-CTR encrypted with a key derived from
 * md5("user_id:slug:md5_id"); the plaintext lists the mp4 sources.
 * Two source layouts exist:
 *  - current: a direct file URL whose first 64 KiB are AES-CTR encrypted
 *    with md5(file name) as key, so the bytes must be decrypted on the fly;
 *  - legacy: no direct URL, the file is fetched in 2 MiB chunks from a
 *    "sora" endpoint addressed by an encrypted path token.
 * Both are served to the player through a tiny loopback HTTP proxy that
 * honours Range requests (seeking) and decrypts/stitches as needed.
 * The built-in CloudStream extractors do not handle this host, which is
 * why the HYDRAX server previously produced no link at all.
 */
object AbyssPlayer {
    private const val UA =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private const val ENCRYPTED_HEAD = 65_536L
    private const val LEGACY_CHUNK = 2L * 1024 * 1024

    fun isAbyssHost(host: String): Boolean {
        val h = host.lowercase()
        return h.contains("abyss") || h.contains("hydrax") ||
            h == "short.icu" || h == "short.ink"
    }

    private data class Source(
        val label: String,
        val quality: Int,
        val size: Long,
        val json: JSONObject,
    )

    suspend fun extract(
        label: String,
        url: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        emit: (ExtractorLink) -> Unit,
    ): Boolean {
        val page = app.get(
            url,
            referer = referer,
            headers = mapOf("User-Agent" to UA),
            timeout = 15L,
        )
        val datas = Regex("""datas\s*=\s*"([^"]+)"""").find(page.text)
            ?.groupValues?.get(1) ?: return false
        val info = JSONObject(String(decode64(datas), Charsets.ISO_8859_1))
        emitSubtitles(info, subtitleCallback)

        val mediaCipherKey = md5Hex(
            "${info.optString("user_id")}:${info.optString("slug")}:${info.optString("md5_id")}"
        ).toByteArray(Charsets.UTF_8)
        val media = JSONObject(
            String(
                aesCtr(mediaCipherKey, info.optString("media").toByteArray(Charsets.ISO_8859_1)),
                Charsets.UTF_8,
            )
        )
        val mp4 = media.optJSONObject("mp4") ?: return false
        val rawSources = mp4.optJSONArray("sources") ?: return false
        val playerOrigin = runCatching {
            URI(page.url).let { "${it.scheme}://${it.host}" }
        }.getOrNull() ?: "https://abyssplayer.com"

        val usable = (0 until rawSources.length())
            .mapNotNull { rawSources.optJSONObject(it) }
            .filter { it.optBoolean("status", true) }
            .filterNot { it.optString("codec").equals("av1", true) }
            .map { json ->
                val text = json.optString("label").ifBlank { json.optString("type") }
                Source(text, qualityOf(text), json.optLong("size", -1L), json)
            }
            // Legacy keeps the first entry per label, so the largest file
            // of each quality must sort first.
            .sortedWith(
                compareByDescending<Source> { it.quality }
                    .thenByDescending { it.size }
            )

        var found = false
        val seenLabels = mutableSetOf<String>()
        for (source in usable) {
            val path = source.json.optString("path")
            val localUrl = if (path.isNotBlank()) {
                val fileUrl = source.json.optString("url").trimEnd('/') + "/" + path.trimStart('/')
                if (!fileUrl.startsWith("http")) continue
                val fileKey = md5Hex(path.substringAfterLast('/')).toByteArray(Charsets.UTF_8)
                AbyssProxy.register(
                    AbyssProxy.HeadEncrypted(
                        url = fileUrl,
                        size = source.size,
                        key = fileKey,
                        headers = mapOf(
                            "User-Agent" to UA,
                            "Referer" to "$playerOrigin/",
                            "Origin" to playerOrigin,
                        ),
                    )
                )
            } else {
                // Legacy layout: one entry per quality, keep the largest.
                if (!seenLabels.add(source.label.lowercase())) continue
                legacyUrl(info, mp4, media.optJSONArray("services"), source) ?: continue
            }
            // Server label may already carry the quality ("hydrax 1080p");
            // append the source label only when it is not already there,
            // so the name never shows the quality twice.
            val serverLabel = label.trim()
            val displayName = if (
                source.label.isBlank() ||
                serverLabel.contains(source.label, ignoreCase = true)
            ) {
                "LK21 $serverLabel".trim()
            } else {
                "LK21 $serverLabel ${source.label}".trim()
            }
            emit(
                newExtractorLink(
                    "LK21",
                    displayName,
                    localUrl,
                    ExtractorLinkType.VIDEO,
                ) {
                    quality = source.quality
                }
            )
            found = true
        }
        return found
    }

    private fun emitSubtitles(info: JSONObject, subtitleCallback: (SubtitleFile) -> Unit) {
        val md5Id = info.optString("md5_id").ifBlank { return }
        val subs = info.optJSONObject("config")?.optJSONArray("subtitles") ?: return
        val seen = mutableSetOf<String>()
        for (i in 0 until subs.length()) {
            val sub = subs.optJSONObject(i) ?: continue
            val slug = sub.optString("slug").trim('/').ifBlank { continue }
            val type = sub.optString("type", "srt").trim('.', '/').ifBlank { "srt" }
            val lang = when (sub.optString("lang", "id").lowercase()) {
                "id", "ind", "indonesian", "indonesia" -> "Indonesian"
                "en", "eng", "english" -> "English"
                "ms", "may", "malay" -> "Malay"
                else -> sub.optString("lang", "id")
            }
            val url = "https://cdn.iamcdn.net/subtitle/$md5Id/$slug.$type"
            if (seen.add(url)) subtitleCallback(SubtitleFile(lang, url))
        }
    }

    private fun legacyUrl(
        info: JSONObject,
        mp4: JSONObject,
        services: JSONArray?,
        source: Source,
    ): String? {
        val size = source.size.takeIf { it > 0 } ?: return null
        val domainsArray = mp4.optJSONArray("domains") ?: return null
        val domains = (0 until domainsArray.length())
            .map { domainsArray.optString(it) }
            .filter { it.isNotBlank() }
        if (domains.isEmpty()) return null
        val sub = source.json.optString("sub")
        val homeDomain = domains.firstOrNull { sub.isNotBlank() && it.contains(sub) }
            ?: domains[(size % domains.size).toInt()]
        val chunk = minOf(size, LEGACY_CHUNK)
        val plainPath = "/mp4/${info.optString("md5_id")}/${source.json.opt("res_id")}/$size/$chunk"
        // Key is md5 of the size's decimal digits taken as raw byte values.
        val sizeDigits = size.toString()
        val key = md5Hex(ByteArray(sizeDigits.length) { (sizeDigits[it] - '0').toByte() })
            .toByteArray(Charsets.UTF_8)

        val serviceNames = services?.let { array ->
            (0 until array.length()).map { array.optString(it).trim().lowercase() }
        }.orEmpty().filter { it.isNotBlank() }.distinct()
        val firstLabel = homeDomain.substringBefore('.')
        val suffix = homeDomain.substringAfter('.', "")
        val canRotate = serviceNames.size >= 2 && suffix.isNotBlank() && firstLabel in serviceNames

        return AbyssProxy.register(
            AbyssProxy.Chunked(
                size = size,
                chunkSize = chunk,
                headers = mapOf(
                    "User-Agent" to UA,
                    "Referer" to "https://abyssplayer.com/",
                    "Origin" to "https://abyssplayer.com",
                ),
                candidateUrls = { index ->
                    val token = encode64Twice(aesCtr(key, "$plainPath/$index".toByteArray(Charsets.UTF_8)))
                    val rotated = if (canRotate) {
                        val start = serviceNames.indexOf(firstLabel)
                        (0 until minOf(3, serviceNames.size)).map { step ->
                            serviceNames[((start + index + step) % serviceNames.size).toInt()] + "." + suffix
                        }
                    } else {
                        emptyList()
                    }
                    (rotated + homeDomain).distinct().map { "https://$it/sora/$size/$token" }
                },
            )
        )
    }

    private fun qualityOf(text: String): Int =
        Regex("""(2160|1440|1080|720|480|360|240)""").find(text)
            ?.groupValues?.get(1)?.toIntOrNull() ?: Qualities.Unknown.value

    internal fun md5Hex(text: String): String = md5Hex(text.toByteArray(Charsets.UTF_8))

    internal fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    internal fun aesCtr(key: ByteArray, data: ByteArray): ByteArray =
        Cipher.getInstance("AES/CTR/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(key.copyOf(16)))
            doFinal(data)
        }

    private fun decode64(text: String): ByteArray {
        val normalized = text.replace('-', '+').replace('_', '/')
            .filter { !it.isWhitespace() }
        val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
        return Base64.decode(padded, Base64.DEFAULT)
    }

    private fun encode64Twice(bytes: ByteArray): String {
        val once = Base64.encodeToString(bytes, Base64.NO_WRAP).trimEnd('=')
        return Base64.encodeToString(once.toByteArray(Charsets.UTF_8), Base64.NO_WRAP).trimEnd('=')
    }
}

/**
 * Loopback proxy for Abyss files: decrypts the encrypted head of current
 * files and stitches legacy chunk files, always honouring Range so the
 * player can seek. Entries are evicted oldest-first past a small cap.
 *
 * Range handling notes (seek used to fail with ERROR_CODE_IO_BAD_HTTP_STATUS
 * while plain playback worked):
 *  - Suffix ranges ("bytes=-500", used to probe the mp4 tail) were parsed
 *    as start=0/end=500, and open-ended ranges were forwarded upstream
 *    verbatim in one huge request. Some Abyss CDN edges reject or cap
 *    such requests (403/416) even though "bytes=0-" plays fine, and the
 *    error status was forwarded straight to ExoPlayer.
 *  - When upstream ignored Range and returned 200 with the whole file,
 *    the proxy still claimed 206 starting at the seek offset while
 *    streaming from byte 0, with a Content-Range running past EOF.
 * Fixes: parse suffix/open/bounded ranges properly and clamp to the file
 * size, fetch upstream in bounded windows, verify the actual
 * Content-Range of every 206, skip bytes when upstream answers 200, and
 * if a ranged request is refused (400/403/416) fall back once to a plain
 * GET and skip to the offset. Client responses are always a consistent
 * 200/206 with Content-Length, Content-Range and Accept-Ranges.
 * v4: unknown sizes are probed (HEAD, bytes=0-0, plain-GET headers) so
 * suffix ranges resolve even when HEAD/ranged probes are refused; the
 * upstream total overrides a disagreeing JSON size (open ranges extend
 * or clamp, suffix ranges restart against the real total); a 416 at or
 * past the real EOF no longer triggers a whole-file plain-GET fallback.
 */
internal object AbyssProxy {
    class HeadEncrypted(
        val url: String,
        val size: Long,
        val key: ByteArray,
        val headers: Map<String, String>,
    )

    class Chunked(
        val size: Long,
        val chunkSize: Long,
        val headers: Map<String, String>,
        val candidateUrls: (index: Long) -> List<String>,
    )

    /** Parsed client Range: start==null means suffix range of [end] bytes. */
    private class ByteRange(val start: Long?, val end: Long?)

    private class ResolvedRange(val start: Long, val end: Long)

    private class Window(
        val response: Response,
        /** Bytes to discard from the body before the wanted offset. */
        val skip: Long,
        val total: Long?,
        /** True when this is a plain-GET fallback covering the rest. */
        val fullStream: Boolean,
    )

    private class FetchResult(
        val window: Window?,
        val errorCode: Int,
        val total: Long?,
    )

    private const val MAX_ENTRIES = 96
    private const val WINDOW = 8L * 1024 * 1024
    private val lock = Any()
    private val headEntries = LinkedHashMap<String, HeadEncrypted>()
    private val chunkEntries = LinkedHashMap<String, Chunked>()
    private val pool = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "lk21-abyss-proxy").apply { isDaemon = true }
    }

    @Volatile
    private var server: ServerSocket? = null

    fun register(entry: HeadEncrypted): String {
        val id = newId()
        synchronized(lock) {
            headEntries[id] = entry
            trim(headEntries)
        }
        return "http://127.0.0.1:${port()}/$id.mp4"
    }

    fun register(entry: Chunked): String {
        val id = newId()
        synchronized(lock) {
            chunkEntries[id] = entry
            trim(chunkEntries)
        }
        return "http://127.0.0.1:${port()}/$id.mp4"
    }

    private fun newId(): String = UUID.randomUUID().toString().replace("-", "")

    private fun trim(map: LinkedHashMap<String, *>) {
        while (map.size > MAX_ENTRIES) {
            val eldest = map.keys.firstOrNull() ?: break
            map.remove(eldest)
        }
    }

    @Synchronized
    private fun port(): Int {
        server?.takeIf { !it.isClosed }?.let { return it.localPort }
        val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        server = socket
        pool.execute {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                pool.execute {
                    runCatching { handle(client) }
                    runCatching { client.close() }
                }
            }
        }
        return socket.localPort
    }

    private fun handle(client: Socket) {
        client.soTimeout = 30_000
        client.tcpNoDelay = true
        val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.ISO_8859_1))
        val requestLine = reader.readLine() ?: return
        val headers = generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }
            .associate {
                it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim()
            }
        val parts = requestLine.split(' ')
        val method = parts.getOrElse(0) { "GET" }
        val path = parts.getOrElse(1) { "/" }
        val id = path.trim('/').substringBefore('.').substringBefore('?')
        val range = parseRange(headers["range"])
        val out = client.getOutputStream()

        val chunked = synchronized(lock) { chunkEntries[id] }
        if (chunked != null) {
            serveChunked(chunked, method, range, out)
            out.flush()
            return
        }
        val head = synchronized(lock) { headEntries[id] }
        if (head == null) {
            respond(out, 404, "Not Found", 0, null, null)
            out.flush()
            return
        }
        serveHeadEncrypted(head, method, range, out)
        out.flush()
    }

    /** Single-range parser; malformed or multi-range headers are ignored. */
    private fun parseRange(header: String?): ByteRange? {
        val value = header?.trim() ?: return null
        val match = Regex("""bytes=(\d*)-(\d*)""").matchEntire(value) ?: return null
        val first = match.groupValues[1]
        val second = match.groupValues[2]
        if (first.isEmpty() && second.isEmpty()) return null
        return if (first.isEmpty()) {
            ByteRange(null, second.toLongOrNull() ?: return null)
        } else {
            ByteRange(first.toLongOrNull() ?: return null, second.toLongOrNull())
        }
    }

    /**
     * Resolve against a known total. Returns null when the range is not
     * satisfiable. With total==null only non-suffix ranges resolve, with
     * end clamped later once the total is known.
     */
    private fun resolve(range: ByteRange?, total: Long?): ResolvedRange? {
        if (range == null) {
            return ResolvedRange(0L, if (total != null) total - 1 else Long.MAX_VALUE / 4)
        }
        if (range.start == null) {
            val suffix = range.end ?: return null
            if (total == null || suffix <= 0L) return null
            return ResolvedRange(maxOf(0L, total - suffix), total - 1)
        }
        val start = range.start ?: return null
        if (total != null && start >= total) return null
        var end = range.end ?: (if (total != null) total - 1 else Long.MAX_VALUE / 4)
        if (total != null) end = minOf(end, total - 1)
        if (end < start) return null
        return ResolvedRange(start, end)
    }

    private fun upstreamRequest(
        url: String,
        headers: Map<String, String>,
        rangeHeader: String?,
        headOnly: Boolean = false,
    ): Request = Request.Builder().url(url).apply {
        headers.forEach { (key, value) -> header(key, value) }
        header("Accept", "*/*")
        // Ranges must address the raw file bytes, never a gzip variant.
        header("Accept-Encoding", "identity")
        if (rangeHeader != null) header("Range", rangeHeader)
        if (headOnly) head()
    }.build()

    /** Total from a response: Content-Range total, else 200 Content-Length. */
    private fun totalOf(response: Response): Long? {
        response.header("Content-Range")?.substringAfterLast('/')
            ?.toLongOrNull()?.takeIf { it > 0 }?.let { return it }
        if (response.code == 200) {
            (response.body?.contentLength() ?: -1L).takeIf { it > 0 }?.let { return it }
        }
        return null
    }

    /**
     * Probe the file size upstream: HEAD, then bytes=0-0, then a plain
     * GET whose headers alone carry Content-Length (some CDN edges
     * refuse HEAD and ranged requests but answer plain GET; without
     * this, a suffix range against an unknown size ended in 416 even
     * though the file itself was playable).
     */
    private fun probeTotal(entry: HeadEncrypted): Long? {
        // (Range header, HEAD?) attempts, cheapest first.
        val attempts = listOf<Pair<String?, Boolean>>(
            null to true,
            "bytes=0-0" to false,
            null to false,
        )
        for ((rangeHeader, headOnly) in attempts) {
            val total = runCatching {
                app.baseClient.newCall(
                    upstreamRequest(entry.url, entry.headers, rangeHeader, headOnly)
                ).execute().use { response ->
                    if (response.isSuccessful) totalOf(response) else null
                }
            }.getOrNull()
            if (total != null) return total
        }
        return null
    }

    /**
     * Fetch upstream bytes starting at [start] (window ends at [end]).
     * A 206 is checked against its real Content-Range; a 200 means the
     * range was ignored, so the caller skips to the offset. Refused
     * ranged requests (400/403/416) retry once as a plain GET.
     */
    private fun fetchWindow(
        entry: HeadEncrypted,
        start: Long,
        end: Long,
        fullFallbackOn416: Boolean = true,
    ): FetchResult {
        val ranged = runCatching {
            app.baseClient.newCall(
                upstreamRequest(entry.url, entry.headers, "bytes=$start-$end")
            ).execute()
        }.getOrElse { return FetchResult(null, 502, null) }
        when {
            ranged.code == 206 -> {
                val actualStart = ranged.header("Content-Range")
                    ?.substringAfter("bytes ", "")?.substringBefore('-')
                    ?.toLongOrNull()
                if (actualStart == null || actualStart > start) {
                    val total = totalOf(ranged)
                    ranged.close()
                    return fetchFull(entry, start, total)
                }
                return FetchResult(
                    Window(ranged, start - actualStart, totalOf(ranged), false),
                    206,
                    totalOf(ranged),
                )
            }
            ranged.code == 200 -> {
                return FetchResult(
                    Window(ranged, start, totalOf(ranged), true),
                    200,
                    totalOf(ranged),
                )
            }
            ranged.code == 400 || ranged.code == 403 || ranged.code == 416 -> {
                val total = totalOf(ranged)
                ranged.close()
                // A 416 at/past the real EOF is final, not a refused
                // range: falling back to a plain GET would download the
                // whole file just to skip past its end. Same once bytes
                // are already flowing to the player (EOF discovery).
                if (ranged.code == 416 &&
                    ((total != null && start >= total) || !fullFallbackOn416)
                ) {
                    return FetchResult(null, 416, total)
                }
                return fetchFull(entry, start, total)
            }
            else -> {
                val total = totalOf(ranged)
                val code = ranged.code
                ranged.close()
                return FetchResult(null, code, total)
            }
        }
    }

    /** Plain GET fallback: stream the whole file, caller skips to offset. */
    private fun fetchFull(
        entry: HeadEncrypted,
        start: Long,
        knownTotal: Long?,
    ): FetchResult {
        val response = runCatching {
            app.baseClient.newCall(
                upstreamRequest(entry.url, entry.headers, null)
            ).execute()
        }.getOrElse { return FetchResult(null, 502, knownTotal) }
        if (!response.isSuccessful) {
            val code = response.code
            val total = totalOf(response) ?: knownTotal
            response.close()
            return FetchResult(null, code, total)
        }
        val actualStart = if (response.code == 206) {
            response.header("Content-Range")
                ?.substringAfter("bytes ", "")?.substringBefore('-')
                ?.toLongOrNull() ?: 0L
        } else {
            0L
        }
        if (actualStart > start) {
            val total = totalOf(response) ?: knownTotal
            response.close()
            return FetchResult(null, 502, total)
        }
        val total = totalOf(response) ?: knownTotal
        return FetchResult(
            Window(response, start - actualStart, total, true),
            response.code,
            total,
        )
    }

    private fun serveHeadEncrypted(
        entry: HeadEncrypted,
        method: String,
        range: ByteRange?,
        out: OutputStream,
        knownTotal: Long? = null,
    ) {
        var total = knownTotal ?: entry.size.takeIf { it > 0 }
        // Unknown size: probe before answering, so suffix ranges resolve
        // and Content-Length/Content-Range carry the real total instead
        // of an open-ended guess. HEAD always verifies, since the size
        // in the source JSON can disagree with the actual file.
        if (total == null || method.equals("HEAD", true)) {
            total = probeTotal(entry) ?: total
        }
        val resolved = resolve(range, total)
        if (resolved == null) {
            if (total != null) {
                respond(out, 416, "Range Not Satisfiable", 0, "bytes */$total", null)
            } else {
                respond(out, 416, "Range Not Satisfiable", 0, null, null)
            }
            return
        }
        val start = resolved.start
        var end = resolved.end
        val partial = range != null

        if (method.equals("HEAD", true)) {
            val length = if (total != null || end < Long.MAX_VALUE / 8) {
                end - start + 1
            } else {
                null
            }
            respond(
                out,
                if (partial) 206 else 200,
                if (partial) "Partial Content" else "OK",
                length,
                if (partial) contentRange(start, end, total) else null,
                "video/mp4",
            )
            return
        }

        var headersSent = false
        var position = start
        var zeroProgress = 0
        while (position <= end) {
            val windowEnd = minOf(end, position + WINDOW - 1)
            val fetch = fetchWindow(
                entry, position, windowEnd,
                fullFallbackOn416 = !headersSent,
            )
            val window = fetch.window
            if (window == null) {
                // Suffix range resolved against a too-large JSON size
                // lands past the real EOF; the 416 carries the real
                // total, so restart the suffix against it.
                if (!headersSent && fetch.errorCode == 416 &&
                    fetch.total != null && fetch.total != total &&
                    range != null && range.start == null
                ) {
                    serveHeadEncrypted(entry, method, range, out, fetch.total)
                    return
                }
                if (!headersSent) {
                    if (fetch.errorCode == 416 && fetch.total != null) {
                        respond(
                            out, 416, "Range Not Satisfiable", 0,
                            "bytes */${fetch.total}", null,
                        )
                    } else {
                        respond(out, fetch.errorCode, "Upstream Error", 0, null, null)
                    }
                }
                return
            }
            // Trust the upstream total over the source JSON size: a
            // larger JSON size would promise bytes that never arrive, a
            // smaller one would truncate the file. A suffix range was
            // resolved against the JSON size, so restart it against the
            // real total before any header goes out.
            val upstreamTotal = window.total ?: fetch.total
            if (upstreamTotal != null && upstreamTotal != total) {
                if (range != null && range.start == null && !headersSent) {
                    window.response.close()
                    serveHeadEncrypted(entry, method, range, out, upstreamTotal)
                    return
                }
                total = upstreamTotal
                end = if (range == null ||
                    (range.start != null && range.end == null)
                ) {
                    upstreamTotal - 1
                } else {
                    minOf(end, upstreamTotal - 1)
                }
            }
            if (position > end) {
                window.response.close()
                break
            }
            if (!headersSent) {
                val length = if (total != null || end < Long.MAX_VALUE / 8) {
                    end - start + 1
                } else {
                    null
                }
                respond(
                    out,
                    if (partial) 206 else 200,
                    if (partial) "Partial Content" else "OK",
                    length,
                    if (partial) contentRange(start, end, total) else null,
                    "video/mp4",
                )
                headersSent = true
            }
            val take = if (window.fullStream) {
                end - position + 1
            } else {
                minOf(windowEnd, end) - position + 1
            }
            val written = try {
                copyDecryptingHead(
                    window.response.body!!.byteStream(),
                    out,
                    entry.key,
                    position,
                    window.skip,
                    take,
                )
            } finally {
                window.response.close()
            }
            out.flush()
            if (window.fullStream && total == null && written < take) {
                // Plain-GET fallback hit EOF; total was never advertised,
                // so there is nothing more to fetch.
                position += written
                break
            }
            if (written <= 0L) {
                // Upstream EOF before the promised end: stop rather than
                // spin, unless a retry can still make progress.
                if (++zeroProgress >= 2 || total != null && position >= total) break
            } else {
                zeroProgress = 0
                position += written
            }
        }
        if (!headersSent) {
            // Range resolved past a total learned only from upstream.
            if (total != null && start >= total) {
                respond(out, 416, "Range Not Satisfiable", 0, "bytes */$total", null)
            } else {
                respond(
                    out,
                    if (partial) 206 else 200,
                    if (partial) "Partial Content" else "OK",
                    0,
                    if (partial) contentRange(start, end, total) else null,
                    "video/mp4",
                )
            }
        }
    }

    private fun contentRange(start: Long, end: Long, total: Long?): String =
        "bytes $start-$end/${total?.toString() ?: "*"}"

    /**
     * Discard [skip] bytes, then copy [take] bytes starting at absolute
     * file offset [start], decrypting the part inside the encrypted head.
     * Returns bytes written; upstream read errors end the copy early so
     * the caller can refetch the remainder, client write errors throw.
     */
    private fun copyDecryptingHead(
        input: InputStream,
        out: OutputStream,
        key: ByteArray,
        start: Long,
        skip: Long,
        take: Long,
    ): Long {
        val buffer = ByteArray(64 * 1024)
        var toSkip = skip
        while (toSkip > 0) {
            val read = try {
                input.read(buffer, 0, minOf(buffer.size.toLong(), toSkip).toInt())
            } catch (e: IOException) {
                return 0L
            }
            if (read < 0) return 0L
            toSkip -= read
        }
        val cipher = if (start < 65_536L) cipherAt(key, start) else null
        var position = start
        var remaining = take
        while (remaining > 0) {
            val read = try {
                input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            } catch (e: IOException) {
                break
            }
            if (read < 0) break
            if (cipher != null && position < 65_536L) {
                val encrypted = minOf(read.toLong(), 65_536L - position).toInt()
                val plain = cipher.update(buffer, 0, encrypted)
                System.arraycopy(plain, 0, buffer, 0, encrypted)
            }
            out.write(buffer, 0, read)
            position += read
            remaining -= read
        }
        return position - start
    }

    private fun cipherAt(key: ByteArray, offset: Long): Cipher {
        val iv = key.copyOf(16)
        val counter = BigInteger(1, iv).add(BigInteger.valueOf(offset / 16))
            .mod(BigInteger.ONE.shiftLeft(128))
        val counterBytes = counter.toByteArray()
        val ivBytes = ByteArray(16)
        val src = if (counterBytes.size > 16) {
            counterBytes.copyOfRange(counterBytes.size - 16, counterBytes.size)
        } else {
            counterBytes
        }
        System.arraycopy(src, 0, ivBytes, 16 - src.size, src.size)
        return Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ivBytes))
            val skip = (offset % 16).toInt()
            if (skip > 0) update(ByteArray(skip))
        }
    }

    private fun serveChunked(
        entry: Chunked,
        method: String,
        range: ByteRange?,
        out: OutputStream,
    ) {
        val resolved = resolve(range, entry.size)
        if (resolved == null) {
            respond(
                out, 416, "Range Not Satisfiable", 0,
                "bytes */${entry.size}", null,
            )
            return
        }
        val start = resolved.start
        val end = resolved.end
        val partial = range != null
        if (method.equals("HEAD", true)) {
            respond(
                out,
                if (partial) 206 else 200,
                if (partial) "Partial Content" else "OK",
                end - start + 1,
                if (partial) "bytes $start-$end/${entry.size}" else null,
                "video/mp4",
            )
            return
        }

        var index = start / entry.chunkSize
        while (index * entry.chunkSize <= end) {
            val chunkStart = index * entry.chunkSize
            val from = maxOf(start, chunkStart) - chunkStart
            val to = minOf(end, chunkStart + entry.chunkSize - 1) - chunkStart
            val segment = fetchChunkSegment(entry, index, from, to)
            if (segment == null) {
                if (index == start / entry.chunkSize) {
                    respond(out, 502, "Upstream Error", 0, null, null)
                }
                return
            }
            if (index == start / entry.chunkSize) {
                respond(
                    out,
                    if (partial) 206 else 200,
                    if (partial) "Partial Content" else "OK",
                    end - start + 1,
                    if (partial) "bytes $start-$end/${entry.size}" else null,
                    "video/mp4",
                )
            }
            out.write(segment)
            out.flush()
            index++
        }
    }

    /**
     * One legacy chunk segment, buffered whole (at most one chunk) so a
     * failed candidate never leaves duplicated bytes in the stream.
     * Handles candidates that ignore Range (200 = whole chunk, skip the
     * prefix) and verifies the real start of a 206.
     */
    private fun fetchChunkSegment(
        entry: Chunked,
        index: Long,
        from: Long,
        to: Long,
    ): ByteArray? {
        val wanted = (to - from + 1).toInt()
        for (url in entry.candidateUrls(index)) {
            val segment = runCatching {
                app.baseClient.newCall(
                    upstreamRequest(url, entry.headers, "bytes=$from-$to")
                ).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    val actualStart = if (response.code == 206) {
                        response.header("Content-Range")
                            ?.substringAfter("bytes ", "")?.substringBefore('-')
                            ?.toLongOrNull() ?: return@use null
                    } else {
                        0L
                    }
                    if (actualStart > from) return@use null
                    val input = response.body!!.byteStream()
                    val buffer = ByteArray(64 * 1024)
                    var toSkip = from - actualStart
                    while (toSkip > 0) {
                        val read = input.read(
                            buffer, 0,
                            minOf(buffer.size.toLong(), toSkip).toInt(),
                        )
                        if (read < 0) return@use null
                        toSkip -= read
                    }
                    val collected = ByteArrayOutputStream(wanted)
                    var remaining = wanted
                    while (remaining > 0) {
                        val read = input.read(
                            buffer, 0, minOf(buffer.size, remaining),
                        )
                        if (read < 0) break
                        collected.write(buffer, 0, read)
                        remaining -= read
                    }
                    if (remaining == 0) collected.toByteArray() else null
                }
            }.getOrNull()
            if (segment != null) return segment
        }
        return null
    }

    private fun respond(
        out: OutputStream,
        code: Int,
        reason: String,
        length: Long?,
        contentRange: String?,
        contentType: String?,
    ) {
        val head = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            if (contentType != null) append("Content-Type: $contentType\r\n")
            append("Accept-Ranges: bytes\r\n")
            if (length != null) append("Content-Length: $length\r\n")
            if (contentRange != null) append("Content-Range: $contentRange\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(head.toByteArray(Charsets.ISO_8859_1))
    }
}
