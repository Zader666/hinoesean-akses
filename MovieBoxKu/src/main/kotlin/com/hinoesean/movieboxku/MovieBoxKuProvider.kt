package com.hinoesean.movieboxku

import android.os.Build
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.GZIPInputStream
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * MovieBoxKu — provider baru dari nol, satu jalur murni moviebox26.com.
 *
 * Semua endpoint web resmi situs: home-v2, subject/trending,
 * subject/recently-updated, subject/search, detail, subject/detail-rec,
 * subject/play, subject/caption, tab-operating (Midnight).
 *
 * Playback: endpoint /subject/play mewajibkan tiga header web client yang
 * berakhiran NBSP (U+00A0, UTF-8 C2 A0). Tanpa byte itu server hanya
 * mengembalikan klip placeholder 23 detik. OkHttp menolak/memotong NBSP,
 * jadi request play dikirim lewat socket TLS mentah yang menulis header
 * persis byte-per-byte seperti browser.
 *
 * Filter dewasa (aturan user khusus MovieBox): judul dewasa/erotis dan
 * semua isi tab "Midnight" disembunyikan di home, search, rekomendasi,
 * dan halaman detail. Rating 18+ biasa tetap tampil.
 */
class MovieBoxKuProvider : MainAPI() {
    override var mainUrl = "https://moviebox26.com"
    override var name = "MovieBoxKu"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.AsianDrama,
    )

    override val mainPage = mainPageOf(
        "home" to "Home",
        "trending" to "Trending",
        "recent" to "Recently Updated",
    )

    private val apiBase get() = "$mainUrl/wefeed-h5api-bff"
    private val hostName get() = "moviebox26.com"
    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    @Volatile private var cachedToken: String? = null

    // ------------------------------------------------------------ headers

    private fun headers(referer: String = "$mainUrl/", token: String? = cachedToken): Map<String, String> =
        buildMap {
            put("Accept", "application/json")
            put("Origin", mainUrl)
            put("Referer", referer)
            put("User-Agent", userAgent)
            put("X-Request-Lang", "en")
            put("X-Client-Info", """{"timezone":"Asia/Jakarta"}""")
            if (!token.isNullOrBlank()) put("Authorization", "Bearer $token")
        }

    /** Header play web client; nilai berakhiran NBSP, wajib socket mentah. */
    private fun playHeaders(referer: String, token: String?): Map<String, String> = buildMap {
        putAll(headers(referer, token))
        put("x-fetc-url", "h5sec\u00a0")
        put("x-fetch-thief", "everyday\u00a0")
        put("x-fetch-thief1", "everyday1\u00a0")
    }

    private fun rememberToken(xUser: String?, cookies: Map<String, String>) {
        val fromHeader = xUser?.let { tryParseJson<Map<String, String>>(it)?.get("token") }
        val token = fromHeader?.takeIf { it.isNotBlank() }
            ?: cookies["token"]?.takeIf { it.isNotBlank() }
        if (!token.isNullOrBlank()) cachedToken = token
    }

    private fun rememberToken(headers: Headers, cookies: Map<String, String>) =
        rememberToken(headers["x-user"], cookies)

    private suspend fun ensureToken(force: Boolean = false): String? {
        if (!force) cachedToken?.let { return it }
        return try {
            val res = app.get("$apiBase/home-v2?host=$hostName", headers = headers(token = null))
            rememberToken(res.okhttpResponse.headers, res.cookies)
            cachedToken
        } catch (_: Exception) {
            cachedToken
        }
    }

    // ------------------------------------------------- filter dewasa/Midnight

    @Volatile private var midnightIds: Set<String> = emptySet()
    @Volatile private var midnightPaths: Set<String> = emptySet()
    @Volatile private var midnightLoadedAt: Long = 0L

    private val adultGenreTerms = setOf(
        "adult", "erotic", "erotica", "porn", "pornographic", "pornography",
        "hentai", "ecchi", "xxx", "nc-17", "softcore", "hardcore",
    )
    private val adultTextRegex = Regex(
        """(?i)\b(bokep|porn\w*|hentai|ecchi|xxx|erotic\w*|softcore|hardcore|sex\s*tape|adult\s+(film|movie|video|content)|underwear|panties|lingerie|nude|nudity|striptease|seduct\w*|sensual|aphrodisiac|libido)\b|(?<!\d)(18|21)\+(?!\d)"""
    )
    private val adultQueryRegex = Regex(
        """(?i)\b(bokep|porn\w*|adult|sex|hentai|ecchi|xxx|erotic\w*|jav|nude|nudity)\b|(?<!\d)(18|21)\+(?!\d)"""
    )

    private fun Subject.isBlocked(): Boolean {
        if (isPornographic == true) return true
        if (!subjectId.isNullOrBlank() && midnightIds.contains(subjectId)) return true
        if (!detailPath.isNullOrBlank() && midnightPaths.contains(detailPath)) return true
        val genres = genre?.split(",")?.map { it.trim().lowercase() } ?: emptyList()
        if (genres.any { g ->
                g in adultGenreTerms || g.contains("porn") || g.contains("erotic") ||
                    g.contains("hentai") || g.contains("ecchi") || g.contains("xxx") ||
                    g.contains("softcore") || g.contains("hardcore")
            }
        ) return true
        val text = listOfNotNull(title, description).joinToString(" ")
        return adultTextRegex.containsMatchIn(text)
    }

    /** Katalog tab Midnight (tabId 9) untuk diblokir berdasarkan id/path. */
    private suspend fun refreshMidnight() {
        val now = System.currentTimeMillis()
        if (midnightIds.isNotEmpty() && now - midnightLoadedAt < 3_600_000) return
        try {
            val res = app.get(
                "$apiBase/tab-operating?host=$hostName&tabId=9",
                headers = headers(),
            )
            rememberToken(res.okhttpResponse.headers, res.cookies)
            val data = tryParseJson<Envelope<HomeData>>(res.text)?.data ?: return
            val ids = mutableSetOf<String>()
            val paths = mutableSetOf<String>()
            data.operatingList.orEmpty().forEach { section ->
                val subjects = section.subjects.orEmpty() +
                    section.mixTabs.orEmpty().flatMap { it.subjects.orEmpty() }
                subjects.forEach { s ->
                    s.subjectId?.takeIf { it.isNotBlank() }?.let { ids.add(it) }
                    s.detailPath?.takeIf { it.isNotBlank() }?.let { paths.add(it) }
                }
            }
            if (ids.isNotEmpty()) {
                midnightIds = ids
                midnightPaths = paths
                midnightLoadedAt = now
            }
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------- kartu

    private fun Subject.tvType(): TvType {
        if (subjectType == 1) return TvType.Movie
        val genres = genre.orEmpty().lowercase()
        val country = countryName.orEmpty().lowercase()
        if (genres.contains("anime") || (genres.contains("animation") && country.contains("japan"))) {
            return TvType.Anime
        }
        val asian = listOf("korea", "china", "japan", "thailand", "taiwan", "philippines")
        if (asian.any { country.contains(it) }) return TvType.AsianDrama
        return TvType.TvSeries
    }

    /** Musik di moviebox26 = subjectType 6 (terverifikasi API); disembunyikan. */
    private fun Subject.isMusic(): Boolean = subjectType == 6

    private fun Subject.toCard(): SearchResponse? {
        val cleanTitle = title?.trim().orEmpty()
        val path = detailPath?.trim().orEmpty()
        if (cleanTitle.isEmpty() || path.isEmpty() || isBlocked() || isMusic()) return null
        val href = "$mainUrl/play/$path"
        val type = tvType()
        val year = releaseDate?.take(4)?.toIntOrNull()
        return if (type == TvType.Movie) {
            newMovieSearchResponse(cleanTitle, href, TvType.Movie) {
                posterUrl = cover?.url
                this.year = year
            }
        } else {
            newTvSeriesSearchResponse(cleanTitle, href, type) {
                posterUrl = cover?.url
                this.year = year
            }
        }
    }

    // -------------------------------------------------------------- home

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        refreshMidnight()
        return when (request.data) {
            "trending" -> {
                val res = app.get(
                    "$apiBase/subject/trending?page=$page&perPage=20",
                    headers = headers(token = ensureToken()),
                )
                rememberToken(res.okhttpResponse.headers, res.cookies)
                val data = tryParseJson<Envelope<TrendingData>>(res.text)?.data
                val cards = data?.subjectList.orEmpty().mapNotNull { it.toCard() }
                newHomePageResponse(
                    list = if (cards.isEmpty()) emptyList() else listOf(HomePageList(request.name, cards)),
                    hasNext = data?.pager?.hasMore == true,
                )
            }

            "recent" -> {
                val res = app.get(
                    "$apiBase/subject/recently-updated?page=$page&perPage=20",
                    headers = headers(token = ensureToken()),
                )
                rememberToken(res.okhttpResponse.headers, res.cookies)
                val data = tryParseJson<Envelope<RecentData>>(res.text)?.data
                val cards = data?.subjects.orEmpty().mapNotNull { it.toCard() }
                newHomePageResponse(
                    list = if (cards.isEmpty()) emptyList() else listOf(HomePageList(request.name, cards)),
                    hasNext = data?.pager?.hasMore == true,
                )
            }

            else -> {
                if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)
                val res = app.get("$apiBase/home-v2?host=$hostName", headers = headers())
                rememberToken(res.okhttpResponse.headers, res.cookies)
                val data = tryParseJson<Envelope<HomeData>>(res.text)?.data
                val sections = data?.operatingList.orEmpty().mapNotNull { section ->
                    val title = section.title?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    if (adultTextRegex.containsMatchIn(title)) return@mapNotNull null
                    val raw = section.subjects.orEmpty()
                        .ifEmpty { section.mixTabs.orEmpty().flatMap { it.subjects.orEmpty() } }
                    val cards = raw.mapNotNull { it.toCard() }.distinctBy { it.url }
                    if (cards.isEmpty()) null else HomePageList(title, cards)
                }
                newHomePageResponse(sections, hasNext = false)
            }
        }
    }

    // ------------------------------------------------------------ search

    private suspend fun executeSearch(query: String, token: String?): Pair<Int, String> {
        val payload = mapOf(
            "keyword" to query,
            "page" to 1,
            "perPage" to 24,
            "subjectType" to 0,
        ).toJson()
        val res = app.post(
            url = "$apiBase/subject/search",
            headers = headers(token = token),
            requestBody = payload.toRequestBody(jsonMedia),
        )
        rememberToken(res.okhttpResponse.headers, res.cookies)
        return res.code to res.text
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty() || adultQueryRegex.containsMatchIn(q)) return emptyList()
        refreshMidnight()
        var (code, body) = executeSearch(q, ensureToken())
        if (code == 400 || code == 401 || body.contains("invalid token", ignoreCase = true)) {
            val retry = executeSearch(q, ensureToken(force = true))
            code = retry.first
            body = retry.second
        }
        if (code !in 200..299) return emptyList()
        val items = tryParseJson<Envelope<SearchData>>(body)?.data?.items.orEmpty()
        return items.mapNotNull { it.toCard() }.distinctBy { it.url }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    // ------------------------------------------------------------ detail

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    override suspend fun load(url: String): LoadResponse? {
        val detailPath = url.substringBefore("?").substringBefore("#").trimEnd('/').substringAfterLast("/")
        if (detailPath.isBlank()) return null
        refreshMidnight()
        val pageUrl = "$mainUrl/play/$detailPath"

        val res = app.get(
            "$apiBase/detail?detailPath=${encode(detailPath)}",
            headers = headers(referer = pageUrl, token = ensureToken()),
        )
        rememberToken(res.okhttpResponse.headers, res.cookies)
        val detail = tryParseJson<Envelope<DetailData>>(res.text)?.data ?: return null
        if (detail.isForbid == true) return null
        val subject = detail.subject ?: return null
        if (subject.isBlocked() || subject.isMusic()) return null
        val subjectId = subject.subjectId?.takeIf { it.isNotBlank() } ?: return null
        val title = subject.title?.takeIf { it.isNotBlank() } ?: return null
        val poster = subject.cover?.url
        val background = subject.trailer?.cover?.url ?: poster
        val plot = subject.description?.takeIf { it.isNotBlank() }
        val year = subject.releaseDate?.take(4)?.toIntOrNull()
        val tags = subject.genre?.split(",")?.map { it.trim() }?.filter { it.isNotBlank() }
        val score = subject.imdbRatingValue?.toDoubleOrNull()?.let { Score.from10(it) }
        val durationMinutes = subject.duration?.takeIf { it > 0 }?.div(60)?.takeIf { it > 0 }
        val actors = detail.stars.orEmpty().mapNotNull { star ->
            val actorName = star.name?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            Actor(actorName, star.avatarUrl) to star.character?.takeIf { it.isNotBlank() }
        }
        val trailerUrl = subject.trailer?.videoAddress?.url?.takeIf { it.isNotBlank() }

        val recommendations = try {
            val recRes = app.get(
                "$apiBase/subject/detail-rec?subjectId=${encode(subjectId)}&page=1&perPage=12",
                headers = headers(referer = pageUrl),
            )
            tryParseJson<Envelope<SearchData>>(recRes.text)?.data?.items.orEmpty()
                .mapNotNull { it.toCard() }
        } catch (_: Exception) {
            emptyList()
        }

        val type = subject.tvType()
        return if (type == TvType.Movie) {
            val data = PlayPayload(subjectId, detailPath, 0, 0).toJson()
            newMovieLoadResponse(title, pageUrl, TvType.Movie, data) {
                this.posterUrl = poster
                this.backgroundPosterUrl = background
                this.plot = plot
                this.year = year
                this.tags = tags
                this.score = score
                this.duration = durationMinutes
                this.recommendations = recommendations
                if (actors.isNotEmpty()) addActors(actors)
                if (trailerUrl != null) addTrailer(trailerUrl)
            }
        } else {
            val episodes = mutableListOf<Episode>()
            detail.resource?.seasons.orEmpty().forEach { season ->
                val se = season.se ?: 1
                val numbers = season.allEp?.split(",")
                    ?.mapNotNull { it.trim().toIntOrNull() }
                    ?.filter { it > 0 }?.distinct()?.sorted()
                    ?.takeIf { it.isNotEmpty() }
                    ?: (season.maxEp?.takeIf { it > 0 }?.let { max -> (1..max).toList() } ?: emptyList())
                numbers.forEach { ep ->
                    episodes.add(
                        newEpisode(PlayPayload(subjectId, detailPath, se, ep).toJson()) {
                            this.name = "Episode $ep"
                            this.season = if (se > 0) se else 1
                            this.episode = ep
                            this.posterUrl = poster
                        }
                    )
                }
            }
            newTvSeriesLoadResponse(title, pageUrl, type, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = background
                this.plot = plot
                this.year = year
                this.tags = tags
                this.score = score
                this.duration = durationMinutes
                this.recommendations = recommendations
                if (actors.isNotEmpty()) addActors(actors)
                if (trailerUrl != null) addTrailer(trailerUrl)
            }
        }
    }

    // -------------------------------------------------------------- play

    private data class RawResponse(
        val code: Int,
        val headers: Map<String, List<String>>,
        val body: String,
    ) {
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }
                ?.value?.firstOrNull()

        fun cookies(): Map<String, String> {
            val map = mutableMapOf<String, String>()
            headers.entries
                .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
                .flatMap { it.value }
                .forEach { raw ->
                    val pair = raw.substringBefore(";").trim()
                    val idx = pair.indexOf('=')
                    if (idx > 0) map[pair.substring(0, idx).trim()] = pair.substring(idx + 1).trim()
                }
            return map
        }
    }

    /**
     * HTTPS GET lewat socket TLS terverifikasi, header ditulis UTF-8 apa
     * adanya. OkHttp menolak/memotong NBSP (U+00A0) yang diwajibkan
     * endpoint play, jadi request ini ditulis tangan seperti browser.
     */
    private fun httpsGetRawUtf8Headers(
        urlStr: String,
        requestHeaders: Map<String, String>,
        redirectsLeft: Int = 3,
    ): RawResponse {
        val uri = URI(urlStr)
        val host = uri.host ?: return RawResponse(0, emptyMap(), "")
        val port = if (uri.port > 0) uri.port else 443
        val path = (uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/") +
            (uri.rawQuery?.let { "?$it" } ?: "")

        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val socket = factory.createSocket() as SSLSocket
        socket.use { tls ->
            tls.connect(InetSocketAddress(host, port), 15_000)
            tls.soTimeout = 20_000
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val params = tls.sslParameters
                params.serverNames = listOf(SNIHostName(host))
                tls.sslParameters = params
            }
            tls.startHandshake()
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, tls.session)) {
                throw SSLHandshakeException("TLS hostname verification failed for $host")
            }

            val request = StringBuilder()
            request.append("GET ").append(path).append(" HTTP/1.1\r\n")
            request.append("Host: ").append(host).append("\r\n")
            request.append("Connection: close\r\n")
            request.append("Accept-Encoding: identity\r\n")
            for ((key, value) in requestHeaders) {
                request.append(key).append(": ").append(value).append("\r\n")
            }
            request.append("\r\n")
            tls.outputStream.write(request.toString().toByteArray(StandardCharsets.UTF_8))
            tls.outputStream.flush()

            val raw = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val read = tls.inputStream.read(buffer)
                if (read == -1) break
                raw.write(buffer, 0, read)
            }
            val all = raw.toByteArray()
            val separator = findHeaderSeparator(all)
            if (separator == -1) return RawResponse(0, emptyMap(), "")

            val headerLines = String(all, 0, separator, StandardCharsets.ISO_8859_1).split("\r\n")
            val statusCode = headerLines.firstOrNull()?.split(" ")?.getOrNull(1)?.toIntOrNull() ?: 0
            val responseHeaders = mutableMapOf<String, MutableList<String>>()
            for (i in 1 until headerLines.size) {
                val colon = headerLines[i].indexOf(':')
                if (colon > 0) {
                    val key = headerLines[i].substring(0, colon).trim()
                    val value = headerLines[i].substring(colon + 1).trim()
                    responseHeaders.getOrPut(key) { mutableListOf() }.add(value)
                }
            }

            if (statusCode in listOf(301, 302, 303, 307, 308) && redirectsLeft > 0) {
                val location = responseHeaders.entries
                    .firstOrNull { it.key.equals("Location", ignoreCase = true) }
                    ?.value?.firstOrNull()
                if (!location.isNullOrBlank()) {
                    return httpsGetRawUtf8Headers(
                        uri.resolve(location).toString(), requestHeaders, redirectsLeft - 1,
                    )
                }
            }

            var bodyBytes = all.copyOfRange(separator + 4, all.size)
            val transferEncoding = responseHeaders.entries
                .firstOrNull { it.key.equals("Transfer-Encoding", ignoreCase = true) }
                ?.value?.joinToString(",")?.lowercase(Locale.ROOT).orEmpty()
            if (transferEncoding.contains("chunked")) bodyBytes = decodeChunked(bodyBytes)
            val contentEncoding = responseHeaders.entries
                .firstOrNull { it.key.equals("Content-Encoding", ignoreCase = true) }
                ?.value?.joinToString(",")?.lowercase(Locale.ROOT).orEmpty()
            if (contentEncoding.contains("gzip")) {
                bodyBytes = GZIPInputStream(ByteArrayInputStream(bodyBytes)).use { it.readBytes() }
            }
            return RawResponse(statusCode, responseHeaders, String(bodyBytes, StandardCharsets.UTF_8))
        }
    }

    private fun findHeaderSeparator(data: ByteArray): Int {
        for (i in 0 until data.size - 3) {
            if (data[i] == '\r'.code.toByte() && data[i + 1] == '\n'.code.toByte() &&
                data[i + 2] == '\r'.code.toByte() && data[i + 3] == '\n'.code.toByte()
            ) return i
        }
        return -1
    }

    private fun decodeChunked(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < data.size) {
            var lineEnd = i
            while (lineEnd < data.size - 1 &&
                !(data[lineEnd] == '\r'.code.toByte() && data[lineEnd + 1] == '\n'.code.toByte())
            ) lineEnd++
            if (lineEnd >= data.size - 1) break
            val sizeToken = String(data, i, lineEnd - i, StandardCharsets.US_ASCII)
                .substringBefore(";").trim()
            if (sizeToken.isEmpty()) break
            val chunkSize = sizeToken.toIntOrNull(16) ?: break
            if (chunkSize == 0) break
            val start = lineEnd + 2
            val end = (start + chunkSize).coerceAtMost(data.size)
            out.write(data, start, end - start)
            i = end + 2
        }
        return out.toByteArray()
    }

    private fun StreamItem.isPlaceholder(): Boolean {
        val streamUrl = url.orEmpty()
        if (streamUrl.contains("macdn.aoneroom.com/other/")) return true
        val sizeBytes = size?.toLongOrNull() ?: Long.MAX_VALUE
        val durationSec = duration ?: Int.MAX_VALUE
        return resolutions.isNullOrBlank() && durationSec <= 30 && sizeBytes <= 1_000_000L
    }

    private fun qualityOf(resolutions: String?): Int =
        resolutions?.substringBefore(",")?.trim()?.toIntOrNull() ?: 0

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val payload = tryParseJson<PlayPayload>(data) ?: return false
        val referer = "$mainUrl/play/${payload.detailPath}"
        val playUrl = buildString {
            append("$apiBase/subject/play")
            append("?subjectId=${encode(payload.subjectId)}")
            append("&se=${payload.se}&ep=${payload.ep}&seep=all")
            append("&detailPath=${encode(payload.detailPath)}")
            append("&streamSignType=1")
            append("&supportCodecs%5Bh264%5D=1&supportCodecs%5Bhevc%5D=2")
        }

        var token = ensureToken()
        var response = httpsGetRawUtf8Headers(playUrl, playHeaders(referer, token))
        rememberToken(response.header("x-user"), response.cookies())
        if (response.code == 400 || response.code == 401 ||
            response.body.contains("invalid token", ignoreCase = true)
        ) {
            token = ensureToken(force = true)
            response = httpsGetRawUtf8Headers(playUrl, playHeaders(referer, token))
            rememberToken(response.header("x-user"), response.cookies())
        }

        val playData = tryParseJson<Envelope<PlayData>>(response.body)?.data ?: return false
        if (playData.vipLocked == true) return false

        val mp4 = playData.streams.orEmpty()
            .filter { !it.url.isNullOrBlank() && it.vipLocked != true && !it.isPlaceholder() }
        val hls = playData.hls.orEmpty()
            .filter { !it.url.isNullOrBlank() && it.vipLocked != true }
        val dash = playData.dash.orEmpty()
            .filter { !it.url.isNullOrBlank() && it.vipLocked != true }

        val captionStream = mp4.firstOrNull() ?: dash.firstOrNull() ?: hls.firstOrNull()
        if (!captionStream?.id.isNullOrBlank()) {
            try {
                val format = when {
                    mp4.isNotEmpty() -> "MP4"
                    dash.isNotEmpty() -> "DASH"
                    else -> "HLS"
                }
                val captionUrl = "$apiBase/subject/caption?format=$format" +
                    "&id=${encode(captionStream.id!!)}" +
                    "&subjectId=${encode(payload.subjectId)}" +
                    "&detail_path=${encode(payload.detailPath)}"
                val captionRes = app.get(captionUrl, headers = headers(referer = referer))
                tryParseJson<Envelope<CaptionData>>(captionRes.text)?.data?.captions.orEmpty()
                    .forEach { caption ->
                        val subUrl = caption.url?.takeIf { it.isNotBlank() } ?: return@forEach
                        val label = caption.lanName?.takeIf { it.isNotBlank() }
                            ?: caption.lan?.takeIf { it.isNotBlank() } ?: "Subtitle"
                        subtitleCallback(SubtitleFile(label, subUrl))
                    }
            } catch (_: Exception) {
            }
        }

        var found = false
        suspend fun emit(stream: StreamItem, label: String, type: ExtractorLinkType) {
            val streamUrl = stream.url ?: return
            callback(
                newExtractorLink(source = name, name = label, url = streamUrl, type = type) {
                    this.referer = referer
                    this.quality = qualityOf(stream.resolutions)
                    this.headers = buildMap {
                        put("Referer", referer)
                        put("Origin", mainUrl)
                        put("User-Agent", userAgent)
                        stream.signCookie?.takeIf { it.isNotBlank() }?.let { put("Cookie", it) }
                    }
                }
            )
            found = true
        }

        mp4.forEach { stream ->
            val resolution = stream.resolutions?.takeIf { it.isNotBlank() }?.let { "${it}p" } ?: "Auto"
            val codec = stream.codecName?.takeIf { it.isNotBlank() }?.uppercase()?.let { " [$it]" } ?: ""
            emit(stream, "$name $resolution$codec", ExtractorLinkType.VIDEO)
        }
        hls.forEach { stream ->
            val resolution = stream.resolutions?.takeIf { it.isNotBlank() }?.let { " ${it}p" } ?: ""
            emit(stream, "$name HLS$resolution", ExtractorLinkType.M3U8)
        }
        dash.forEach { stream ->
            val resolution = stream.resolutions?.substringBefore(",")?.takeIf { it.isNotBlank() }
                ?.let { " ${it}p" } ?: ""
            emit(stream, "$name DASH$resolution", ExtractorLinkType.DASH)
        }
        return found
    }
}
