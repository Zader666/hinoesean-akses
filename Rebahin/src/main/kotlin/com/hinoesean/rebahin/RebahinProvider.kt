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
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Rebahin (rebahinxxi3.website) — film & series sub Indo.
 *
 * The site sits behind a Cloudflare challenge for datacenter IPs, so its
 * structure was mapped from the active public Rebahin providers and
 * rewritten here: a JSON API (`/api/movies`, `/api/tv`, `/api/search`,
 * TMDB posters) with a WordPress-style card fallback
 * (`div.listupd article`, `div.bsx`, `div.ml-item`), detail pages with
 * og: meta and episode links, and playback through iframe embeds plus
 * inline `sources`/`playerSources` JSON (`playbackUrl`/`file`).
 * Captcha-gated servers are skipped, never bypassed. No adult filter,
 * per the owner's choice for this site.
 */
class RebahinProvider : MainAPI() {
    override var mainUrl = "https://rebahinxxi3.website"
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

    private val imageHeaders get() = mapOf("Referer" to "$mainUrl/")

    private suspend fun fetch(url: String): Document {
        val res = app.get(url, headers = mapOf("User-Agent" to ua, "Referer" to "$mainUrl/"))
        return Jsoup.parse(res.text, url)
    }

    private fun resolveUrl(raw: String): String = when {
        raw.startsWith("http") -> raw
        raw.startsWith("//") -> "https:$raw"
        raw.startsWith("/") -> mainUrl + raw
        raw.isBlank() -> ""
        else -> "$mainUrl/$raw"
    }

    private fun apiItemToCard(item: JSONObject): SearchResponse? {
        val id = item.optString("id").ifBlank { return null }
        val title = item.optString("title").trim().ifEmpty { return null }
        val posterPath = item.optString("posterPath")
        val poster = when {
            posterPath.startsWith("http") -> posterPath
            posterPath.isNotBlank() -> "https://image.tmdb.org/t/p/w500$posterPath"
            else -> item.optString("poster").takeIf { it.startsWith("http") }
        }
        val isTv = item.optString("type") == "tv"
        val year = item.optString("releaseDate").take(4).toIntOrNull()
            ?: item.optInt("year").takeIf { it > 0 }
        val score = item.optDouble("voteAverage")
            .takeIf { !it.isNaN() && it > 0 }?.let { Score.from(it, 10) }
        val url = if (isTv) "$mainUrl/tv/$id" else "$mainUrl/movies/$id"
        return if (isTv) {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                posterUrl = poster
                posterHeaders = imageHeaders
                this.year = year
                this.score = score
            }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) {
                posterUrl = poster
                posterHeaders = imageHeaders
                this.year = year
                this.score = score
            }
        }
    }

    private suspend fun apiSection(apiPath: String, page: Int): List<SearchResponse> {
        val text = runCatching {
            app.get(
                "$mainUrl/$apiPath?page=$page&limit=24",
                headers = mapOf("User-Agent" to ua, "Referer" to "$mainUrl/"),
                timeout = 15L,
            ).text
        }.getOrNull() ?: return emptyList()
        val data = runCatching { JSONObject(text).optJSONArray("data") }.getOrNull()
            ?: return emptyList()
        return (0 until data.length()).mapNotNull { i ->
            data.optJSONObject(i)?.let { apiItemToCard(it) }
        }.distinctBy { it.url }
    }

    private fun Element.toCard(): SearchResponse? {
        val link = selectFirst("a[href]") ?: return null
        val href = resolveUrl(link.attr("href"))
        if (!href.startsWith(mainUrl)) return null
        val path = href.removePrefix(mainUrl).trim('/')
        val navSlugs = setOf(
            "genre", "country", "year", "movies", "tv", "series",
            "dmca", "request", "faq", "cara-download", "bookmark",
        )
        if (path.isEmpty() || path.substringBefore('/') in navSlugs && !path.contains('/')) {
            return null
        }
        val rawTitle = link.attr("title").trim().ifBlank {
            selectFirst("h2, h3, .title, .tt")?.text()?.trim().orEmpty()
        }
        if (rawTitle.isBlank()) return null
        val title = rawTitle
            .replace(Regex("""(?i)^nonton\s+"""), "")
            .replace(Regex("""(?i)\s+sub\s+indo.*$"""), "")
            .trim()
            .ifEmpty { rawTitle }
        val img = selectFirst("img")
        val poster = (img?.attr("data-src")?.ifBlank { null } ?: img?.attr("src"))
            ?.let { resolveUrl(it) }?.takeIf { it.startsWith("http") }
        val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
            ?: selectFirst(".year, span.year")?.text()?.trim()?.toIntOrNull()
        val isSeries = href.contains("/tv/") || href.contains("/series/") ||
            selectFirst(".episode, span.episode, .eggepisode") != null
        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                posterUrl = poster
                posterHeaders = imageHeaders
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                posterUrl = poster
                posterHeaders = imageHeaders
                this.year = year
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val apiPath = when (request.data) {
            "movies/" -> "api/movies"
            "tv/" -> "api/tv"
            else -> null
        }
        if (apiPath != null) {
            val items = apiSection(apiPath, page)
            if (items.isNotEmpty()) {
                return newHomePageResponse(
                    listOf(HomePageList(request.name, items)),
                    hasNext = true,
                )
            }
        }
        val path = when {
            page <= 1 -> request.data
            request.data.isEmpty() -> "page/$page/"
            else -> "${request.data}page/$page/"
        }
        val doc = fetch("$mainUrl/$path")
        val items = doc.select("div.listupd article, div.bsx, div.ml-item, article.bs, article")
            .mapNotNull { it.toCard() }
            .distinctBy { it.url }
        return newHomePageResponse(
            if (items.isEmpty()) emptyList() else listOf(HomePageList(request.name, items)),
            hasNext = items.isNotEmpty(),
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        if (q.isEmpty()) return emptyList()
        val text = runCatching {
            app.get(
                "$mainUrl/api/search?q=$q",
                headers = mapOf("User-Agent" to ua, "Referer" to "$mainUrl/"),
                timeout = 15L,
            ).text
        }.getOrNull()
        val data = text?.let {
            runCatching { JSONObject(it).optJSONArray("data") }.getOrNull()
        }
        if (data != null && data.length() > 0) {
            return (0 until data.length()).mapNotNull { i ->
                data.optJSONObject(i)?.let { apiItemToCard(it) }
            }.distinctBy { it.url }
        }
        val doc = fetch("$mainUrl/?s=$q")
        return doc.select("div.listupd article, div.bsx, div.ml-item, article.bs, article")
            .mapNotNull { it.toCard() }
            .distinctBy { it.url }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val doc = fetch(url)
        val html = doc.html().replace("\\\"", "\"")
        val rawTitle = doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?.ifBlank { null }
            ?: doc.selectFirst("h1")?.text()?.trim()
            ?: return null
        val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
        val title = rawTitle
            .replace(Regex("""(?i)^nonton\s+"""), "")
            .replace(Regex("""\s*\(\d{4}\)\s*$"""), "")
            .replace(Regex("""(?i)\s+sub\s+indo.*$"""), "")
            .trim()
            .ifEmpty { rawTitle }
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.startsWith("http") }
        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")
            ?.trim()?.ifBlank { null }
            ?: doc.selectFirst(".synopsis, .entry-content p, .desc")?.text()?.trim()
                ?.ifBlank { null }
        val tags = doc.select("a[href*=/genre/]").map { it.text().trim() }
            .filter { it.isNotEmpty() }.distinct()
        val score = Regex(""""voteAverage"\s*:\s*([0-9.]+)""").find(html)
            ?.groupValues?.get(1)?.toDoubleOrNull()
            ?.takeIf { it > 0 }?.let { Score.from(it, 10) }

        val isSeries = url.contains("/tv/") || url.contains("/series/")
        if (!isSeries) {
            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                posterUrl = poster
                posterHeaders = imageHeaders
                this.year = year
                this.plot = plot
                this.tags = tags
                this.score = score
            }
        }

        val episodes = mutableListOf<Pair<String, Int>>()
        val seen = mutableSetOf<String>()
        for (anchor in doc.select(
            "a[href*=/eps/], a[href*=/episode-], a[href*=/episode/], a[href*=/season-]"
        )) {
            val href = resolveUrl(anchor.attr("href"))
            if (!href.startsWith(mainUrl) || href == url || !seen.add(href)) continue
            val epNum = Regex("""episode[-/](\d+)""").find(href)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""eps[-/](\d+)""").find(href)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""\d+""").find(anchor.text())?.value?.toIntOrNull()
                ?: (episodes.size + 1)
            episodes.add(href to epNum)
        }
        val episodeList = episodes.distinctBy { it.second }
            .sortedBy { it.second }
            .map { (epUrl, epNum) ->
                newEpisode(epUrl) {
                    season = 1
                    episode = epNum
                    name = "Episode $epNum"
                    posterUrl = poster
                }
            }
            .ifEmpty {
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
            this.score = score
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val res = app.get(data, headers = mapOf("User-Agent" to ua, "Referer" to "$mainUrl/"))
        val doc = Jsoup.parse(res.text, data)
        val html = res.text.replace("\\\"", "\"").replace("\\/", "/")
        var found = false
        val seen = mutableSetOf<String>()

        // Inline player sources: "sources":[{...,"playbackUrl":"...","quality":"720p"}]
        val sourcePattern = Regex(
            """"(?:playbackUrl|file)"\s*:\s*"([^"]+\.(?:m3u8|mp4)[^"]*)""""
        )
        for (match in sourcePattern.findAll(html)) {
            val videoUrl = resolveUrl(match.groupValues[1].trim())
            if (!seen.add(videoUrl)) continue
            val quality = Regex("""(360|480|720|1080|2160)p?""")
                .find(match.value)?.groupValues?.get(1)?.toIntOrNull()
                ?: Qualities.Unknown.value
            callback(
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
                    referer = "$mainUrl/"
                    this.quality = quality
                }
            )
            found = true
        }

        // Iframe embeds and player server links.
        val embeds = mutableSetOf<String>()
        for (iframe in doc.select("iframe")) {
            for (attr in listOf("src", "data-src", "data-litespeed-src", "data-lazy-src")) {
                iframe.attr(attr).trim().takeIf { it.isNotBlank() }
                    ?.let { embeds.add(resolveUrl(it)) }
            }
        }
        for (anchor in doc.select(
            "#player-list a[data-url], .player-list a[data-url], a[data-server][data-url]"
        )) {
            anchor.attr("data-url").trim().takeIf { it.isNotBlank() }
                ?.let { embeds.add(resolveUrl(it)) }
        }
        for (embed in embeds) {
            if (embed.contains("youtube", true) || embed.contains("youtu.be", true)) continue
            if (isCaptchaServer(embed)) continue
            if (!seen.add(embed)) continue
            when {
                embed.contains(".m3u8", true) || embed.contains(".mp4", true) -> {
                    callback(
                        newExtractorLink(
                            name,
                            name,
                            embed,
                            if (embed.contains(".m3u8", true)) {
                                ExtractorLinkType.M3U8
                            } else {
                                ExtractorLinkType.VIDEO
                            },
                        ) { referer = data }
                    )
                    found = true
                }
                else -> {
                    val ok = runCatching {
                        loadExtractor(embed, data, subtitleCallback, callback)
                    }.getOrDefault(false)
                    if (ok) found = true
                }
            }
        }
        return found
    }

    private fun isCaptchaServer(url: String): Boolean {
        val captcha = setOf("cast", "byse")
        val server = Regex("""/iframe\d*/([^/]+)/""").find(url)
            ?.groupValues?.get(1)?.lowercase()
        return server in captcha
    }
}
