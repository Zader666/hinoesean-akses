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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLSocketFactory

/**
 * MovieBox provider written from scratch for the HinoeSean Akses repository.
 *
 * Catalog (home/search/detail) uses the MovieBox web (H5) API.
 * Playback tries, in order:
 *  1. the signed mobile subject-api (api3.aoneroom.com),
 *  2. web mirrors over a raw TLS socket (they expect header values OkHttp
 *     refuses to send),
 *  3. the plain web play endpoint.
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

        // 0) Legacy h5-api route (proven 2026-12-10): per-dub subjectIds,
        //    streamSignType=0, X-Vip-Restrict, region headers, no auth.
        val legacy = try {
            fetchLegacyPlay(payload)
        } catch (_: Exception) {
            null
        }
        if (legacy != null) found = emitStreams(legacy, "MovieBox", callback) || found

        // 1) Web mirrors over raw TLS (header values OkHttp cannot send),
        //    resolving the subject's detailPath on the mirror first.
        val mirror = try {
            fetchMirrorPlay(payload)
        } catch (_: Exception) {
            null
        }
        if (mirror != null) found = emitStreams(mirror, "MovieBox", callback) || found

        // 2) Signed mobile subject-api (also collected, deduped by URL).
        run {
            val mobile = try {
                fetchMobilePlay(payload)
            } catch (_: Exception) {
                null
            }
            if (mobile != null) found = emitStreams(mobile, "MovieBox", callback) || found
        }

        // 3) Download-style resource files from the mobile API.
        run {
            val resourceFound = try {
                emitResourceFiles(payload, callback)
            } catch (_: Exception) {
                false
            }
            found = resourceFound || found
        }

        // 3b) Detector/resource-position endpoints (movie failover).
        run {
            val detectorFound = try {
                emitDetectorStreams(payload, callback)
            } catch (_: Exception) {
                false
            }
            found = detectorFound || found
        }

        // 4) Plain web play endpoint.
        if (!found) {
            val web = try {
                fetchWebPlay(payload)
            } catch (_: Exception) {
                null
            }
            if (web != null) found = emitStreams(web, "MovieBox", callback) || found
        }

        // Subtitles from the web API (includes Indonesian when available).
        try {
            ensureWebToken()
            val capUrl = "$h5Base/subject/caption?subjectId=${payload.subjectId}" +
                "&detailPath=${URLEncoder.encode(payload.detailPath, "UTF-8")}" +
                "&se=${payload.se}&ep=${payload.ep}"
            val captions = tryParseJson<Envelope<CaptionData>>(
                app.get(capUrl, headers = webHeaders()).text
            )?.data?.captions.orEmpty()
            captions.forEach { caption ->
                val subUrl = caption.url?.takeIf { it.isNotBlank() } ?: return@forEach
                val label = caption.lanName ?: caption.lan ?: "Subtitle"
                subtitleCallback(SubtitleFile(label, subUrl))
            }
        } catch (_: Exception) {
        }

        return found
    }

    private val emittedUrls = mutableSetOf<String>()

    private fun isRealStream(stream: StreamItem): Boolean {
        if (stream.url.isNullOrBlank() || stream.vipLocked == true) return false
        val duration = stream.duration ?: 0
        val blankRes = stream.resolutions.isNullOrBlank()
        // The API answers region-blocked requests with a short placeholder clip.
        if (blankRes && duration in 1..120) return false
        if (stream.url.contains("/preview/", ignoreCase = true)) return false
        if (stream.url.contains("macdn.aoneroom.com/other/", ignoreCase = true)) return false
        if (duration in 1..900) return false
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
    ): Boolean {
        var emitted = false
        fun headersFor(stream: StreamItem): Map<String, String> {
            val headers = mutableMapOf(
                "User-Agent" to playUa,
                "Referer" to "$mainUrl/",
            )
            val cookie = stream.signCookie?.takeIf { it.isNotBlank() }
            if (cookie != null) {
                headers[stream.signHeaderKey?.takeIf { it.isNotBlank() } ?: "Cookie"] = cookie
            }
            return headers
        }
        data.streams.orEmpty().filter { isRealStream(it) && emittedUrls.add(it.url!!) }
            .sortedBy { if (it.codecName?.contains("hevc", true) == true) 1 else 0 }
            .forEach { stream ->
            val label = stream.resolutions?.takeIf { it.isNotBlank() } ?: "Auto"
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
                    referer = "$mainUrl/"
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
                    name = "$source HLS",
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
                    name = "$source DASH",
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

    // ------------------------------------------------- web mirrors (raw TLS)

    private val mirrorSites = listOf(
        "https://mzfi.me",
        "https://netnaija.film",
        "https://movieboxhd.net",
        "https://123moviesfree.club",
        "https://h5-api.aoneroom.com",
    )

    @Volatile private var playerSite: String? = null

    private fun mirrorSitesResolved(): List<String> {
        if (playerSite == null) {
            try {
                val body = rawHttpsGet(
                    "https://h5-api.aoneroom.com",
                    "/wefeed-h5api-bff/media-player/get-domain?host=moviebox.ph",
                    "https://h5-api.aoneroom.com/",
                )
                val domain = body?.let { tryParseJson<Envelope<String>>(it)?.data }
                    ?.trimEnd('/')
                if (!domain.isNullOrBlank() && domain.startsWith("https://")) {
                    playerSite = domain
                }
            } catch (_: Exception) {
            }
        }
        return (listOfNotNull(playerSite) + mirrorSites).distinct()
    }

    private fun fetchMirrorPlay(payload: PlayPayload): PlayData? {
        for (variant in payload.variants()) {
            val data = fetchMirrorPlayVariant(variant)
            if (data != null) return data
        }
        return null
    }

    private fun fetchMirrorPlayVariant(payload: PlayPayload): PlayData? {
        for (site in mirrorSitesResolved()) {
            try {
                // The subject may live under a different detailPath on this mirror.
                var detailPath = payload.detailPath
                val detailBody = rawHttpsGet(
                    site,
                    "/wefeed-h5api-bff/detail?subjectId=${payload.subjectId}",
                    "$site/",
                )
                val resolved = detailBody
                    ?.let { tryParseJson<Envelope<DetailData>>(it)?.data?.subject?.detailPath }
                if (!resolved.isNullOrBlank()) detailPath = resolved

                val path = "/wefeed-h5api-bff/subject/play?subjectId=${payload.subjectId}" +
                    "&se=${payload.se}&ep=${payload.ep}" +
                    "&detailPath=${URLEncoder.encode(detailPath, "UTF-8")}" +
                    "&streamSignType=1&supportCodecs%5Bhevc%5D=1&supportCodecs%5Bh264%5D=1"
                val referer = "$site/spa/videoPlayPage/movies/$detailPath" +
                    "?id=${payload.subjectId}&type=/movie/detail" +
                    "&detailSe=${payload.se}&detailEp=${payload.ep}&lang=en"
                val body = rawHttpsGet(site, path, referer) ?: continue
                val data = tryParseJson<Envelope<PlayData>>(body)?.data
                if (hasRealStreams(data)) return data
            } catch (_: Exception) {
            }
        }
        return null
    }

    /**
     * Minimal HTTP/1.1 GET over a raw TLS socket. The mirror API expects
     * header values ending in a non-breaking space, which OkHttp rejects,
     * so the request line and headers are written by hand as ISO-8859-1.
     */
    private fun rawHttpsGet(site: String, path: String, referer: String): String? {
        val host = URI(site).host ?: return null
        val nbsp = "\u00A0"
        val request = buildString {
            append("GET $path HTTP/1.1\r\n")
            append("Host: $host\r\n")
            append("User-Agent: $webUa\r\n")
            append("Accept: application/json\r\n")
            append("Referer: $referer\r\n")
            append("x-fetc-url: h5sec$nbsp\r\n")
            append("x-fetch-thief: everyday$nbsp\r\n")
            append("X-Client-Info: {\"timezone\":\"Asia/Kolkata\",\"country\":\"IN\"}\r\n")
            webToken?.let { append("Authorization: Bearer $it\r\n") }
            append("Connection: close\r\n")
            append("\r\n")
        }
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        factory.createSocket(host, 443).use { socket ->
            socket.soTimeout = 8_000
            socket.getOutputStream().apply {
                write(request.toByteArray(Charsets.ISO_8859_1))
                flush()
            }
            val reader = BufferedReader(
                InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1)
            )
            val statusLine = reader.readLine() ?: return null
            if (!statusLine.contains(" 200")) return null
            var chunked = false
            var contentLength = -1
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val lower = line.lowercase()
                if (lower.startsWith("transfer-encoding:") && lower.contains("chunked")) {
                    chunked = true
                }
                if (lower.startsWith("content-length:")) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: -1
                }
            }
            val body = StringBuilder()
            if (chunked) {
                while (true) {
                    val sizeLine = reader.readLine() ?: break
                    val size = sizeLine.trim().toIntOrNull(16) ?: break
                    if (size == 0) break
                    val buffer = CharArray(size)
                    var read = 0
                    while (read < size) {
                        val n = reader.read(buffer, read, size - read)
                        if (n < 0) break
                        read += n
                    }
                    body.append(buffer, 0, read)
                    reader.readLine() // trailing CRLF after each chunk
                }
            } else if (contentLength > 0) {
                val buffer = CharArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = reader.read(buffer, read, contentLength - read)
                    if (n < 0) break
                    read += n
                }
                body.append(buffer, 0, read)
            } else {
                var line = reader.readLine()
                while (line != null) {
                    body.append(line)
                    line = reader.readLine()
                }
            }
            return body.toString().takeIf { it.isNotBlank() }
        }
    }
}
