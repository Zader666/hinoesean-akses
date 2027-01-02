package com.hinoesean.lk21

import android.util.Base64
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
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
            .sortedByDescending { it.quality }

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
            emit(
                newExtractorLink(
                    "LK21",
                    "LK21 $label ${source.label}".trim(),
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
            val slug = sub.optString("slug").ifBlank { continue }
            val type = sub.optString("type", "srt").ifBlank { "srt" }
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

    private fun decode64(text: String): ByteArray =
        Base64.decode(text.replace('-', '+').replace('_', '/'), Base64.DEFAULT)

    private fun encode64Twice(bytes: ByteArray): String {
        val once = Base64.encodeToString(bytes, Base64.NO_WRAP).trimEnd('=')
        return Base64.encodeToString(once.toByteArray(Charsets.UTF_8), Base64.NO_WRAP).trimEnd('=')
    }
}

/**
 * Loopback proxy for Abyss files: decrypts the encrypted head of current
 * files and stitches legacy chunk files, always honouring Range so the
 * player can seek. Entries are evicted oldest-first past a small cap.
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

    private const val MAX_ENTRIES = 96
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
        val range = headers["range"]?.let { Regex("""bytes=(\d*)-(\d*)""").find(it) }
        val start = range?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val requestedEnd = range?.groupValues?.get(2)?.toLongOrNull()
        val out = client.getOutputStream()

        val chunked = synchronized(lock) { chunkEntries[id] }
        if (chunked != null) {
            serveChunked(chunked, method, start, requestedEnd, range != null, out)
            out.flush()
            return
        }
        val head = synchronized(lock) { headEntries[id] }
        if (head == null) {
            respond(out, 404, "Not Found", 0, null, null)
            out.flush()
            return
        }
        serveHeadEncrypted(head, method, start, requestedEnd, range != null, out)
        out.flush()
    }

    private fun serveHeadEncrypted(
        entry: HeadEncrypted,
        method: String,
        start: Long,
        requestedEnd: Long?,
        partial: Boolean,
        out: OutputStream,
    ) {
        val request = Request.Builder().url(entry.url).apply {
            entry.headers.forEach { (key, value) -> header(key, value) }
            header("Range", "bytes=$start-${requestedEnd ?: ""}")
        }.build()
        app.baseClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                respond(out, response.code, "Upstream Error", 0, null, null)
                return
            }
            val total = response.header("Content-Range")?.substringAfterLast('/')
                ?.toLongOrNull() ?: entry.size.takeIf { it > 0 }
            val body = response.body
            val length = body.contentLength()
            val end = when {
                length >= 0 -> start + length - 1
                requestedEnd != null -> requestedEnd
                total != null -> total - 1
                else -> -1L
            }
            val isPartial = partial || response.code == 206 || start > 0
            respond(
                out,
                if (isPartial) 206 else 200,
                if (isPartial) "Partial Content" else "OK",
                length.takeIf { it >= 0 },
                if (isPartial && total != null && end >= start) "bytes $start-$end/$total" else null,
                "video/mp4",
            )
            if (method.equals("HEAD", true)) return
            copyDecryptingHead(body.byteStream(), out, entry.key, start)
        }
    }

    private fun copyDecryptingHead(input: InputStream, out: OutputStream, key: ByteArray, start: Long) {
        val cipher = if (start < 65_536L) cipherAt(key, start) else null
        val buffer = ByteArray(64 * 1024)
        var position = start
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (cipher != null && position < 65_536L) {
                val encrypted = minOf(read.toLong(), 65_536L - position).toInt()
                val plain = cipher.update(buffer, 0, encrypted)
                System.arraycopy(plain, 0, buffer, 0, encrypted)
            }
            out.write(buffer, 0, read)
            position += read
        }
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
        start: Long,
        requestedEnd: Long?,
        partial: Boolean,
        out: OutputStream,
    ) {
        if (start >= entry.size) {
            respond(out, 416, "Range Not Satisfiable", 0, "bytes */${entry.size}", null)
            return
        }
        val end = minOf(requestedEnd ?: (entry.size - 1), entry.size - 1)
        respond(
            out,
            if (partial) 206 else 200,
            if (partial) "Partial Content" else "OK",
            end - start + 1,
            if (partial) "bytes $start-$end/${entry.size}" else null,
            "video/mp4",
        )
        if (method.equals("HEAD", true)) return

        val buffer = ByteArray(64 * 1024)
        var index = start / entry.chunkSize
        while (index * entry.chunkSize <= end) {
            val chunkStart = index * entry.chunkSize
            val from = maxOf(start, chunkStart) - chunkStart
            val to = minOf(end, chunkStart + entry.chunkSize - 1) - chunkStart
            var served = false
            for (url in entry.candidateUrls(index)) {
                val request = Request.Builder().url(url).apply {
                    entry.headers.forEach { (key, value) -> header(key, value) }
                    header("Range", "bytes=$from-$to")
                }.build()
                val ok = runCatching {
                    app.baseClient.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) return@use false
                        val input = response.body.byteStream()
                        var remaining = to - from + 1
                        while (remaining > 0) {
                            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            remaining -= read
                        }
                        remaining == 0L
                    }
                }.getOrDefault(false)
                if (ok) {
                    served = true
                    break
                }
            }
            if (!served) return
            index++
        }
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
