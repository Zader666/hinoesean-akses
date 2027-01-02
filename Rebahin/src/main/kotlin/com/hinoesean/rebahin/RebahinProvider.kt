package com.hinoesean.rebahin

import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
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
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder

/**
 * Rebahin — film & series sub Indo. No adult filter, per the owner's
 * choice for this site. Captcha-gated servers are skipped, never bypassed.
 *
 * Verified from the VM on 2027-01-02, after v2 still showed an empty
 * home page on the phone:
 *  - rebahinxxi3.website (and its .mom/.lol/.biz aliases, which 301 to
 *    it) sits behind a Cloudflare managed challenge: every route —
 *    home, /api/movies, /wp-json, /feed, genre pages — returns the
 *    403 "Just a moment..." page to curl and to a real browser alike.
 *    The app cannot pass that, so all v2 routes parsed zero cards.
 *  - The two origin IPs v2 used are dead: 138.68.182.147 never
 *    answers, and 139.59.197.199 only redirects http->https while its
 *    https side returns an empty reply (and its certificate cannot
 *    match a bare IP in the app anyway). Both are dropped.
 *  - The address that actually serves a Rebahin catalogue today is
 *    rebahin21.media (rebahin21.stream 301s to it; a recently updated
 *    public provider points there): a WordPress/MuviPro site whose
 *    home, /tv/, /category/<genre>/, ?s= search and WP REST all
 *    answer 200 with real cards, /eps/<slug>-episode-N/ episode
 *    pages, and a muvipro_player_content AJAX player (Server 1-3).
 *
 * So the alive host is tried first, the challenged canonical domain
 * stays as a fallback in case the challenge is ever lifted, and per
 * host every route (WordPress cards, JSON API, WP REST) is tried
 * before giving up — a section only comes back empty if no host
 * returned anything at all, and even then the plain catalogue is
 * used as a last-resort section instead of a blank page.
 *
 * v4 (2027-01-02): home/list worked on the phone but nothing played.
 * MuviPro Server 1 is an Abyss/Hydrax embed, which the built-in
 * extractors do not support, so v3 handed it to loadExtractor and got
 * no link back. The Abyss extractor (decryption + loopback Range
 * proxy) is now ported from the Lk21 module and registered in the
 * plugin; Server 2/3 are Filesunny embeds whose /api/stream metadata
 * endpoint is open but returns no stream URL (the stream sits behind
 * its obfuscated ads-gate flow), so those are skipped cleanly unless
 * the API ever exposes a direct file. loadLinks is fully guarded:
 * per-embed timeout + try/catch, dedupe, Server 1 emitted first.
 */
class RebahinProvider : MainAPI() {
    override var mainUrl = "https://rebahin21.media"
    override var name = "Rebahin"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.AsianDrama)

    override val mainPage = mainPageOf(
        "" to "Film Terbaru",
        "movies/" to "Movies",
        "tv/" to "TV Series",
        "genre/action/" to "Action",
        "genre/horror/" to "Horror",
        "genre/drama/" to "Drama",
        "genre/comedy/" to "Komedi",
        "genre/animation/" to "Animasi",
    )

    private val ua =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private companion object {
        const val EMBED_TIMEOUT_MS = 25_000L
    }

    /** Verified-alive catalogue first, challenged canonical domain as fallback. */
    private val hosts = listOf(
        "https://rebahin21.media",
        "https://rebahinxxi3.website",
        "https://rebahinxxi3.mom",
    )

    @Volatile
    private var workingHost: String? = null

    private fun orderedHosts(): List<String> {
        val working = workingHost
        return if (working != null && working in hosts) {
            listOf(working) + hosts.filter { it != working }
        } else {
            hosts
        }
    }

    private val imageHeaders get() = mapOf("Referer" to "$mainUrl/")

    // ------------------------------------------------------------ fetching

    private fun isChallengePage(text: String): Boolean {
        val lower = text.lowercase()
        // Cloudflare managed challenge / Turnstile interstitials, plus
        // the empty aaPanel placeholder some alias hosts serve.
        if ("site is created successfully" in lower) return true
        val challengeMarkers = listOf(
            "challenge-platform", "cf-chl", "challenges.cloudflare.com",
            "cf-mitigated", "/cdn-cgi/challenge", "turnstile",
        )
        val challengeText = listOf(
            "just a moment", "performing security verification",
            "checking your browser", "verify you are human",
            "attention required", "security verification",
        )
        return challengeMarkers.any { it in lower } &&
            challengeText.any { it in lower }
    }

    /** Page text, or null on network failure / Cloudflare challenge. */
    private suspend fun fetchText(url: String, referer: String): String? {
        val text = runCatching {
            app.get(
                url,
                headers = mapOf(
                    "User-Agent" to ua,
                    "Referer" to referer,
                    "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
                    "Accept-Language" to "id-ID,id;q=0.9,en;q=0.8",
                ),
                timeout = 8L,
            ).text
        }.getOrNull() ?: return null
        if (text.isBlank() || isChallengePage(text)) return null
        return text
    }

    private suspend fun fetchDoc(url: String, referer: String): Document? =
        fetchText(url, referer)?.let { Jsoup.parse(it, url) }

    private fun originOf(url: String): String =
        runCatching { URI(url).let { "${it.scheme}://${it.host}" } }.getOrNull() ?: mainUrl

    /** Same path+query as [raw], but on [host]. */
    private fun rebase(host: String, raw: String): String {
        val path = when {
            raw.startsWith("http://") || raw.startsWith("https://") ->
                runCatching {
                    URI(raw).let { uri ->
                        (uri.rawPath ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
                    }
                }.getOrNull() ?: "/"
            raw.startsWith("//") -> rebase(host, "https:$raw").removePrefix(host)
            raw.startsWith("/") -> raw
            raw.isBlank() -> "/"
            else -> "/$raw"
        }
        return host + path
    }

    private fun resolveAgainst(host: String, raw: String): String = when {
        raw.startsWith("http://") || raw.startsWith("https://") -> raw
        raw.startsWith("//") -> "https:$raw"
        raw.startsWith("/") -> host + raw
        raw.isBlank() -> ""
        else -> "$host/$raw"
    }

    /**
     * Runs [block] against each host (remembered host first) and returns
     * the first non-empty result, remembering that host for next time.
     */
    private suspend fun tryHosts(
        block: suspend (String) -> List<SearchResponse>,
    ): List<SearchResponse> {
        for (host in orderedHosts()) {
            val items = runCatching { block(host) }.getOrDefault(emptyList())
            if (items.isNotEmpty()) {
                workingHost = host
                return items
            }
        }
        return emptyList()
    }

    // ------------------------------------------------------------ JSON API

    private fun apiArray(text: String): JSONArray? {
        val trimmed = text.trim()
        return runCatching {
            when {
                trimmed.startsWith("[") -> JSONArray(trimmed)
                trimmed.startsWith("{") -> {
                    val obj = JSONObject(trimmed)
                    listOf("data", "results", "items", "movies", "tv", "shows")
                        .firstNotNullOfOrNull { key -> obj.optJSONArray(key) }
                        ?: obj.optJSONObject("data")?.let { data ->
                            listOf("results", "items", "movies", "tv")
                                .firstNotNullOfOrNull { key -> data.optJSONArray(key) }
                        }
                }
                else -> null
            }
        }.getOrNull()
    }

    private fun apiCard(host: String, item: JSONObject): SearchResponse? {
        val id = item.optString("id").ifBlank { item.optString("tmdbId") }
            .ifBlank { item.optString("tmdb_id") }
        val slug = item.optString("slug")
        if (id.isBlank() && slug.isBlank()) return null
        val title = item.optString("title").ifBlank { item.optString("name") }
            .ifBlank { item.optString("originalTitle") }.trim()
        if (title.isEmpty()) return null
        val typeText = item.optString("type").ifBlank { item.optString("mediaType") }
            .ifBlank { item.optString("media_type") }.lowercase()
        val isTv = typeText.contains("tv") || typeText.contains("series")
        val posterPath = item.optString("posterPath").ifBlank { item.optString("poster_path") }
        val poster = when {
            posterPath.startsWith("http") -> posterPath
            posterPath.isNotBlank() ->
                "https://image.tmdb.org/t/p/w500/" + posterPath.trimStart('/')
            else -> item.optString("poster").ifBlank { item.optString("image") }
                .takeIf { it.startsWith("http") }
        }
        val year = listOf("releaseDate", "firstAirDate", "release_date", "first_air_date")
            .firstNotNullOfOrNull { item.optString(it).take(4).toIntOrNull() }
            ?: item.optInt("year").takeIf { it > 0 }
        val score = item.optDouble("voteAverage", Double.NaN)
            .takeIf { !it.isNaN() && it > 0 }
            ?: item.optDouble("vote_average", Double.NaN).takeIf { !it.isNaN() && it > 0 }
            ?: item.optDouble("rating", Double.NaN).takeIf { !it.isNaN() && it > 0 }
        val url = when {
            id.isNotBlank() && isTv -> "$host/tv/$id"
            id.isNotBlank() -> "$host/movies/$id"
            else -> "$host/${slug.trim('/')}/"
        }
        return if (isTv) {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                posterUrl = poster
                posterHeaders = imageHeaders
                this.year = year
                this.score = score?.let { Score.from(it, 10) }
            }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) {
                posterUrl = poster
                posterHeaders = imageHeaders
                this.year = year
                this.score = score?.let { Score.from(it, 10) }
            }
        }
    }

    private suspend fun apiItems(host: String, apiPath: String): List<SearchResponse> {
        val text = runCatching {
            app.get(
                "$host/$apiPath",
                headers = mapOf(
                    "User-Agent" to ua,
                    "Referer" to "$host/",
                    "Origin" to host,
                    "Accept" to "application/json, text/plain, */*",
                    "Accept-Language" to "id-ID,id;q=0.9,en;q=0.8",
                    "X-Requested-With" to "XMLHttpRequest",
                ),
                timeout = 8L,
            ).text
        }.getOrNull() ?: return emptyList()
        if (isChallengePage(text)) return emptyList()
        val data = apiArray(text) ?: return emptyList()
        return (0 until data.length())
            .mapNotNull { i -> data.optJSONObject(i)?.let { apiCard(host, it) } }
            .distinctBy { it.url }
    }

    // ------------------------------------------------------- WordPress HTML

    private val navSegments = setOf(
        "genre", "category", "country", "year", "tag", "actor", "director",
        "dmca", "request", "faq", "cara-download", "bookmark", "page",
        "wp-admin", "wp-content", "wp-json", "feed", "author", "search",
    )

    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("""(?i)^nonton\s+(film\s+)?"""), "")
        .replace(Regex("""(?i)\s+sub\s+indo.*$"""), "")
        .replace(Regex("""\s*\(\d{4}\)\s*$"""), "")
        .replace(Regex("""\s*\|\s*[^|]*$"""), "")
        .trim()

    private fun Element.card(host: String): SearchResponse? {
        val anchors = select("a[href]")
        var href: String? = null
        var path: String? = null
        for (anchor in anchors) {
            val candidate = rebase(host, anchor.attr("href").trim())
            val candidatePath = candidate.removePrefix(host).substringBefore('?').trim('/')
            val segments = candidatePath.split('/').filter { it.isNotEmpty() }
            val first = segments.firstOrNull() ?: continue
            if (first in navSegments) continue
            if (segments.size > 2) continue
            if (segments.size == 2 && first !in setOf("movies", "tv", "tvshows", "series")) continue
            if (candidatePath.length < 3) continue
            href = candidate
            path = candidatePath
            break
        }
        val url = href ?: return null
        val slugPath = path ?: return null

        val img = selectFirst("img")
        val rawTitle = selectFirst("h2 a, h3 a, h2, h3, .title, .tt, .entry-title")
            ?.text()?.trim()?.ifBlank { null }
            ?: anchors.firstNotNullOfOrNull { it.attr("title").trim().ifBlank { null } }
            ?: img?.attr("alt")?.trim()?.ifBlank { null }
            ?: return null
        val title = cleanTitle(rawTitle).ifEmpty { rawTitle }
        val posterRaw = listOf("data-src", "data-lazy-src", "data-original", "src")
            .firstNotNullOfOrNull { attr ->
                img?.attr(attr)?.trim()?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
            }
            ?: img?.attr("srcset")?.trim()?.split(Regex("""\s+"""))?.firstOrNull()
                ?.takeIf { it.isNotBlank() }
        val poster = posterRaw?.let { resolveAgainst(host, it) }
            ?.takeIf { it.startsWith("http") }
        val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
            ?: selectFirst(".year, span.year, .date, .metadata span")?.text()
                ?.let { Regex("""(19|20)\d{2}""").find(it)?.value?.toIntOrNull() }
        val isSeries = slugPath.startsWith("tv/") || slugPath.startsWith("tvshows/") ||
            className().contains("tvshows") || className().contains("series") ||
            selectFirst(".episode, span.episode, .eggepisode, .badge-eps, .gmr-numbeps") != null
        val finalUrl = if (slugPath.startsWith("movies/") || slugPath.startsWith("tv/")) {
            url
        } else {
            "$host/$slugPath/"
        }
        return if (isSeries) {
            newTvSeriesSearchResponse(title, finalUrl, TvType.TvSeries) {
                posterUrl = poster
                posterHeaders = imageHeaders
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, finalUrl, TvType.Movie) {
                posterUrl = poster
                posterHeaders = imageHeaders
                this.year = year
            }
        }
    }

    /** rebahin21 uses /category/<genre>/ and has no /movies/ index. */
    private fun translatePath(host: String, path: String): String =
        if (host.contains("rebahin21")) {
            when {
                path.startsWith("genre/") -> "category/" + path.removePrefix("genre/")
                path == "movies/" -> ""
                else -> path
            }
        } else {
            path
        }

    private suspend fun wpCards(
        host: String,
        rawPath: String,
        page: Int,
    ): List<SearchResponse> {
        val path = translatePath(host, rawPath)
        val pagePath = when {
            page <= 1 -> path
            path.isEmpty() -> "page/$page/"
            else -> "${path.trimEnd('/')}/page/$page/"
        }
        val doc = fetchDoc("$host/$pagePath", "$host/") ?: return emptyList()
        return doc.select(
            "article.item-infinite, div.listupd article, article.item, div.item, " +
                "div.bsx, div.ml-item, article.bs, div.movie-item, li.item, article"
        ).mapNotNull { it.card(host) }
            .distinctBy { it.url }
            .take(60)
    }

    /** WP REST API route, for when HTML is challenged but REST is not. */
    private suspend fun wpJsonItems(
        host: String,
        query: String?,
        page: Int,
    ): List<SearchResponse> {
        val searchPart = query?.let { "&search=${URLEncoder.encode(it, "UTF-8")}" } ?: ""
        val text = fetchText(
            "$host/wp-json/wp/v2/posts?per_page=24&page=$page&_embed=1$searchPart",
            "$host/",
        ) ?: return emptyList()
        val posts = runCatching { JSONArray(text.trim()) }.getOrNull() ?: return emptyList()
        return (0 until posts.length()).mapNotNull { i ->
            val post = posts.optJSONObject(i) ?: return@mapNotNull null
            val slug = post.optString("slug").ifBlank { return@mapNotNull null }
            val rendered = post.optJSONObject("title")?.optString("rendered").orEmpty()
            val rawTitle = Jsoup.parse(rendered).text().trim()
            if (rawTitle.isEmpty()) return@mapNotNull null
            val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
                ?: post.optString("date").take(4).toIntOrNull()
            val poster = post.optJSONObject("_embedded")
                ?.optJSONArray("wp:featuredmedia")?.optJSONObject(0)
                ?.optString("source_url")?.takeIf { it.startsWith("http") }
            newMovieSearchResponse(cleanTitle(rawTitle).ifEmpty { rawTitle }, "$host/$slug/", TvType.Movie) {
                posterUrl = poster
                posterHeaders = imageHeaders
                this.year = year
            }
        }.distinctBy { it.url }
    }

    // -------------------------------------------------------------- listing

    /** Every listing route on one host; first route with items wins. */
    private suspend fun hostItems(
        host: String,
        path: String,
        page: Int,
    ): List<SearchResponse> {
        val cards = wpCards(host, path, page)
        if (cards.isNotEmpty()) return cards
        if (!host.contains("rebahin21")) {
            // JSON API shape only exists on the canonical/API hosts;
            // rebahin21 answers /api/* with a WordPress 404 page.
            val api = when (path) {
                "", "movies/" -> {
                    val movies = apiItems(host, "api/movies?page=$page&limit=24")
                    if (movies.isEmpty()) {
                        emptyList()
                    } else {
                        interleave(movies, apiItems(host, "api/tv?page=$page&limit=24"))
                    }
                }
                "tv/" -> apiItems(host, "api/tv?page=$page&limit=24")
                else -> emptyList()
            }
            if (api.isNotEmpty()) return api
        }
        return wpJsonItems(host, null, page)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        var items = tryHosts { host -> hostItems(host, request.data, page) }
        if (items.isEmpty() && request.data.isNotEmpty()) {
            // Never show a blank section while any catalogue route is
            // alive: fall back to the plain latest-posts listing.
            items = tryHosts { host -> hostItems(host, "", page) }
        }
        return newHomePageResponse(
            if (items.isEmpty()) emptyList() else listOf(HomePageList(request.name, items)),
            hasNext = items.size >= 12,
        )
    }

    private fun interleave(
        first: List<SearchResponse>,
        second: List<SearchResponse>,
    ): List<SearchResponse> {
        val merged = mutableListOf<SearchResponse>()
        val longest = maxOf(first.size, second.size)
        for (i in 0 until longest) {
            first.getOrNull(i)?.let { merged.add(it) }
            second.getOrNull(i)?.let { merged.add(it) }
        }
        return merged.distinctBy { it.url }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        return tryHosts { host ->
            val doc = fetchDoc("$host/?s=$encoded", "$host/")
            val cards = doc?.select(
                "article.item-infinite, div.listupd article, article.item, " +
                    "div.item, div.bsx, div.ml-item, article.bs, " +
                    "div.movie-item, li.item, article"
            )?.mapNotNull { it.card(host) }?.distinctBy { it.url }?.take(60)
                ?: emptyList()
            when {
                cards.isNotEmpty() -> cards
                !host.contains("rebahin21") ->
                    apiItems(host, "api/search?q=$encoded")
                        .ifEmpty { wpJsonItems(host, trimmed, 1) }
                else -> wpJsonItems(host, trimmed, 1)
            }
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    // ----------------------------------------------------------------- load

    override suspend fun load(url: String): LoadResponse? {
        val candidates = (listOf(url) + orderedHosts().map { rebase(it, url) }).distinct()
        for (candidate in candidates) {
            val doc = fetchDoc(candidate, "${originOf(candidate)}/") ?: continue
            parseLoad(candidate, doc)?.let { return it }
        }
        return null
    }

    private suspend fun parseLoad(url: String, doc: Document): LoadResponse? {
        val host = originOf(url)
        val rawTitle = doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?.ifBlank { null }
            ?: doc.selectFirst(".sheader h1, h1.entry-title, h1")?.text()?.trim()
                ?.ifBlank { null }
            ?: return null
        if (rawTitle.contains("Just a moment", true)) return null
        val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
            ?: doc.selectFirst(".year, .date, span.year")?.text()
                ?.let { Regex("""(19|20)\d{2}""").find(it)?.value?.toIntOrNull() }
        val title = cleanTitle(rawTitle).ifEmpty { rawTitle }
        var poster: String? = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.startsWith("http") }
        if (poster == null) {
            val img: Element? = doc.selectFirst(".poster img, .thumb img, .sheader img")
            if (img != null) {
                val raw = listOf("data-src", "src").firstNotNullOfOrNull { attr ->
                    img.attr(attr).trim().takeIf { it.isNotBlank() }
                }
                if (raw != null) poster = resolveAgainst(host, raw)
            }
        }
        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")
            ?.trim()?.ifBlank { null }
            ?: doc.selectFirst(".synopsis, .entry-content p, .desc, .wp-content p")
                ?.text()?.trim()?.ifBlank { null }
        val tags = doc.select("a[href*=/genre/], .sgeneros a, a[href*=/category/]")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() && it.length < 40 }
            .distinct()
        val html = doc.html().replace("\\\"", "\"")
        val score = Regex(""""voteAverage"\s*:\s*([0-9.]+)""").find(html)
            ?.groupValues?.get(1)?.toDoubleOrNull()
            ?: doc.selectFirst("[itemprop=ratingValue], .rating-number")?.text()
                ?.trim()?.toDoubleOrNull()

        val episodes = collectEpisodes(url, host, doc, html, poster)
        val isSeries = url.contains("/tv/") || url.contains("/tvshows/") ||
            episodes.isNotEmpty() ||
            Regex("""(?i)\bseason\s+\d+""").containsMatchIn(rawTitle)

        if (!isSeries) {
            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                posterUrl = poster
                posterHeaders = imageHeaders
                this.year = year
                this.plot = plot
                this.tags = tags
                this.score = score?.takeIf { it > 0 }?.let { Score.from(it, 10) }
            }
        }
        val episodeList = episodes.ifEmpty {
            listOf(
                newEpisode(url) {
                    season = 1
                    episode = 1
                    name = "Episode 1"
                    posterUrl = poster
                }
            )
        }
        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodeList) {
            posterUrl = poster
            posterHeaders = imageHeaders
            this.year = year
            this.plot = plot
            this.tags = tags
            this.score = score?.takeIf { it > 0 }?.let { Score.from(it, 10) }
        }
    }

    private fun collectEpisodes(
        url: String,
        host: String,
        doc: Document,
        html: String,
        poster: String?,
    ): List<com.lagradost.cloudstream3.Episode> {
        val found = LinkedHashMap<Pair<Int, Int>, String>()

        // API-app detail pages embed the episode list as JSON.
        val jsonPattern = Regex(
            """"episodeNumber"\s*:\s*(\d+)\s*,\s*"seasonNumber"\s*:\s*(\d+)""" +
                """|"seasonNumber"\s*:\s*(\d+)\s*,\s*"episodeNumber"\s*:\s*(\d+)"""
        )
        for (match in jsonPattern.findAll(html)) {
            val episode = (match.groupValues[1].ifBlank { match.groupValues[4] }).toIntOrNull()
            val season = (match.groupValues[2].ifBlank { match.groupValues[3] }).toIntOrNull()
            if (episode != null && season != null) {
                val key = season to episode
                if (key !in found) {
                    found[key] = "${url.trimEnd('/')}/season-$season/episode-$episode"
                }
            }
        }

        // WordPress episode anchors, restricted to episode containers so
        // "related titles" links on a movie page are not picked up.
        val anchors = doc.select(
            "#seasons a[href], .episodios a[href], ul.episodios a[href], " +
                ".episode-list a[href], .eplister a[href], .les-content a[href], " +
                "#episode_list a[href], .episodes a[href]"
        ).ifEmpty {
            if (url.contains("/tv/") || url.contains("/tvshows/")) {
                doc.select("a[href*=/episode], a[href*=/eps/], a[href*=/episodes/]")
            } else {
                emptyList()
            }
        }
        for (anchor in anchors) {
            val href = rebase(host, anchor.attr("href").trim())
            if (href == url || href.removePrefix(host).trim('/').isEmpty()) continue
            val seasonEpisode = Regex("""season-(\d+)[^0-9]+episode-(\d+)""").find(href)
            val season = seasonEpisode?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""(?i)season\s*(\d+)""").find(anchor.text())
                    ?.groupValues?.get(1)?.toIntOrNull()
                ?: 1
            val episode = seasonEpisode?.groupValues?.get(2)?.toIntOrNull()
                ?: Regex("""episode[-/](\d+)""").find(href)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""eps[-/](\d+)""").find(href)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""(?i)(?:episode|eps|ep)\.?\s*(\d+)""").find(anchor.text())
                    ?.groupValues?.get(1)?.toIntOrNull()
                ?: continue
            val key = season to episode
            if (key !in found) found[key] = href
        }

        return found.entries
            .sortedWith(compareBy({ it.key.first }, { it.key.second }))
            .map { (seasonEpisode, episodeUrl) ->
                newEpisode(episodeUrl) {
                    season = seasonEpisode.first
                    episode = seasonEpisode.second
                    name = "Episode ${seasonEpisode.second}"
                    posterUrl = poster
                }
            }
    }

    // ---------------------------------------------------------------- links

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        var found = false
        val emitted = mutableSetOf<String>()
        val emit: (ExtractorLink) -> Unit = { link ->
            if (emitted.add(link.url)) {
                found = true
                callback(link)
            }
        }
        try {
            val candidates = (listOf(data) + orderedHosts().map { rebase(it, data) }).distinct()
            var pageUrl: String? = null
            var html: String? = null
            for (candidate in candidates) {
                val text = fetchText(candidate, "${originOf(candidate)}/") ?: continue
                pageUrl = candidate
                html = text
                break
            }
            val usedUrl = pageUrl ?: return false
            val pageHtml = html ?: return false
            val host = originOf(usedUrl)
            val doc = Jsoup.parse(pageHtml, usedUrl)
            val unescaped = pageHtml.replace("\\\"", "\"").replace("\\/", "/")

            // 1) Inline player sources (API-app shape), best quality first.
            val inline = mutableListOf<Pair<Int, String>>()
            val sourcePattern = Regex(
                """"(?:playbackUrl|file|url|src)"\s*:\s*"([^"]+\.(?:m3u8|mp4)[^"]*)""""
            )
            for (match in sourcePattern.findAll(unescaped)) {
                val videoUrl = resolveAgainst(host, match.groupValues[1].trim())
                if (!videoUrl.startsWith("http")) continue
                // Quality from the same JSON object only, not a neighbour's.
                val objectStart = unescaped.lastIndexOf('{', match.range.first)
                val objectEnd = unescaped.indexOf('}', match.range.last)
                val window = if (objectStart >= 0 && objectEnd > objectStart) {
                    unescaped.substring(objectStart, objectEnd + 1)
                } else {
                    match.value
                }
                val quality = Regex("""(?i)"quality"\s*:\s*"?(2160|1440|1080|720|480|360)""")
                    .find(window)?.groupValues?.get(1)?.toIntOrNull()
                    ?: Regex("""(2160|1440|1080|720|480|360)p""").find(videoUrl)
                        ?.groupValues?.get(1)?.toIntOrNull()
                    ?: Qualities.Unknown.value
                inline.add(quality to videoUrl)
            }
            inline.distinctBy { it.second }
                .sortedByDescending { it.first }
                .forEach { (quality, videoUrl) ->
                    emit(
                        newExtractorLink(
                            name,
                            "$name ${if (quality > 0) "${quality}p" else "Auto"}",
                            videoUrl,
                            if (videoUrl.contains(".m3u8", true)) {
                                ExtractorLinkType.M3U8
                            } else {
                                ExtractorLinkType.VIDEO
                            },
                        ) {
                            referer = "$host/"
                            this.quality = quality
                        }
                    )
                }

            // 2) Server embeds, MuviPro Server 1 first so the Abyss
            //    link reaches the player as fast as possible.
            val embeds = LinkedHashMap<String, String>() // url -> label
            fun addEmbed(label: String, url: String) {
                if (url.startsWith("http") && url !in embeds) embeds[url] = label
            }
            muviProEmbeds(host, usedUrl, doc).forEach { (label, url) -> addEmbed(label, url) }
            dooPlayEmbeds(host, usedUrl, doc).forEach { (label, url) -> addEmbed(label, url) }
            for (iframe in doc.select("iframe")) {
                for (attr in listOf("src", "data-src", "data-litespeed-src", "data-lazy-src")) {
                    iframe.attr(attr).trim().takeIf { it.isNotBlank() }
                        ?.let { addEmbed("Server", resolveAgainst(host, it)) }
                }
            }
            for (element in doc.select(
                "#player-list a[data-url], .player-list a[data-url], " +
                    "a[data-server][data-url], li[data-url], div[data-embed]"
            )) {
                val raw = element.attr("data-url").ifBlank { element.attr("data-embed") }.trim()
                val label = element.attr("data-server").trim()
                    .ifBlank { element.text().trim() }.ifBlank { "Server" }
                if (raw.isNotBlank()) addEmbed(label, resolveAgainst(host, raw))
            }
            for (option in doc.select("select option[value]")) {
                val value = option.attr("value").trim()
                if (value.startsWith("http")) {
                    addEmbed(option.text().trim().ifBlank { "Server" }, value)
                }
            }

            for ((embed, label) in embeds) {
                if (isSkippedEmbed(embed)) continue
                // One bad/slow server must never take the rest down.
                withTimeoutOrNull(EMBED_TIMEOUT_MS) {
                    try {
                        extractEmbed(label, embed, usedUrl, subtitleCallback, emit)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // skip this server, keep the others
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Never crash loadLinks; whatever was emitted stands.
        }
        return found
    }

    private suspend fun extractEmbed(
        label: String,
        embed: String,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        emit: (ExtractorLink) -> Unit,
    ) {
        val embedHost = runCatching { URI(embed).host }.getOrNull().orEmpty().lowercase()
        when {
            // MuviPro Server 1: Abyss/Hydrax, unsupported by the
            // built-in extractors — use the ported extractor.
            AbyssPlayer.isAbyssHost(embedHost) ->
                AbyssPlayer.extract(label, embed, pageUrl, subtitleCallback, emit)
            // MuviPro Server 2/3: Filesunny (see fileSunny).
            embedHost.contains("filesunny") ->
                fileSunny(label, embed, subtitleCallback, emit)
            embed.contains(".m3u8", true) || embed.contains(".mp4", true) -> emit(
                newExtractorLink(
                    name,
                    "$name $label".trim(),
                    embed,
                    if (embed.contains(".m3u8", true)) {
                        ExtractorLinkType.M3U8
                    } else {
                        ExtractorLinkType.VIDEO
                    },
                ) { referer = pageUrl }
            )
            else -> loadExtractor(embed, pageUrl, subtitleCallback, emit)
        }
    }

    /**
     * Filesunny embed (filesunny-play.com/<slug>). Verified 2027-01-02:
     * GET /api/stream?s=<slug> answers 200 without CAPTCHA/Turnstile,
     * but only with metadata (title/poster/ads/subtitles) — no stream
     * URL; playback is unlocked inside its obfuscated ads-gate flow,
     * which is not bypassed here. So this only emits if the API ever
     * exposes a direct stream/file/sources field, and otherwise skips
     * the server cleanly.
     */
    private suspend fun fileSunny(
        label: String,
        embed: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        emit: (ExtractorLink) -> Unit,
    ): Boolean {
        val uri = runCatching { URI(embed) }.getOrNull() ?: return false
        val slug = uri.path.orEmpty().trim('/').substringAfterLast('/')
            .takeIf { it.isNotBlank() } ?: return false
        val origin = "${uri.scheme}://${uri.host}"
        val text = runCatching {
            app.get(
                "$origin/api/stream?s=${URLEncoder.encode(slug, "UTF-8")}",
                referer = embed,
                headers = mapOf("User-Agent" to ua, "Accept" to "application/json"),
                timeout = 15L,
            ).text
        }.getOrNull() ?: return false
        if (isChallengePage(text)) return false
        val data = runCatching { JSONObject(text).optJSONObject("data") }.getOrNull()
            ?: return false

        val subs = data.optJSONArray("subtitles")
        if (subs != null) {
            for (i in 0 until subs.length()) {
                val sub = subs.optJSONObject(i) ?: continue
                val subUrl = sub.optString("file").ifBlank { sub.optString("url") }
                val lang = sub.optString("label").ifBlank { sub.optString("lang") }
                    .ifBlank { "Indonesian" }
                if (subUrl.startsWith("http")) {
                    runCatching { subtitleCallback(SubtitleFile(lang, subUrl)) }
                }
            }
        }

        var found = false
        suspend fun emitFile(rawUrl: String, qualityText: String) {
            val fileUrl = resolveAgainst(origin, rawUrl.trim())
            if (!fileUrl.startsWith("http")) return
            if (!fileUrl.contains(".m3u8", true) && !fileUrl.contains(".mp4", true)) return
            val quality = Regex("""(2160|1440|1080|720|480|360)""").find(qualityText)
                ?.groupValues?.get(1)?.toIntOrNull() ?: Qualities.Unknown.value
            emit(
                newExtractorLink(
                    name,
                    "$name $label".trim(),
                    fileUrl,
                    if (fileUrl.contains(".m3u8", true)) {
                        ExtractorLinkType.M3U8
                    } else {
                        ExtractorLinkType.VIDEO
                    },
                ) {
                    referer = "$origin/"
                    this.quality = quality
                }
            )
            found = true
        }
        suspend fun scan(obj: JSONObject?) {
            if (obj == null) return
            for (key in listOf("stream", "file", "url", "src", "hls", "mp4")) {
                obj.optString(key).takeIf { it.isNotBlank() }
                    ?.let { emitFile(it, obj.optString("label") + obj.optString("quality")) }
                scan(obj.optJSONObject(key))
            }
            val sources = obj.optJSONArray("sources")
            if (sources != null) {
                for (i in 0 until sources.length()) {
                    val source = sources.optJSONObject(i)
                    if (source != null) {
                        scan(source)
                    } else {
                        sources.optString(i).takeIf { it.isNotBlank() }
                            ?.let { emitFile(it, "") }
                    }
                }
            }
        }
        scan(data)
        return found
    }

    /** MuviPro (rebahin21) Server 1..N tabs resolved via admin-ajax. */
    private suspend fun muviProEmbeds(
        host: String,
        pageUrl: String,
        doc: Document,
    ): List<Pair<String, String>> {
        val postId = doc.selectFirst(
            ".muvipro_player_content[data-id], #muvipro_player_content_id[data-id]"
        )?.attr("data-id")?.trim()?.takeIf { it.isNotBlank() } ?: return emptyList()
        val tabs = doc.select(".muvipro-player-tabs a[href^=#p]")
            .map { it.attr("href").trim().removePrefix("#") }
            .filter { it.matches(Regex("""p\d+""")) }
            .distinct()
            .ifEmpty { listOf("p1", "p2", "p3") }
        val embeds = mutableListOf<Pair<String, String>>()
        for (tab in tabs) {
            val label = "Server " + tab.removePrefix("p")
            val response = runCatching {
                app.post(
                    "$host/wp-admin/admin-ajax.php",
                    data = mapOf(
                        "action" to "muvipro_player_content",
                        "tab" to tab,
                        "post_id" to postId,
                    ),
                    referer = pageUrl,
                    headers = mapOf(
                        "User-Agent" to ua,
                        "Origin" to host,
                        "X-Requested-With" to "XMLHttpRequest",
                    ),
                    timeout = 20L,
                ).text
            }.getOrNull() ?: continue
            if (isChallengePage(response)) continue
            Regex("""(?:src|href)\s*=\s*["']([^"']+)["']""").findAll(response)
                .map { resolveAgainst(host, it.groupValues[1].trim()) }
                .filter { it.startsWith("http") }
                .forEach { embeds.add(label to it) }
        }
        return embeds.distinctBy { it.second }
    }

    private suspend fun dooPlayEmbeds(
        host: String,
        pageUrl: String,
        doc: Document,
    ): List<Pair<String, String>> {
        val options = doc.select(
            "#playeroptions li[data-post], .playeroptions li[data-post], " +
                "li[data-post][data-nume]"
        )
        if (options.isEmpty()) return emptyList()
        val embeds = mutableListOf<Pair<String, String>>()
        for (option in options) {
            val label = option.text().trim().ifBlank { "Server" }
            if (isCaptchaServer(label)) continue
            val response = runCatching {
                app.post(
                    "$host/wp-admin/admin-ajax.php",
                    data = mapOf(
                        "action" to "doo_player_ajax",
                        "post" to option.attr("data-post"),
                        "nume" to option.attr("data-nume").ifBlank { "1" },
                        "type" to option.attr("data-type").ifBlank { "movie" },
                    ),
                    referer = pageUrl,
                    headers = mapOf(
                        "User-Agent" to ua,
                        "Origin" to host,
                        "X-Requested-With" to "XMLHttpRequest",
                    ),
                    timeout = 12L,
                ).text
            }.getOrNull() ?: continue
            if (isChallengePage(response)) continue
            val embedHtml = runCatching {
                JSONObject(response).optString("embed_url")
            }.getOrNull().orEmpty().ifBlank { response }
            Regex("""(?:src|href)\s*=\s*["']([^"']+)["']""").findAll(embedHtml)
                .map { resolveAgainst(host, it.groupValues[1].trim()) }
                .filter { it.startsWith("http") }
                .forEach { embeds.add(label to it) }
            if (embedHtml.trim().startsWith("http")) embeds.add(label to embedHtml.trim())
        }
        return embeds.distinctBy { it.second }
    }

    private fun isCaptchaServer(text: String): Boolean =
        Regex("""(?i)\b(cast|byse)\b""").containsMatchIn(text)

    private fun isSkippedEmbed(url: String): Boolean {
        val lower = url.lowercase()
        return isCaptchaServer(url) ||
            lower.contains("youtube") || lower.contains("youtu.be") ||
            lower.contains("recaptcha") || lower.contains("turnstile") ||
            lower.contains("facebook.com") || lower.contains("disqus") ||
            lower.contains("doubleclick") || lower.contains("googlesyndication")
    }
}
