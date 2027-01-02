package com.hinoesean.moviebox

import android.util.Base64
import com.lagradost.cloudstream3.Actor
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
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import android.os.Build
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.zip.GZIPInputStream
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * MovieBox provider written from scratch for the HinoeSean Akses repository.
 *
 * Catalog (home/search/detail) uses the MovieBox web (H5) API.
 * Playback: the web /subject/play endpoint first, over a raw TLS socket —
 * it requires three header values ending in NBSP (U+00A0, UTF-8 C2 A0);
 * without them (or with only two) it answers a 23-second placeholder clip.
 * OkHttp rejects/strips those bytes, hence the hand-written request.
 * Signed mobile / legacy routes remain as fallbacks only.
 * Adult/erotic titles and everything listed in MovieBox's Midnight tab are
 * hidden everywhere: home, search, recommendations and the detail page.
 */
class MovieBoxProvider : MainAPI() {
    override var mainUrl = "https://movibox.net"
    override var name = "MovieBox"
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

    private val webUa =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private val desktopUa =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val playUa =
        "com.community.oneroom/50020133 (Linux; U; Android 14; en_IN; Pixel 8; Build/UD1A.230803.041; Cronet/145.0.7582.0)"
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val h5Base get() = "https://h5-api.aoneroom.com/wefeed-h5api-bff"
    private val hostName get() = "movibox.net"

    // ---------------------------------------------------------------- filter

    @Volatile private var midnightIds: Set<String> = emptySet()
    @Volatile private var midnightPaths: Set<String> = emptySet()
    @Volatile private var midnightLoadedAt: Long = 0L

    private val adultGenreTerms = setOf(
        "adult", "erotic", "erotica", "porn", "pornographic", "pornography",
        "hentai", "ecchi", "xxx", "18+", "21+", "nc-17", "softcore", "hardcore",
    )
    private val adultTextRegex = Regex(
        """(?i)\b(bokep|porn\w*|hentai|ecchi|xxx|erotic\w*|softcore|hardcore|sex\s*tape|adult\s+(film|movie|video|content)|anime\s+edition|underwear|panties|lingerie|nude|nudity|striptease|seduct\w*|sensual|aphrodisiac|libido)\b|(?<!\d)(18|21)\+(?!\d)"""
    )
    private val adultQueryRegex = Regex(
        """(?i)\b(bokep|porn\w*|adult|sex|hentai|ecchi|xxx|erotic\w*|jav|nude|nudity)\b|(?<!\d)(18|21)\+(?!\d)"""
    )

    private fun Subject.isBlocked(): Boolean {
        if (isPornographic == true) return true
        val id = subjectId
        if (!id.isNullOrBlank() && midnightIds.contains(id)) return true
        val path = detailPath
        if (!path.isNullOrBlank() && midnightPaths.contains(path)) return true
        val genres = genre?.split(",")?.map { it.trim().lowercase() } ?: emptyList()
        if (genres.any { g ->
                g in adultGenreTerms ||
                    g.contains("porn") || g.contains("erotic") ||
                    g.contains("hentai") || g.contains("ecchi") ||
                    g.contains("xxx") || g.contains("softcore") || g.contains("hardcore")
            }
        ) return true
        val text = listOfNotNull(title, description).joinToString(" ")
        return adultTextRegex.containsMatchIn(text)
    }

    /** Fetches the Midnight catalog (tabId 9) so its items can be blocked by id. */
    private suspend fun refreshMidnight() {
        val now = System.currentTimeMillis()
        if (midnightIds.isNotEmpty() && now - midnightLoadedAt < 3_600_000) return
        val urls = listOf(
            "$h5Base/tab-operating?host=$hostName&tabId=9",
            "https://h5-api.aoneroom.com/wefeed-h5api-bff/tab-operating?host=$hostName&tabId=9",
        )
        for (url in urls) {
            try {
                val res = app.get(url, headers = webHeaders())
                val data = tryParseJson<Envelope<HomeData>>(res.text)?.data ?: continue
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
                    return
                }
            } catch (_: Exception) {
            }
        }
    }

    // ------------------------------------------------------------- web (H5)

    @Volatile private var webToken: String? = null
    @Volatile private var webTokenAt: Long = 0L

    private fun webHeaders(token: String? = webToken): Map<String, String> {
        val headers = mutableMapOf(
            "User-Agent" to webUa,
            "Accept" to "application/json",
            "Referer" to "$mainUrl/",
            "X-Client-Info" to """{"timezone":"Asia/Jakarta"}""",
        )
        if (!token.isNullOrBlank()) headers["Authorization"] = "Bearer $token"
        return headers
    }

    private suspend fun ensureWebToken(force: Boolean = false): String? {
        val now = System.currentTimeMillis()
        if (!force && !webToken.isNullOrBlank() && now - webTokenAt < 3_600_000) return webToken
        return try {
            val res = app.get("$h5Base/home?host=$hostName", headers = webHeaders(null))
            val xUser = res.headers["x-user"] ?: res.headers["X-User"]
            val token = xUser?.let { tryParseJson<Map<String, String>>(it)?.get("token") }
            if (!token.isNullOrBlank()) {
                webToken = token
                webTokenAt = now
            }
            webToken
        } catch (_: Exception) {
            webToken
        }
    }

    private fun tvTypeOf(subject: Subject): TvType {
        val genre = subject.genre?.lowercase().orEmpty()
        return when {
            genre.contains("anime") || genre.contains("animation") -> TvType.Anime
            subject.subjectType == 2 -> TvType.TvSeries
            else -> TvType.Movie
        }
    }

    private fun Subject.toCard(): SearchResponse? {
        val cleanTitle = title?.trim().orEmpty()
        val path = detailPath?.trim().orEmpty()
        if (cleanTitle.isEmpty() || path.isEmpty() || isBlocked()) return null
        val href = "$mainUrl/detail/$path"
        val type = tvTypeOf(this)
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

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        refreshMidnight()
        ensureWebToken()
        return when (request.data) {
            "trending" -> {
                val url = "$h5Base/subject/trending?page=$page&perPage=20"
                val data = tryParseJson<Envelope<TrendingData>>(
                    app.get(url, headers = webHeaders()).text
                )?.data
                val cards = data?.subjectList.orEmpty().mapNotNull { it.toCard() }
                newHomePageResponse(
                    if (cards.isEmpty()) emptyList() else listOf(HomePageList(request.name, cards)),
                    hasNext = data?.pager?.hasMore == true,
                )
            }
            "recent" -> {
                val url = "$h5Base/subject/recently-updated?page=$page&perPage=20"
                val data = tryParseJson<Envelope<RecentData>>(
                    app.get(url, headers = webHeaders()).text
                )?.data
                val cards = data?.subjects.orEmpty().mapNotNull { it.toCard() }
                newHomePageResponse(
                    if (cards.isEmpty()) emptyList() else listOf(HomePageList(request.name, cards)),
                    hasNext = data?.pager?.hasMore == true,
                )
            }
            else -> {
                if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)
                val data = tryParseJson<Envelope<HomeData>>(
                    app.get("$h5Base/home?host=$hostName", headers = webHeaders()).text
                )?.data
                val lists = data?.operatingList.orEmpty().mapNotNull { section ->
                    val title = section.title?.trim().orEmpty()
                    val lowerTitle = title.lowercase()
                    val blockedSection = listOf(
                        "midnight", "crimson temptations", "vivamax", "tbonx",
                        "cinepop", "porn", "temptation",
                    ).any { lowerTitle.contains(it) }
                    if (title.isEmpty() || blockedSection) {
                        return@mapNotNull null
                    }
                    if (adultTextRegex.containsMatchIn(title)) return@mapNotNull null
                    val subjects = section.subjects.orEmpty() +
                        section.mixTabs.orEmpty().flatMap { it.subjects.orEmpty() }
                    val cards = subjects.mapNotNull { it.toCard() }
                    if (cards.isEmpty()) null else HomePageList(title, cards)
                }
                newHomePageResponse(lists, hasNext = false)
            }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val lower = q.lowercase()
        val exempt = lower.contains("sex education") || lower.contains("sex and the city")
        if (!exempt && adultQueryRegex.containsMatchIn(q)) return emptyList()
        refreshMidnight()
        ensureWebToken()
        val body = mapOf(
            "keyword" to q,
            "page" to 1,
            "perPage" to 30,
            "subjectType" to 0,
        ).toJson()
        val res = app.post(
            "$h5Base/subject/search",
            headers = webHeaders(),
            requestBody = body.toRequestBody(jsonMedia),
        )
        val data = tryParseJson<Envelope<SearchData>>(res.text)?.data
        return data?.items.orEmpty().mapNotNull { it.toCard() }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        refreshMidnight()
        ensureWebToken()
        val detailPath = url.substringAfter("/detail/").substringBefore("?").trim()
        if (detailPath.isEmpty()) return null
        val encoded = URLEncoder.encode(detailPath, "UTF-8")
        val data = tryParseJson<Envelope<DetailData>>(
            app.get("$h5Base/detail?detailPath=$encoded", headers = webHeaders()).text
        )?.data ?: return null
        val subject = data.subject ?: return null
        if (subject.isBlocked() || data.isForbid == true) return null
        val title = subject.title?.trim().orEmpty().ifEmpty { return null }
        val subjectId = subject.subjectId.orEmpty()
        val type = tvTypeOf(subject)
        val year = subject.releaseDate?.take(4)?.toIntOrNull()
        val score = subject.imdbRatingValue?.toDoubleOrNull()?.let { Score.from10(it) }
        val tags = subject.genre?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
        val actors = data.stars.orEmpty().mapNotNull { star ->
            star.name?.takeIf { it.isNotBlank() }?.let {
                Actor(it, star.avatarUrl)
            }
        }
        val trailer = subject.trailer?.videoAddress?.url

        val recommendations = try {
            val recUrl = "$h5Base/subject/detail-rec?subjectId=$subjectId&page=1&perPage=12"
            val recData = tryParseJson<Envelope<SearchData>>(
                app.get(recUrl, headers = webHeaders()).text
            )?.data
            recData?.items.orEmpty().mapNotNull { it.toCard() }
        } catch (_: Exception) {
            emptyList()
        }

        val seasons = data.resource?.seasons.orEmpty()
            .filter { (it.maxEp ?: 0) > 0 }
        val isSeries = type != TvType.Movie || seasons.any { (it.maxEp ?: 0) > 1 }

        return if (!isSeries) {
            val payload = PlayPayload(subjectId, detailPath, 0, 0).toJson()
            newMovieLoadResponse(title, url, TvType.Movie, payload) {
                posterUrl = subject.cover?.url
                this.year = year
                plot = subject.description
                this.score = score
                this.tags = tags
                duration = subject.duration?.div(60)
                this.recommendations = recommendations
                addActors(actors)
                trailer?.let { addTrailer(it) }
            }
        } else {
            val episodes = mutableListOf<com.lagradost.cloudstream3.Episode>()
            val seasonList = seasons.ifEmpty { listOf(Season(1, 1)) }
            for (season in seasonList) {
                val se = season.se ?: 1
                val maxEp = season.maxEp ?: 1
                for (ep in 1..maxEp) {
                    val payload = PlayPayload(subjectId, detailPath, se, ep).toJson()
                    episodes.add(
                        newEpisode(payload) {
                            this.season = se
                            this.episode = ep
                            name = "Episode $ep"
                        }
                    )
                }
            }
            newTvSeriesLoadResponse(title, url, type, episodes) {
                posterUrl = subject.cover?.url
                this.year = year
                plot = subject.description
                this.score = score
                this.tags = tags
                this.recommendations = recommendations
                addActors(actors)
                trailer?.let { addTrailer(it) }
            }
        }
    }

    // ------------------------------------------------------------- playback

    /** Movies are addressed as se/ep 0/0 by the web API but 1/1 by mobile. */
    private fun PlayPayload.variants(): List<PlayPayload> =
        if (ep == 0) listOf(copy(se = 0, ep = 0), copy(se = 1, ep = 1)) else listOf(this)

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (com.lagradost.cloudstream3.utils.ExtractorLink) -> Unit,
    ): Boolean {
        val payload = tryParseJson<PlayPayload>(data) ?: return false
        emittedUrls.clear()
        var found = false
        var captionStreamId: String? = null
        var captionFormat = "MP4"

        // 1) Web /subject/play over raw TLS with the three NBSP headers.
        //    Proven route: full-quality streams for movies and series.
        val raw = try {
            fetchRawPlay(payload)
        } catch (_: Exception) {
            null
        }
        if (raw != null) {
            found = emitStreams(raw, "MovieBox", callback, payload) || found
            val first = raw.streams.orEmpty().firstOrNull { isRealStream(it) }
                ?: raw.dash.orEmpty().firstOrNull { isRealStream(it) }
                ?: raw.hls.orEmpty().firstOrNull { isRealStream(it) }
            captionStreamId = first?.id
            captionFormat = when {
                raw.streams.orEmpty().any { isRealStream(it) } -> "MP4"
                raw.dash.orEmpty().any { isRealStream(it) } -> "DASH"
                else -> "HLS"
            }
        }

        if (!found) {
            // 2) Legacy h5-api route (per-dub subjectIds, streamSignType=0).
            val legacy = try {
                fetchLegacyPlay(payload)
            } catch (_: Exception) {
                null
            }
            if (legacy != null) found = emitStreams(legacy, "MovieBox", callback) || found
        }

        if (!found) {
            // 3) Signed mobile subject-api.
            val mobile = try {
                fetchMobilePlay(payload)
            } catch (_: Exception) {
                null
            }
            if (mobile != null) found = emitStreams(mobile, "MovieBox", callback) || found
        }

        if (!found) {
            // 4) Download-style resource files + detector links (mobile API).
            found = try {
                emitResourceFiles(payload, callback)
            } catch (_: Exception) {
                false
            } || found
            if (!found) {
                found = try {
                    emitDetectorStreams(payload, callback)
                } catch (_: Exception) {
                    false
                } || found
            }
        }

        if (!found) {
            // 5) Plain web play endpoint.
            val web = try {
                fetchWebPlay(payload)
            } catch (_: Exception) {
                null
            }
            if (web != null) found = emitStreams(web, "MovieBox", callback) || found
        }

        // Subtitles (includes Indonesian when available). The caption
        // endpoint needs the stream id + format; the se/ep variant 400s.
        if (!captionStreamId.isNullOrBlank()) {
            try {
                ensureWebToken()
                val capUrl = "https://moviebox26.com/wefeed-h5api-bff/subject/caption" +
                    "?format=$captionFormat&id=${URLEncoder.encode(captionStreamId!!, "UTF-8")}" +
                    "&subjectId=${payload.subjectId}" +
                    "&detail_path=${URLEncoder.encode(payload.detailPath, "UTF-8")}"
                val headers = webHeaders().toMutableMap().apply {
                    put("User-Agent", desktopUa)
                    put("Origin", "https://moviebox26.com")
                    put("Referer", "https://moviebox26.com/play/${payload.detailPath}")
                }
                val captions = tryParseJson<Envelope<CaptionData>>(
                    app.get(capUrl, headers = headers).text
                )?.data?.captions.orEmpty()
                captions.forEach { caption ->
                    val subUrl = caption.url?.takeIf { it.isNotBlank() } ?: return@forEach
                    val label = caption.lanName ?: caption.lan ?: "Subtitle"
                    subtitleCallback(SubtitleFile(label, subUrl))
                }
            } catch (_: Exception) {
            }
        }

        return found
    }

    private val emittedUrls = mutableSetOf<String>()

    private fun isRealStream(stream: StreamItem): Boolean {
        if (stream.url.isNullOrBlank() || stream.vipLocked == true) return false
        val duration = stream.duration ?: 0
        val sizeBytes = stream.size?.replace(",", "")?.toLongOrNull() ?: Long.MAX_VALUE
        // Without the NBSP headers the API answers a 23s placeholder clip:
        // no resolution, tiny duration and size, hosted on macdn /other/.
        if (stream.resolutions.isNullOrBlank() && duration in 1..30 &&
            sizeBytes <= 1_000_000L
        ) return false
        if (stream.url.contains("/preview/", ignoreCase = true)) return false
        if (stream.url.contains("macdn.aoneroom.com/other/", ignoreCase = true)) return false
        return true
    }

    private fun hasRealStreams(data: PlayData?): Boolean {
        if (data == null) return false
        return (data.streams.orEmpty() + data.hls.orEmpty() + data.dash.orEmpty())
            .any { isRealStream(it) }
    }

    private suspend fun emitStreams(
        data: PlayData,
        source: String,
        callback: (com.lagradost.cloudstream3.utils.ExtractorLink) -> Unit,
        payload: PlayPayload? = null,
    ): Boolean {
        var emitted = false
        val playReferer = payload?.let { "https://moviebox26.com/play/${it.detailPath}" }
            ?: "$mainUrl/"
        fun headersFor(stream: StreamItem): Map<String, String> {
            val headers = mutableMapOf(
                "User-Agent" to desktopUa,
                "Referer" to playReferer,
                "Origin" to "https://moviebox26.com",
            )
            val cookie = stream.signCookie?.takeIf { it.isNotBlank() }
            if (cookie != null) {
                headers["Cookie"] = cookie
                stream.signHeaderKey?.takeIf { it.isNotBlank() }?.let { headers[it] = cookie }
            }
            return headers
        }
        fun resLabel(stream: StreamItem): String {
            val res = stream.resolutions?.trim().orEmpty()
            val base = when {
                res.isEmpty() -> "Auto"
                res.all { it.isDigit() } -> "${res}p"
                else -> res
            }
            val codec = stream.codecName?.takeIf { it.isNotBlank() }
                ?.uppercase()?.let { " [$it]" } ?: ""
            return base + codec
        }
        data.streams.orEmpty().filter { isRealStream(it) && emittedUrls.add(it.url!!) }
            .sortedBy { if (it.codecName?.contains("hevc", true) == true) 1 else 0 }
            .forEach { stream ->
            val label = resLabel(stream)
            val streamUrl = stream.url!!
            val linkType = when {
                stream.format.equals("DASH", true) ||
                    streamUrl.contains(".mpd", true) -> ExtractorLinkType.DASH
                stream.format.equals("HLS", true) ||
                    streamUrl.contains(".m3u8", true) -> ExtractorLinkType.M3U8
                else -> ExtractorLinkType.VIDEO
            }
            callback(
                newExtractorLink(
                    source = source,
                    name = "$source $label",
                    url = streamUrl,
                    type = linkType,
                ) {
                    referer = playReferer
                    quality = getQualityFromName(label)
                    this.headers = headersFor(stream)
                }
            )
            emitted = true
        }
        // The real CDN path can hide base64-encoded inside signCookie while
        // url points at a short dummy clip; emit it as DASH/HLS too.
        (data.streams.orEmpty() + data.hls.orEmpty() + data.dash.orEmpty()).forEach { stream ->
            val cookie = stream.signCookie ?: return@forEach
            val encoded = Regex("[A-Za-z0-9+/=_-]{40,}").findAll(cookie)
                .map { it.value }.maxByOrNull { it.length } ?: return@forEach
            val decoded = try {
                String(Base64.decode(encoded, Base64.DEFAULT or Base64.URL_SAFE), Charsets.UTF_8)
            } catch (_: Exception) {
                return@forEach
            }
            if (!decoded.startsWith("http")) return@forEach
            val base = if (decoded.endsWith("/")) decoded else "$decoded/"
            listOf("index.mpd" to ExtractorLinkType.DASH, "index.m3u8" to ExtractorLinkType.M3U8)
                .forEach { (file, type) ->
                    val hiddenUrl = base + file
                    if (emittedUrls.add(hiddenUrl)) {
                        callback(
                            newExtractorLink(
                                source = source,
                                name = "$source ${if (type == ExtractorLinkType.DASH) "DASH" else "HLS"}",
                                url = hiddenUrl,
                                type = type,
                            ) {
                                referer = "$mainUrl/"
                                headers = headersFor(stream)
                            }
                        )
                        emitted = true
                    }
                }
        }
        data.hls.orEmpty().filter { isRealStream(it) && emittedUrls.add(it.url!!) }.forEach { stream ->
            callback(
                newExtractorLink(
                    source = source,
                    name = "$source HLS ${resLabel(stream)}",
                    url = stream.url!!,
                    type = ExtractorLinkType.M3U8,
                ) {
                    referer = "$mainUrl/"
                    this.headers = headersFor(stream)
                }
            )
            emitted = true
        }
        data.dash.orEmpty().filter { isRealStream(it) && emittedUrls.add(it.url!!) }.forEach { stream ->
            callback(
                newExtractorLink(
                    source = source,
                    name = "$source DASH ${resLabel(stream)}",
                    url = stream.url!!,
                    type = ExtractorLinkType.DASH,
                ) {
                    referer = "$mainUrl/"
                    this.headers = headersFor(stream)
                }
            )
            emitted = true
        }
        return emitted
    }

    private suspend fun emitResourceFiles(
        payload: PlayPayload,
        callback: (com.lagradost.cloudstream3.utils.ExtractorLink) -> Unit,
    ): Boolean {
        ensureGuestToken()
        val resolutions = listOf(1080, 720, 480, 360)
        var emitted = false
        for (resolution in resolutions) {
            for (page in 1..5) {
                val path = if (payload.ep == 0) {
                    "resource?subjectId=${payload.subjectId}&page=$page" +
                        "&perPage=20&resolution=$resolution&isVip=true"
                } else {
                    "resource/v2?subjectId=${payload.subjectId}&page=$page&perPage=20" +
                        "&all=0&startPosition=1&endPosition=1&pagerMode=2" +
                        "&resolution=$resolution&se=${payload.se}" +
                        "&epFrom=${payload.ep}&epTo=${payload.ep}&isVip=true"
                }
                val url = "https://api3.aoneroom.com/wefeed-mobile-bff/subject-api/$path"
                val data = try {
                    val res = app.get(url, headers = mobileHeaders(url, "IN", "Asia/Calcutta"))
                    tryParseJson<Envelope<ResourceData>>(res.text)?.data
                } catch (_: Exception) {
                    null
                } ?: break
                val files = data.list.orEmpty().filter { file ->
                    !file.resourceLink.isNullOrBlank() &&
                        !file.resourceLink.contains("macdn.aoneroom.com/other/", true) &&
                        !file.resourceLink.contains("/preview/", true) &&
                        (payload.ep == 0 || (file.se == payload.se && file.ep == payload.ep))
                }
                if (files.isEmpty()) break
                files.forEach { file ->
                    val label = file.resolution?.takeIf { it.isNotBlank() } ?: "${resolution}p"
                    callback(
                        newExtractorLink(
                            source = "MovieBox",
                            name = "MovieBox $label",
                            url = file.resourceLink!!,
                            type = ExtractorLinkType.VIDEO,
                        ) {
                            quality = getQualityFromName(label)
                            headers = mapOf("User-Agent" to playUa)
                        }
                    )
                    emitted = true
                }
                if (emitted) break
            }
            if (emitted) break
        }
        return emitted
    }

    private suspend fun fetchLegacyPlay(payload: PlayPayload): PlayData? {
        ensureWebToken()
        val detailUrl = "https://h5-api.aoneroom.com/wefeed-h5api-bff/detail" +
            "?detailPath=${URLEncoder.encode(payload.detailPath, "UTF-8")}"
        val detail = try {
            tryParseJson<Envelope<DetailData>>(
                app.get(detailUrl, headers = webHeaders()).text
            )?.data
        } catch (_: Exception) {
            null
        }
        val dubIds = detail?.subject?.dubs.orEmpty()
            .mapNotNull { it.subjectId?.takeIf { id -> id.isNotBlank() } }
            .ifEmpty { listOf(payload.subjectId) }
        for (dubId in dubIds) {
            for (variant in payload.variants()) {
                val spaReferer = "https://123movienow.cc/spa/videoPlayPage/movies/" +
                    "${payload.detailPath}?id=$dubId&type=/movie/detail" +
                    "&detailSe=${variant.se}&detailEp=${variant.ep}&lang=en"
                val headers = mapOf(
                    "Accept" to "application/json",
                    "User-Agent" to webUa,
                    "X-Client-Info" to """{"timezone":"Asia/Jakarta"}""",
                    "X-Vip-Restrict" to "0",
                    "X-Forwarded-For" to "1.1.1.1",
                    "CF-Connecting-IP" to "1.1.1.1",
                    "X-Real-IP" to "1.1.1.1",
                    "Referer" to spaReferer,
                )
                val url = "https://h5-api.aoneroom.com/wefeed-h5api-bff/subject/play" +
                    "?subjectId=$dubId&se=${variant.se}&ep=${variant.ep}" +
                    "&detailPath=${URLEncoder.encode(payload.detailPath, "UTF-8")}" +
                    "&streamSignType=0"
                val data = try {
                    tryParseJson<Envelope<PlayData>>(app.get(url, headers = headers).text)?.data
                } catch (_: Exception) {
                    null
                }
                if (hasRealStreams(data)) return data
            }
        }
        return null
    }

    private fun isNoticeUrl(url: String): Boolean {
        val u = url.lowercase()
        return u.contains("macdn.aoneroom.com/other/") || u.contains("/notice.mp4") ||
            u.contains("/preview/")
    }

    private suspend fun fetchDetectorData(subjectId: String): DetectorData? {
        val attempts = listOf(
            Triple("IN", "Asia/Calcutta", false to true),
            Triple("US", "America/New_York", true to true),
            Triple("ID", "Asia/Jakarta", false to false),
        )
        for ((region, timezone, flags) in attempts) {
            val url = "https://api3.aoneroom.com/wefeed-mobile-bff/subject-api/get" +
                "?subjectId=$subjectId"
            try {
                val res = app.get(
                    url,
                    headers = mobileHeaders(url, region, timezone, flags.first, flags.second),
                )
                val data = tryParseJson<Envelope<DetectorData>>(res.text)?.data
                if (!data?.resourceDetectors.isNullOrEmpty()) return data
                if (data != null && !data.dubs.isNullOrEmpty()) return data
            } catch (_: Exception) {
            }
        }
        return null
    }

    /**
     * Detector links: subject-api/get carries resourceDetectors[].resolutionList[]
     * with the real signed CDN files even when play-info answers with the dummy
     * clip. Parent movie entries may have none; their dubs point at per-language
     * subjects that do. Notice entries are retried through resource-position/v2
     * with the real resourceId and the dummy URL as failUrl.
     */
    private suspend fun emitDetectorStreams(
        payload: PlayPayload,
        callback: (com.lagradost.cloudstream3.utils.ExtractorLink) -> Unit,
    ): Boolean {
        ensureGuestToken()
        var emitted = false
        val queue = ArrayDeque<Pair<String, String?>>()
        queue.add(payload.subjectId to null)
        var visited = 0
        while (queue.isNotEmpty() && visited < 13) {
            val (subjectId, language) = queue.removeFirst()
            visited++
            val data = fetchDetectorData(subjectId) ?: continue
            val entries = data.resourceDetectors.orEmpty()
                .flatMap { it.resolutionList.orEmpty() }
                .filter { entry ->
                    payload.ep == 0 ||
                        (entry.se == payload.se && entry.ep == payload.ep)
                }
            for (entry in entries) {
                val link = entry.resourceLink?.takeIf { it.isNotBlank() }
                    ?: entry.url?.takeIf { it.isNotBlank() } ?: continue
                val duration = entry.duration ?: 0
                val sizeBytes = entry.size?.replace(",", "")?.toLongOrNull() ?: 0L
                val notice = isNoticeUrl(link) ||
                    (duration in 1..900) ||
                    (sizeBytes in 1..1_500_000L)
                if (notice) {
                    val resourceId = entry.resourceId?.takeIf { it.isNotBlank() }
                        ?: entry.id?.takeIf { it.isNotBlank() } ?: continue
                    if (emitResourcePosition(subjectId, resourceId, link, entry, callback)) {
                        emitted = true
                    }
                    continue
                }
                if (!emittedUrls.add(link)) continue
                val label = entry.resolution?.takeIf { it.isNotBlank() }
                    ?.let { if (it.endsWith("p")) it else "${it}p" } ?: "Auto"
                val type = when {
                    link.contains(".mpd", true) -> ExtractorLinkType.DASH
                    link.contains(".m3u8", true) -> ExtractorLinkType.M3U8
                    else -> ExtractorLinkType.VIDEO
                }
                callback(
                    newExtractorLink(
                        source = "MovieBox",
                        name = "MovieBox $label" +
                            (language?.let { " $it" } ?: ""),
                        url = link,
                        type = type,
                    ) {
                        quality = getQualityFromName(label)
                        headers = mapOf("User-Agent" to playUa)
                    }
                )
                emitted = true
            }
            if (!emitted && payload.ep == 0) {
                val dubs = data.dubs.orEmpty() + data.subject?.dubs.orEmpty()
                for (dub in dubs) {
                    val dubId = dub.subjectId?.takeIf { it.isNotBlank() } ?: continue
                    if (dubId != subjectId) queue.add(dubId to dub.lanName)
                }
            }
            if (emitted) break
        }
        return emitted
    }

    private suspend fun emitResourcePosition(
        subjectId: String,
        resourceId: String,
        failUrl: String,
        entry: DetectorEntry,
        callback: (com.lagradost.cloudstream3.utils.ExtractorLink) -> Unit,
    ): Boolean {
        val query = "subjectId=${URLEncoder.encode(subjectId, "UTF-8")}" +
            "&resourceId=${URLEncoder.encode(resourceId, "UTF-8")}" +
            "&failUrl=${URLEncoder.encode(failUrl, "UTF-8")}" +
            "&failCode=404&resourceNum=0&isVip=true"
        val attempts = listOf(
            Triple("IN", "Asia/Calcutta", false to true),
            Triple("US", "America/New_York", true to true),
        )
        for ((region, timezone, flags) in attempts) {
            val url = "https://api3.aoneroom.com/wefeed-mobile-bff/subject-api/" +
                "resource-position/v2?$query"
            val text = try {
                app.get(
                    url,
                    headers = mobileHeaders(url, region, timezone, flags.first, flags.second),
                ).text
            } catch (_: Exception) {
                continue
            }
            val urls = Regex("""https?://[^"\\s]+""").findAll(text)
                .map { it.value.replace("\u0026", "&").replace("\\/", "/") }
                .filter { candidate ->
                    (candidate.contains(".mp4", true) ||
                        candidate.contains(".m3u8", true) ||
                        candidate.contains(".mpd", true) ||
                        candidate.contains(".mkv", true)) &&
                        !isNoticeUrl(candidate)
                }
                .distinct()
            var emitted = false
            for (streamUrl in urls) {
                if (!emittedUrls.add(streamUrl)) continue
                val label = entry.resolution?.takeIf { it.isNotBlank() }
                    ?.let { if (it.endsWith("p")) it else "${it}p" } ?: "Auto"
                val type = when {
                    streamUrl.contains(".mpd", true) -> ExtractorLinkType.DASH
                    streamUrl.contains(".m3u8", true) -> ExtractorLinkType.M3U8
                    else -> ExtractorLinkType.VIDEO
                }
                callback(
                    newExtractorLink(
                        source = "MovieBox",
                        name = "MovieBox $label",
                        url = streamUrl,
                        type = type,
                    ) {
                        quality = getQualityFromName(label)
                        headers = mapOf("User-Agent" to playUa)
                    }
                )
                emitted = true
            }
            if (emitted) return true
        }
        return false
    }

    private suspend fun fetchWebPlay(payload: PlayPayload): PlayData? {
        ensureWebToken()
        for (variant in payload.variants()) {
            val data = fetchWebPlayVariant(variant)
            if (data != null) return data
        }
        return null
    }

    private suspend fun fetchWebPlayVariant(payload: PlayPayload): PlayData? {
        // Web-player domains used by working clients; the visitor token rides
        // along via webHeaders, referer is the watch site.
        val domains = listOf(
            "https://movieboxwatch.com",
            "https://movie-box.co",
            "https://h5-api.aoneroom.com",
            "https://moviebox.ph",
            "https://movieboxonline.net",
        )
        for (domain in domains) {
            val url = "$domain/wefeed-h5api-bff/subject/play?subjectId=${payload.subjectId}" +
                "&detailPath=${URLEncoder.encode(payload.detailPath, "UTF-8")}" +
                "&se=${payload.se}&ep=${payload.ep}"
            val headers = webHeaders().toMutableMap().apply {
                put("X-Forwarded-For", "1.1.1.1")
                put("CF-Connecting-IP", "1.1.1.1")
                put("X-Real-IP", "1.1.1.1")
                put("Referer", "https://movieboxwatch.com/")
            }
            val data = try {
                tryParseJson<Envelope<PlayData>>(app.get(url, headers = headers).text)?.data
            } catch (_: Exception) {
                null
            }
            if (hasRealStreams(data)) return data
        }
        return null
    }

    // ------------------------------------------- signed mobile subject-api

    private val deviceId: String = UUID.randomUUID().toString().replace("-", "")

    private fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun signingKey(): ByteArray {
        // Shared app signing key (base64 wrapped twice, as shipped in the app).
        val wrapped = "NzZpUmwwN3MweFNOOWpxbUVXQXQ3OUVCSlp1bElRSXNWNjRGWnIyTw=="
        val once = Base64.decode(wrapped, Base64.DEFAULT)
        return Base64.decode(once, Base64.DEFAULT)
    }

    private fun clientToken(timestamp: Long): String =
        "$timestamp,${md5Hex(timestamp.toString().reversed().toByteArray(Charsets.UTF_8))}"

    private fun signature(url: String, timestamp: Long): String {
        val uri = URI(url)
        val query = uri.rawQuery?.split("&")?.sorted()?.joinToString("&").orEmpty()
        val canonicalUrl = if (query.isEmpty()) uri.path else "${uri.path}?$query"
        val canonical = "GET\napplication/json\napplication/json\n\n$timestamp\n\n$canonicalUrl"
        val mac = Mac.getInstance("HmacMD5")
        mac.init(SecretKeySpec(signingKey(), "HmacMD5"))
        val signed = Base64.encodeToString(
            mac.doFinal(canonical.toByteArray(Charsets.UTF_8)),
            Base64.NO_WRAP,
        )
        return "$timestamp|2|$signed"
    }

    private fun clientBuild(): String {
        val now = System.currentTimeMillis()
        val ident = "${now / 1000}${(now % 1000).toString().padStart(3, '0')}000" +
            (0..999).random().toString()
        val secret = "03d4b741632d136bc23e2de4c6adcdb7712f1980b619c183221801730bbd0410"
        return "$ident.${md5Hex((secret + "oneroom" + ident).toByteArray(Charsets.UTF_8))}"
    }

    private fun mobileHeaders(
        url: String,
        region: String,
        timezone: String,
        legacyIdentity: Boolean = false,
        withheldViewer: Boolean = false,
    ): Map<String, String> {
        val timestamp = System.currentTimeMillis()
        val buildTag = clientBuild()
        val info = if (legacyIdentity) {
            """{"package_name":"com.community.oneroom","version_name":"4.0.01.0813.03","version_code":50020119,"os":"android","os_version":"14","install_ch":"ps","device_id":"$deviceId","install_store":"ps","gaid":"1b2212c1-dadf-43c3-a0c8-bd6ce48ae22d","brand":"Google","model":"Pixel 8","system_language":"en","net":"NETWORK_WIFI","region":"US","timezone":"$timezone","sp_code":"40401","X-Play-Mode":"2","X-Client-Build":"$buildTag"}"""
        } else {
            """{"package_name":"com.community.oneroom","version_name":"4.0.03.1028.03","version_code":50020133,"os":"android","os_version":"14","device_id":"$deviceId","install_store":"official","gaid":"1b2212c1-dadf-43c3-a0c8-bd6ce48ae22d","brand":"Google","model":"Pixel 8","system_language":"en","net":"NETWORK_WIFI","region":"$region","timezone":"$timezone","sp_code":"21403","X-Client-Build":"$buildTag"}"""
        }
        val headers = mutableMapOf(
            "User-Agent" to "com.community.oneroom/50020133 (Linux; U; Android 14; en_IN; Pixel 8; Build/UD1A.230803.041; Cronet/145.0.7582.0)",
            "Accept" to "application/json",
            "Content-Type" to "application/json",
            "x-client-token" to clientToken(timestamp),
            "x-tr-signature" to signature(url, timestamp),
            "x-client-info" to info,
            "x-client-status" to "0",
            "x-play-mode" to "2",
            "x-client-build" to buildTag,
            "x-forwarded-for" to "1.1.1.1",
        )
        if (withheldViewer) headers["cloudfront-viewer-address"] = "0.0.0.0:443"
        guestToken?.let { headers["Authorization"] = "Bearer $it" }
        return headers
    }

    @Volatile private var guestToken: String? = null
    @Volatile private var guestTokenAt: Long = 0L

    private suspend fun ensureGuestToken() {
        val now = System.currentTimeMillis()
        if (!guestToken.isNullOrBlank() && now - guestTokenAt < 3_600_000) return
        val ping = "https://apig.inmoviebox.com/wefeed-mobile-bff/tab/ranking-list" +
            "?tabId=0&categoryType=4516404531735022304&page=1&perPage=1"
        try {
            val res = app.get(ping, headers = mobileHeaders(ping, "IN", "Asia/Calcutta"))
            val xUser = res.headers["x-user"] ?: res.headers["X-User"]
            val token = xUser?.let { tryParseJson<Map<String, String>>(it)?.get("token") }
            if (!token.isNullOrBlank()) {
                guestToken = token
                guestTokenAt = now
            }
        } catch (_: Exception) {
        }
    }

    private suspend fun fetchMobilePlay(payload: PlayPayload): PlayData? {
        ensureGuestToken()
        val attempts = listOf(
            Triple("ID", "Asia/Jakarta", false to false),
            Triple("IN", "Asia/Calcutta", false to true),
            Triple("US", "America/New_York", true to false),
            Triple("US", "America/New_York", true to true),
        )
        for (variant in payload.variants())
        for ((region, timezone, flags) in attempts) {
            val url = "https://api3.aoneroom.com/wefeed-mobile-bff/subject-api/play-info/v2" +
                "?subjectId=${variant.subjectId}&se=${variant.se}&ep=${variant.ep}"
            try {
                val res = app.get(
                    url,
                    headers = mobileHeaders(url, region, timezone, flags.first, flags.second),
                )
                val data = tryParseJson<Envelope<PlayData>>(res.text)?.data
                if (hasRealStreams(data)) return data
            } catch (_: Exception) {
            }
        }
        return null
    }

    // ------------------------------------------- web play (raw TLS, NBSP)

    private val playSites = listOf(
        "https://moviebox26.com",
        "https://mzfi.me",
        "https://netnaija.film",
        "https://movieboxhd.net",
        "https://123moviesfree.club",
    )

    private fun playRawHeaders(site: String, payload: PlayPayload): Map<String, String> {
        val nbsp = "\u00A0"
        val headers = mutableMapOf(
            "Accept" to "application/json",
            "Origin" to site,
            "Referer" to "$site/play/${payload.detailPath}",
            "User-Agent" to desktopUa,
            "X-Request-Lang" to "en",
            "X-Client-Info" to "{\"timezone\":\"Asia/Jakarta\"}",
            // All three are required; missing any one (e.g. x-fetch-thief1)
            // makes the server answer the 23-second placeholder clip.
            "x-fetc-url" to "h5sec$nbsp",
            "x-fetch-thief" to "everyday$nbsp",
            "x-fetch-thief1" to "everyday1$nbsp",
        )
        webToken?.takeIf { it.isNotBlank() }?.let { headers["Authorization"] = "Bearer $it" }
        return headers
    }

    private suspend fun fetchRawPlay(payload: PlayPayload): PlayData? {
        ensureWebToken()
        for (variant in payload.variants()) {
            val data = fetchRawPlayVariant(variant)
            if (data != null) return data
        }
        return null
    }

    private suspend fun fetchRawPlayVariant(payload: PlayPayload): PlayData? {
        for (site in playSites) {
            try {
                val url = "$site/wefeed-h5api-bff/subject/play" +
                    "?subjectId=${URLEncoder.encode(payload.subjectId, "UTF-8")}" +
                    "&se=${payload.se}&ep=${payload.ep}&seep=all" +
                    "&detailPath=${URLEncoder.encode(payload.detailPath, "UTF-8")}" +
                    "&streamSignType=1" +
                    "&supportCodecs%5Bh264%5D=1&supportCodecs%5Bhevc%5D=2"
                var resp = httpsGetRawUtf8Headers(url, playRawHeaders(site, payload))
                if (resp.code == 400 || resp.code == 401 ||
                    resp.body.contains("invalid token", ignoreCase = true)
                ) {
                    ensureWebToken(force = true)
                    resp = httpsGetRawUtf8Headers(url, playRawHeaders(site, payload))
                }
                val data = tryParseJson<Envelope<PlayData>>(resp.body)?.data
                if (data?.vipLocked != true && hasRealStreams(data)) return data
            } catch (_: Exception) {
            }
        }
        return null
    }

    private data class RawHttpResponse(
        val code: Int,
        val headers: Map<String, List<String>>,
        val body: String,
    )

    /**
     * HTTPS/1.1 GET over a verified TLS socket, preserving exact UTF-8
     * header bytes. OkHttp rejects or trims the trailing NBSP (U+00A0,
     * UTF-8 C2 A0) that /subject/play requires; writing ISO-8859-1 would
     * send a single 0xA0 byte instead. Handles chunked, gzip, redirects.
     */
    private fun httpsGetRawUtf8Headers(
        urlStr: String,
        headers: Map<String, String>,
        redirectsLeft: Int = 3,
    ): RawHttpResponse {
        val uri = URI(urlStr)
        val host = uri.host ?: return RawHttpResponse(0, emptyMap(), "")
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
            val verifier = HttpsURLConnection.getDefaultHostnameVerifier()
            if (!verifier.verify(host, tls.session)) {
                throw SSLHandshakeException("TLS hostname verification failed for $host")
            }

            val req = StringBuilder()
            req.append("GET ").append(path).append(" HTTP/1.1\r\n")
            req.append("Host: ").append(host).append("\r\n")
            req.append("Connection: close\r\n")
            req.append("Accept-Encoding: identity\r\n")
            for ((k, v) in headers) {
                req.append(k).append(": ").append(v).append("\r\n")
            }
            req.append("\r\n")
            tls.outputStream.apply {
                write(req.toString().toByteArray(StandardCharsets.UTF_8))
                flush()
            }

            val raw = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val read = tls.inputStream.read(buffer)
                if (read == -1) break
                raw.write(buffer, 0, read)
            }
            val all = raw.toByteArray()
            val sep = findHeaderSeparator(all)
            if (sep == -1) return RawHttpResponse(0, emptyMap(), "")

            val headerLines = String(all, 0, sep, StandardCharsets.ISO_8859_1).split("\r\n")
            val statusCode = headerLines.firstOrNull()?.split(" ")?.getOrNull(1)?.toIntOrNull() ?: 0
            val respHeaders = mutableMapOf<String, MutableList<String>>()
            for (i in 1 until headerLines.size) {
                val line = headerLines[i]
                val colon = line.indexOf(':')
                if (colon > 0) {
                    respHeaders.getOrPut(line.substring(0, colon).trim()) { mutableListOf() }
                        .add(line.substring(colon + 1).trim())
                }
            }
            fun respHeader(name: String): String? = respHeaders.entries
                .firstOrNull { it.key.equals(name, ignoreCase = true) }
                ?.value?.joinToString(",")?.lowercase(Locale.ROOT)

            if (statusCode in listOf(301, 302, 303, 307, 308) && redirectsLeft > 0) {
                val location = respHeaders.entries
                    .firstOrNull { it.key.equals("Location", ignoreCase = true) }
                    ?.value?.firstOrNull()
                if (!location.isNullOrBlank()) {
                    return httpsGetRawUtf8Headers(
                        uri.resolve(location).toString(), headers, redirectsLeft - 1,
                    )
                }
            }

            var bodyBytes = all.copyOfRange(sep + 4, all.size)
            if (respHeader("Transfer-Encoding")?.contains("chunked") == true) {
                bodyBytes = decodeChunked(bodyBytes)
            }
            if (respHeader("Content-Encoding")?.contains("gzip") == true) {
                bodyBytes = GZIPInputStream(ByteArrayInputStream(bodyBytes)).use { it.readBytes() }
            }
            return RawHttpResponse(statusCode, respHeaders, String(bodyBytes, StandardCharsets.UTF_8))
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
            val size = String(data, i, lineEnd - i, StandardCharsets.US_ASCII)
                .substringBefore(";").trim().toIntOrNull(16) ?: break
            if (size == 0) break
            val start = lineEnd + 2
            val end = (start + size).coerceAtMost(data.size)
            out.write(data, start, end - start)
            i = end + 2
        }
        return out.toByteArray()
    }

}
