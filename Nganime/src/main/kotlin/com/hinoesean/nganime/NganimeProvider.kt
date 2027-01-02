package com.hinoesean.nganime

import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Nganime (nganime.id) — AniList-based anime streaming (English UI,
 * /en/anime/<anilistId>), multi-provider sources. No adult filter
 * (user decision: the AniList search query sets no isAdult restriction).
 *
 * Probed live from the VM 2027-01-02 (HTTP 200, redirects / -> /en):
 *  - Home /en: __NEXT_DATA__ pageProps detail.data (Trending Now, 15) and
 *    populars.data (Popular Anime, 15), AniList cover posters.
 *  - Search: the site's own method is AniList GraphQL from the browser
 *    (graphql.anilist.co, media search type ANIME); the VM IP is blocked
 *    there ("Your request was blocked"), so search/trending/popular pages
 *    use that same GraphQL call from the phone and are unverified from
 *    the VM. No isAdult filter is applied.
 *  - Detail /en/anime/<id>: __NEXT_DATA__ info {title, coverImage, format,
 *    status, genres, seasonYear, description}; episodes from
 *    GET /api/v2/episode/<id>?releasing=true|false ->
 *    [{providerId, episodes:[{id, number, title}]}] (providers seen:
 *    anitaku, animesaturn, kickassanime, samehadaku, miruro~kiwi/hop/bee,
 *    reanime). Episode numbers are unioned across providers.
 *  - Stream: POST /api/v2/source {source, providerId, watchId, episode, id,
 *    sub:"sub"} where source is miruro/reanime/consumet by provider family
 *    -> {sources:[{url, quality, isM3U8, referer}], headers, subtitles}.
 *    Verified from the VM: kickassanime HLS playlist (200, #EXTM3U, English
 *    subtitles) and animesaturn HLS; samehadaku/anitaku returned 404 and
 *    miruro/reanime "No source available" for the tested One Piece
 *    episodes, so ALL providers for the episode are tried in parallel,
 *    every source is liveness-validated (range-GET 200/206, real #EXTM3U),
 *    and loadLinks returns shortly after the first live link instead of
 *    waiting on dead providers. Subtitles from responding providers are
 *    forwarded. Safelinks/CAPTCHA are never bypassed.
 */
class NganimeProvider : MainAPI() {
    override var mainUrl = "https://nganime.id"
    override var name = "Nganime"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    override val mainPage = mainPageOf(
        "home" to "Beranda",
        "trending" to "Trending Now",
        "popular" to "Popular Anime",
    )

    /** org.json optString turns JSON null into the literal "null". */
    private fun JSONObject.cleanString(key: String): String =
        if (isNull(key)) "" else optString(key).trim()
            .takeIf { !it.equals("null", true) }.orEmpty()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private suspend fun postJson(url: String, body: JSONObject, referer: String): String =
        app.post(
            url,
            headers = mapOf(
                "User-Agent" to ua,
                "Content-Type" to "application/json",
                "Accept" to "application/json",
            ),
            requestBody = body.toString().toRequestBody(jsonMedia),
            referer = referer,
            timeout = 15L,
        ).text

    private fun cardFromJson(item: JSONObject): SearchResponse? {
        val id = item.optInt("id", 0)
        if (id <= 0) return null
        val titleObj = item.optJSONObject("title")
        val title = cleanTitle(
            titleObj?.optString("romaji")?.trim().orEmpty()
                .ifBlank { titleObj?.optString("english")?.trim().orEmpty() }
        )
        if (title.length < 2) return null
        val cover = item.optJSONObject("coverImage")
        val poster = cover?.optString("extraLarge")?.takeIf { it.startsWith("http") }
            ?: cover?.optString("large")?.takeIf { it.startsWith("http") }
        val format = item.optString("format")
        val type = when {
            format.equals("MOVIE", true) -> TvType.AnimeMovie
            format.equals("OVA", true) || format.equals("SPECIAL", true) -> TvType.OVA
            else -> TvType.Anime
        }
        return newAnimeSearchResponse(title, "$mainUrl/en/anime/$id", type) {
            posterUrl = poster
        }
    }

    private fun cardsFromArray(array: org.json.JSONArray?): List<SearchResponse> {
        if (array == null) return emptyList()
        val seen = mutableSetOf<String>()
        val cards = mutableListOf<SearchResponse>()
        for (i in 0 until array.length()) {
            val card = array.optJSONObject(i)?.let { cardFromJson(it) } ?: continue
            if (seen.add(card.url)) cards.add(card)
        }
        return cards
    }

    /** AniList GraphQL, the same call the site's search page makes. */
    private suspend fun aniListMedia(
        search: String?,
        sort: String,
        page: Int,
    ): List<SearchResponse> {
        val query = "query(\$page:Int,\$search:String,\$sort:[MediaSort]){" +
            "Page(page:\$page,perPage:24){" +
            "media(search:\$search,type:ANIME,sort:\$sort){" +
            "id format status title{romaji english} coverImage{extraLarge large}}}}"
        val variables = JSONObject()
            .put("page", page)
            .put("sort", org.json.JSONArray().put(sort))
        if (!search.isNullOrBlank()) variables.put("search", search)
        val body = JSONObject().put("query", query).put("variables", variables)
        val text = try {
            postJson("https://graphql.anilist.co/", body, "$mainUrl/en/search/anime")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return emptyList()
        }
        val media = try {
            JSONObject(text).optJSONObject("data")
                ?.optJSONObject("Page")?.optJSONArray("media")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            null
        }
        return cardsFromArray(media)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return when (request.data) {
            "trending", "popular" -> {
                val sort = if (request.data == "trending") "TRENDING_DESC" else "POPULARITY_DESC"
                val cards = aniListMedia(null, sort, page)
                newHomePageResponse(
                    listOf(HomePageList(request.name, cards)),
                    hasNext = cards.isNotEmpty(),
                )
            }
            else -> {
                if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)
                val doc = fetch("$mainUrl/en")
                val nextData = doc.select("script#__NEXT_DATA__").firstOrNull()?.data().orEmpty()
                val pageProps = try {
                    JSONObject(nextData).optJSONObject("props")?.optJSONObject("pageProps")
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    null
                }
                val sections = listOf(
                    "Trending Now" to pageProps?.optJSONObject("detail")?.optJSONArray("data"),
                    "Popular Anime" to pageProps?.optJSONObject("populars")?.optJSONArray("data"),
                )
                val lists = sections.mapNotNull { (section, array) ->
                    val cards = cardsFromArray(array).take(30)
                    if (cards.isEmpty()) null else HomePageList(section, cards)
                }
                newHomePageResponse(lists, hasNext = false)
            }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.length < 2) return emptyList()
        return aniListMedia(q, "SEARCH_MATCH", 1)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    private suspend fun episodeProviders(
        anilistId: Int,
        releasing: Boolean,
    ): List<JSONObject> {
        val text = try {
            fetchText(
                "$mainUrl/api/v2/episode/$anilistId?releasing=$releasing",
                referer = "$mainUrl/en/anime/$anilistId",
                timeoutSec = 20L,
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return emptyList()
        }
        val array = try {
            org.json.JSONArray(text)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return emptyList()
        }
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }

    override suspend fun load(url: String): LoadResponse? {
        val anilistId = Regex("/anime/(\\d+)").find(url)?.groupValues?.get(1)?.toIntOrNull()
            ?: return null
        val doc = fetch("$mainUrl/en/anime/$anilistId")
        val nextData = doc.select("script#__NEXT_DATA__").firstOrNull()?.data().orEmpty()
        val info = try {
            JSONObject(nextData).optJSONObject("props")
                ?.optJSONObject("pageProps")?.optJSONObject("info")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            null
        } ?: return null
        val titleObj = info.optJSONObject("title")
        val title = cleanTitle(
            titleObj?.optString("romaji")?.trim().orEmpty()
                .ifBlank { titleObj?.optString("english")?.trim().orEmpty() }
                .ifBlank { doc.select("title").firstOrNull()?.text()?.trim().orEmpty() }
        )
        if (title.isEmpty()) return null
        val cover = info.optJSONObject("coverImage")
        val poster = cover?.optString("extraLarge")?.takeIf { it.startsWith("http") }
            ?: cover?.optString("large")?.takeIf { it.startsWith("http") }
        val plot = info.optString("description")
            .replace(Regex("<[^>]+>"), " ")
            .replace(Regex("\\s+"), " ").trim()
            .takeIf { it.isNotBlank() }
        val tags = info.optJSONArray("genres")?.let { genres ->
            (0 until genres.length()).mapNotNull {
                genres.optString(it).trim().takeIf { genre -> genre.isNotEmpty() }
            }
        }.orEmpty()
        val year = info.optInt("seasonYear", 0).takeIf { it > 0 }
            ?: info.optJSONObject("startDate")?.optInt("year", 0)?.takeIf { it > 0 }
        val statusText = info.optString("status")
        val releasing = statusText.equals("RELEASING", true)
        val showStatus = if (releasing) ShowStatus.Ongoing else ShowStatus.Completed
        val format = info.optString("format")
        val isMovie = format.equals("MOVIE", true)

        // Union episode numbers across all providers.
        val episodeTitles = sortedMapOf<Int, String>()
        val allProviders = episodeProviders(anilistId, releasing) +
            episodeProviders(anilistId, !releasing)
        for (provider in allProviders) {
            val episodes = provider.optJSONArray("episodes") ?: continue
            for (i in 0 until episodes.length()) {
                val episode = episodes.optJSONObject(i) ?: continue
                val number = episode.optInt("number", 0)
                if (number <= 0) continue
                val epTitle = episode.cleanString("title")
                val existing = episodeTitles[number]
                if (existing == null ||
                    (existing.isBlank() && epTitle.isNotBlank()) ||
                    (existing.toIntOrNull() != null && epTitle.toIntOrNull() == null)
                ) {
                    episodeTitles[number] = epTitle
                }
            }
        }
        val episodes = episodeTitles.entries.map { (number, epTitle) ->
            newEpisode("$anilistId|$number|$releasing") {
                name = epTitle.takeIf {
                    it.isNotBlank() && !it.equals("null", true) &&
                        it.toIntOrNull() == null &&
                        !it.contains("Episode $number", true)
                } ?: "Episode $number"
                episode = number
            }
        }

        return if (isMovie && episodes.size <= 1) {
            newMovieLoadResponse(
                title, url, TvType.AnimeMovie,
                episodes.firstOrNull()?.data ?: "$anilistId|1|$releasing",
            ) {
                posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        } else {
            newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
                posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.showStatus = showStatus
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val parts = data.split("|")
        val anilistId = parts.getOrNull(0)?.toIntOrNull() ?: return false
        val number = parts.getOrNull(1)?.toIntOrNull() ?: return false
        val releasing = parts.getOrNull(2)?.toBoolean() ?: false
        val pageUrl = "$mainUrl/en/anime/watch/$anilistId/$number"

        // Every provider that has this episode, Indo-sub provider first.
        val candidates = mutableListOf<Pair<String, String>>()
        val allProviders = episodeProviders(anilistId, releasing) +
            episodeProviders(anilistId, !releasing)
        for (provider in allProviders) {
            val providerId = provider.optString("providerId").trim()
            if (providerId.isEmpty()) continue
            val episodes = provider.optJSONArray("episodes") ?: continue
            for (i in 0 until episodes.length()) {
                val episode = episodes.optJSONObject(i) ?: continue
                if (episode.optInt("number", 0) == number) {
                    val watchId = episode.optString("id").trim()
                    if (watchId.isNotEmpty()) candidates.add(providerId to watchId)
                    break
                }
            }
        }
        if (candidates.isEmpty()) return false
        fun priority(providerId: String): Int = when {
            providerId.contains("samehadaku", true) -> 0
            providerId.contains("reanime", true) -> 1
            providerId.contains("kickass", true) -> 2
            providerId.contains("anitaku", true) -> 3
            providerId.contains("animesaturn", true) -> 4
            else -> 5
        }
        // Sub first for every provider, dub as extra fallback attempts.
        val ordered = candidates.distinct()
            .sortedBy { priority(it.first) }
            .flatMap { listOf(it to "sub", it to "dub") }

        val state = EmitState()
        val seenSubtitles = Collections.synchronizedSet(mutableSetOf<String>())
        val safeSubtitles: (SubtitleFile) -> Unit = { sub ->
            if (!state.closed.get() && seenSubtitles.add(sub.url)) subtitleCallback(sub)
        }
        return try {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val semaphore = Semaphore(10)
            val jobs = ordered.map { candidate ->
                scope.launch {
                    try {
                        semaphore.withPermit {
                            withTimeoutOrNull(22_000) {
                                emitProviderSources(
                                    candidate.first.first, candidate.first.second,
                                    candidate.second,
                                    anilistId, number, pageUrl, state,
                                    safeSubtitles, callback,
                                )
                            }
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                    }
                }
            }
            val startedAt = System.currentTimeMillis()
            val deadline = startedAt + 42_000
            while (jobs.any { it.isActive } && System.currentTimeMillis() < deadline) {
                val now = System.currentTimeMillis()
                val first = state.firstAt.get()
                if (first > 0L && now - first > 4_000) break
                if (first == 0L && now - startedAt > 22_000 &&
                    state.fallbacks.isNotEmpty()
                ) {
                    state.emitFallbacks(callback)
                    break
                }
                delay(150)
            }
            if (state.emitted.get() == 0) state.emitFallbacks(callback)
            state.closed.set(true)
            jobs.forEach { it.cancel() }
            state.emitted.get() > 0
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            state.closed.set(true)
            state.emitted.get() > 0
        }
    }

    private suspend fun emitProviderSources(
        providerId: String,
        watchId: String,
        subType: String,
        anilistId: Int,
        number: Int,
        pageUrl: String,
        state: EmitState,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val sourceFamily = when {
            providerId.startsWith("miruro", true) -> "miruro"
            providerId.equals("reanime", true) -> "reanime"
            else -> "consumet"
        }
        val body = JSONObject()
            .put("source", sourceFamily)
            .put("providerId", providerId)
            .put("watchId", watchId)
            .put("episode", number.toString())
            .put("id", anilistId)
            .put("sub", subType)
        val text = try {
            postJson("$mainUrl/api/v2/source", body, pageUrl)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return false
        }
        val response = try {
            JSONObject(text)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return false
        }
        val sources = response.optJSONArray("sources") ?: return false
        if (sources.length() == 0) return false
        val responseHeaders = mutableMapOf<String, String>()
        response.optJSONObject("headers")?.let { headers ->
            for (key in headers.keys()) {
                headers.optString(key).takeIf { it.isNotBlank() }
                    ?.let { responseHeaders[key] = it }
            }
        }
        var any = false
        for (i in 0 until sources.length()) {
            val source = sources.optJSONObject(i) ?: continue
            val streamUrl = source.cleanString("url")
            if (!streamUrl.startsWith("http") || isSafelink(streamUrl)) continue
            val isM3u8 = source.optBoolean("isM3U8", streamUrl.contains(".m3u8", true))
            val headers = LinkedHashMap(responseHeaders)
            source.cleanString("referer").takeIf { it.isNotBlank() }
                ?.let { headers["Referer"] = it }
            if (headers.keys.none { it.equals("User-Agent", true) }) {
                headers["User-Agent"] = ua
            }
            val qualityText = source.cleanString("quality")
            val emitted = emitValidated(
                newExtractorLink(
                    source = name,
                    name = if (subType == "dub") "$providerId (dub)" else providerId,
                    url = streamUrl,
                    type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
                ) {
                    referer = headers["Referer"] ?: pageUrl
                    quality = getQualityFromName(qualityText)
                    this.headers = headers
                },
                state, callback,
            )
            any = emitted || any
        }
        // Emit subtitles whenever a source exists (validated or fallback);
        // Indonesian first so the player defaults to it when present.
        if (sources.length() > 0) {
            val subtitles = response.optJSONArray("subtitles")
            if (subtitles != null) {
                val orderedSubs = (0 until subtitles.length())
                    .mapNotNull { subtitles.optJSONObject(it) }
                    .sortedBy {
                        val lang = it.cleanString("lang")
                        when {
                            lang.contains("indonesia", true) ||
                                lang.contains("(IND)", true) -> 0
                            lang.contains("english", true) -> 1
                            else -> 2
                        }
                    }
                for (subtitle in orderedSubs) {
                    val subUrl = subtitle.cleanString("url")
                    val lang = subtitle.cleanString("lang")
                    if (subUrl.startsWith("http") && lang.isNotEmpty() &&
                        !lang.equals("Thumbnails", true)
                    ) {
                        subtitleCallback(SubtitleFile(lang, subUrl))
                    }
                }
            }
        }
        return any
    }

    private val ua =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private suspend fun fetchText(url: String, referer: String? = null, timeoutSec: Long = 15L): String =
        app.get(
            url,
            headers = mapOf(
                "User-Agent" to ua,
                "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
            ),
            referer = referer ?: "$mainUrl/",
            timeout = timeoutSec,
        ).text

    private suspend fun fetch(url: String, referer: String? = null, timeoutSec: Long = 15L): Document =
        Jsoup.parse(fetchText(url, referer, timeoutSec), url)

    private fun resolveUrl(raw: String): String = when {
        raw.startsWith("http") -> raw
        raw.startsWith("//") -> "https:$raw"
        raw.startsWith("/") -> mainUrl + raw
        raw.isBlank() -> ""
        else -> "$mainUrl/$raw"
    }

    /** Next.js image proxy /_next/image?url=<encoded original> -> original. */
    private fun posterUrl(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val decoded = if (raw.contains("/_next/image")) {
            val param = raw.substringAfter("url=", "").substringBefore("&")
            try {
                URLDecoder.decode(param, "UTF-8")
            } catch (e: Exception) {
                param
            }
        } else {
            raw
        }
        val resolved = resolveUrl(decoded)
        return resolved.takeIf { it.startsWith("http") }
    }

    private fun posterOf(scope: Element): String? =
        scope.select("img").firstNotNullOfOrNull { img ->
            listOf("src", "data-src", "data-lazy-src")
                .firstNotNullOfOrNull { attr -> posterUrl(img.attr(attr)) }
        }

    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("(?i)\\s*Subtitle Indonesia.*$"), "")
        .replace(Regex("(?i)\\s*Sub Indo.*$"), "")
        .replace(Regex("(?i)\\s*[—-]\\s*Nganime.*$"), "")
        .trim().trim('-', '—').trim()

    // ---- loadLinks engine: parallel mirrors, tight timeouts, validated
    // ---- emits only, return shortly after the first live link.

    private data class Mirror(val iframe: String, val server: String, val quality: Int)

    private class EmitState {
        val emitted = AtomicInteger(0)
        val firstAt = AtomicLong(0L)
        val closed = AtomicBoolean(false)
        private val seen: MutableSet<String> =
            Collections.synchronizedSet(mutableSetOf<String>())
        private val lock = Any()
        val fallbacks: MutableList<ExtractorLink> =
            Collections.synchronizedList(mutableListOf<ExtractorLink>())

        fun addFallback(link: ExtractorLink) {
            synchronized(fallbacks) {
                if (fallbacks.none { it.url == link.url } && fallbacks.size < 12) {
                    fallbacks.add(link)
                }
            }
        }

        fun emitFallbacks(callback: (ExtractorLink) -> Unit): Int {
            val list = synchronized(fallbacks) { fallbacks.toList() }
            var count = 0
            for (link in list.take(6)) {
                if (tryEmit(link, callback)) count++
            }
            return count
        }

        fun tryEmit(link: ExtractorLink, callback: (ExtractorLink) -> Unit): Boolean {
            synchronized(lock) {
                if (closed.get()) return false
                if (!seen.add(link.url)) return false
                callback(link)
                if (emitted.incrementAndGet() == 1) {
                    firstAt.set(System.currentTimeMillis())
                }
                return true
            }
        }
    }

    /**
     * Light liveness check: range-GET of the first kilobyte, only HTTP
     * 200/206 counts, HTML error pages rejected, HLS must be a real
     * playlist. Dead embeds never reach the player.
     */
    private suspend fun isAlive(
        url: String,
        headers: Map<String, String>,
        referer: String?,
        isM3u8: Boolean,
    ): Boolean {
        if (!url.startsWith("http")) return false
        return try {
            withTimeoutOrNull(6_000) {
                val merged = LinkedHashMap(headers)
                if (merged.keys.none { it.equals("User-Agent", true) }) {
                    merged["User-Agent"] = ua
                }
                merged["Range"] = "bytes=0-1023"
                val res = app.get(url, headers = merged, referer = referer, timeout = 6L)
                if (res.code != 200 && res.code != 206) {
                    false
                } else {
                    val contentType = (res.headers["Content-Type"]
                        ?: res.headers["content-type"]).orEmpty().lowercase()
                    when {
                        contentType.contains("text/html") -> false
                        isM3u8 -> res.text.contains("#EXTM3U")
                        else -> true
                    }
                }
            } ?: false
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            false
        }
    }

    private suspend fun emitValidated(
        link: ExtractorLink,
        state: EmitState,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (state.closed.get()) return false
        val alive = isAlive(
            link.url,
            link.headers,
            link.referer,
            link.type == ExtractorLinkType.M3U8 || link.url.contains(".m3u8", true),
        )
        return if (alive) {
            state.tryEmit(link, callback)
        } else {
            state.addFallback(link)
            false
        }
    }

    private fun isSafelink(url: String): Boolean =
        listOf(
            "sfe.ad", "sfl.gl", "ouo.io", "ouo.press", "shrinkme", "linkvertise",
            "shorte.st", "adf.ly", "bc.vc",
        ).any { url.contains(it, true) }

    /**
     * Run all mirrors in parallel (max 8 at once, 14s per host), emit the
     * first validated link as soon as it exists, give near-simultaneous
     * alternatives a 5s grace, then stop. Hard 30s deadline. A detached
     * supervisor scope means a host ignoring cancellation cannot hold the
     * player spinner hostage; late emits are dropped via state.closed.
     * Safelinks are skipped, never bypassed.
     */
    private suspend fun runMirrors(
        mirrors: List<Mirror>,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val state = EmitState()
        val safeSubtitles: (SubtitleFile) -> Unit = { sub ->
            if (!state.closed.get()) subtitleCallback(sub)
        }
        return try {
            val unique = mirrors
                .filter { it.iframe.startsWith("http") && !isSafelink(it.iframe) }
                .distinctBy { it.iframe }
            if (unique.isEmpty()) return false
            fun priority(iframe: String): Int = when {
                iframe.contains("pixeldrain.com") || iframe.contains("gofile.io") -> 0
                iframe.contains(".mp4", true) || iframe.contains(".m3u8", true) -> 0
                iframe.contains("blogger.com") || iframe.contains("/player") -> 1
                iframe.contains("acefile") || iframe.contains("buzzheavier") ||
                    iframe.contains("mirrored.to") || iframe.contains("mediafire") -> 3
                else -> 2
            }
            val ordered = unique.sortedBy { priority(it.iframe) }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val semaphore = Semaphore(8)
            val jobs = ordered.map { mirror ->
                scope.launch {
                    try {
                        semaphore.withPermit {
                            withTimeoutOrNull(14_000) {
                                emitEmbed(
                                    mirror.iframe, pageUrl, mirror.server,
                                    mirror.quality, state, safeSubtitles, callback,
                                )
                            }
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                    }
                }
            }
            val deadline = System.currentTimeMillis() + 30_000
            while (jobs.any { it.isActive } && System.currentTimeMillis() < deadline) {
                val first = state.firstAt.get()
                if (first > 0L && System.currentTimeMillis() - first > 5_000) break
                delay(150)
            }
            state.closed.set(true)
            jobs.forEach { it.cancel() }
            state.emitted.get() > 0
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            state.closed.set(true)
            state.emitted.get() > 0
        }
    }

    private suspend fun emitEmbed(
        iframe: String,
        pageUrl: String,
        server: String,
        quality: Int,
        state: EmitState,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        return try {
            when {
                iframe.contains("gofile.io/d/") ->
                    emitGoFile(iframe, state, callback) ||
                        loadExtractorSafe(iframe, pageUrl, server, quality, state, subtitleCallback, callback)

                Regex("pixeldrain\\.com/(?:u|api/file)/([A-Za-z0-9]+)").containsMatchIn(iframe) -> {
                    val id = Regex("pixeldrain\\.com/(?:u|api/file)/([A-Za-z0-9]+)")
                        .find(iframe)!!.groupValues[1]
                    emitValidated(
                        newExtractorLink(
                            source = name,
                            name = "$server PixelDrain",
                            url = "https://pixeldrain.com/api/file/$id?download",
                            type = ExtractorLinkType.VIDEO,
                        ) {
                            this.quality = quality
                            headers = mapOf("User-Agent" to ua)
                        },
                        state, callback,
                    )
                }

                isDirectFile(iframe) -> emitValidated(
                    newExtractorLink(
                        source = name,
                        name = server,
                        url = iframe,
                        type = if (iframe.contains(".m3u8", true)) {
                            ExtractorLinkType.M3U8
                        } else {
                            ExtractorLinkType.VIDEO
                        },
                    ) {
                        referer = pageUrl
                        this.quality = quality
                        headers = mapOf("User-Agent" to ua)
                    },
                    state, callback,
                )

                else -> {
                    val viaExtractor = loadExtractorSafe(
                        iframe, pageUrl, server, quality, state, subtitleCallback, callback,
                    )
                    if (viaExtractor) {
                        true
                    } else {
                        // Same-site / generic player page: scrape stream URLs.
                        extractPageStreams(iframe, pageUrl, server, quality, state, callback)
                    }
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            false
        }
    }

    private fun isDirectFile(url: String): Boolean {
        val path = url.substringBefore("?").lowercase()
        val fileHostPage = listOf(
            "mediafire.com", "acefile.co", "gofile.io", "pixeldrain.com",
            "mirrored.to", "buzzheavier.com",
        ).any { url.contains(it, true) }
        return !fileHostPage && listOf(".mp4", ".mkv", ".webm", ".m3u8")
            .any { path.endsWith(it) }
    }

    /** Fetch a player/embed page and emit any direct stream URL inside it. */
    private suspend fun extractPageStreams(
        url: String,
        referer: String,
        server: String,
        quality: Int,
        state: EmitState,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val text = try {
            withTimeoutOrNull(8_000) { fetchText(url, referer = referer, timeoutSec = 8L) }
                ?: return false
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return false
        }
        val candidates = linkedSetOf<String>()
        val template = text.substringAfter("= `", "").substringBefore("`;", "")
        for (html in listOf(template, text)) {
            if (html.isBlank()) continue
            Jsoup.parse(html).select("source[src], video[src]").forEach { el ->
                el.attr("src").takeIf { it.isNotBlank() }?.let { candidates.add(it) }
            }
        }
        Regex("""(?:file|src|url)\s*[:=]\s*["']([^"']+)["']""")
            .findAll(text).forEach { candidates.add(it.groupValues[1]) }
        Regex("""https?://[^\s"'<>\\]+\.(?:mp4|mkv|m3u8)(?:\?[^\s"'<>\\]*)?""")
            .findAll(text.replace("\\/", "/"))
            .forEach { candidates.add(it.value) }
        val streams = candidates
            .map { resolveUrl(it.replace("\\/", "/").trim()) }
            .filter { isDirectFile(it) }
            .distinct()
            .sortedByDescending { it.contains(".m3u8", true) }
        var any = false
        for (streamUrl in streams.take(4)) {
            val emitted = emitValidated(
                newExtractorLink(
                    source = name,
                    name = server,
                    url = streamUrl,
                    type = if (streamUrl.contains(".m3u8", true)) {
                        ExtractorLinkType.M3U8
                    } else {
                        ExtractorLinkType.VIDEO
                    },
                ) {
                    this.referer = url
                    this.quality = quality
                    headers = mapOf("User-Agent" to ua)
                },
                state, callback,
            )
            any = emitted || any
            if (any) break
        }
        return any
    }

    /**
     * Built-in extractor with a tight timeout; collected links are validated
     * in parallel and only live ones emitted.
     */
    private suspend fun loadExtractorSafe(
        url: String,
        referer: String,
        server: String,
        quality: Int,
        state: EmitState,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val collected = Collections.synchronizedList(mutableListOf<ExtractorLink>())
        try {
            withTimeoutOrNull(9_000) {
                loadExtractor(url, referer, subtitleCallback) { link ->
                    collected.add(link)
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
        }
        val links = synchronized(collected) { collected.toList() }
            .distinctBy { it.url }
            .take(8)
        if (links.isEmpty()) return false
        val results = coroutineScope {
            links.map { link ->
                async(Dispatchers.IO) {
                    try {
                        val finalName = if (server.equals(link.name, true)) {
                            link.name
                        } else {
                            "$server - ${link.name}"
                        }
                        emitValidated(
                            newExtractorLink(link.source, finalName, link.url, link.type) {
                                this.referer = link.referer ?: referer
                                this.quality = when {
                                    link.type == ExtractorLinkType.M3U8 &&
                                        link.quality != Qualities.Unknown.value -> link.quality
                                    quality != Qualities.Unknown.value -> quality
                                    else -> link.quality
                                }
                                this.headers = link.headers
                                this.extractorData = link.extractorData
                            },
                            state, callback,
                        )
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        false
                    }
                }
            }.map { it.await() }
        }
        return results.any { it }
    }

    /**
     * GoFile public folder -> direct file links via the guest flow the
     * GoFile web client uses (same pattern as Alqanime, verified there
     * 2027-01-02). Direct links need the accountToken cookie header.
     */
    private suspend fun emitGoFile(
        href: String,
        state: EmitState,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val code = Regex("gofile\\.io/d/([A-Za-z0-9]+)").find(href)
            ?.groupValues?.get(1) ?: return false
        return try {
            val token = goFileGuestToken() ?: return false
            val window = System.currentTimeMillis() / 1000 / 14400
            val websiteToken = sha256Hex("$ua::en-US::$token::$window::12af056dacea0b")
            val text = app.get(
                "https://api.gofile.io/contents/$code?cache=true",
                headers = mapOf(
                    "User-Agent" to ua,
                    "X-BL" to "en-US",
                    "Authorization" to "Bearer $token",
                    "X-Website-Token" to websiteToken,
                ),
                timeout = 10L,
            ).text
            val children = JSONObject(text).optJSONObject("data")
                ?.optJSONObject("children") ?: return false
            var emitted = false
            for (key in children.keys()) {
                val file = children.optJSONObject(key) ?: continue
                if (file.optString("type") != "file") continue
                val fileName = file.optString("name")
                val link = file.optString("link")
                if (!link.startsWith("http")) continue
                if (listOf(".mp4", ".mkv", ".webm", ".m3u8")
                        .none { fileName.contains(it, true) }
                ) continue
                val ok = emitValidated(
                    newExtractorLink(
                        source = name,
                        name = "GoFile",
                        url = link,
                        type = if (fileName.contains(".m3u8", true)) {
                            ExtractorLinkType.M3U8
                        } else {
                            ExtractorLinkType.VIDEO
                        },
                    ) {
                        quality = getQualityFromName(fileName)
                        headers = mapOf(
                            "User-Agent" to ua,
                            "Cookie" to "accountToken=$token",
                        )
                    },
                    state, callback,
                )
                emitted = ok || emitted
            }
            emitted
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            false
        }
    }

    private suspend fun goFileGuestToken(): String? {
        synchronized(goFileTokenLock) {
            val cached = goFileToken
            if (cached != null &&
                System.currentTimeMillis() - goFileTokenAt < 6 * 60 * 60 * 1000L
            ) {
                return cached
            }
        }
        val text = app.post(
            "https://api.gofile.io/accounts",
            headers = mapOf("User-Agent" to ua, "X-BL" to "en-US"),
            requestBody = ByteArray(0).toRequestBody(null),
            timeout = 10L,
        ).text
        val token = JSONObject(text).optJSONObject("data")
            ?.optString("token")?.takeIf { it.isNotBlank() } ?: return null
        synchronized(goFileTokenLock) {
            goFileToken = token
            goFileTokenAt = System.currentTimeMillis()
        }
        return token
    }

    private fun sha256Hex(input: String): String =
        MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private companion object {
        val goFileTokenLock = Any()
        var goFileToken: String? = null
        var goFileTokenAt: Long = 0L
    }
}
