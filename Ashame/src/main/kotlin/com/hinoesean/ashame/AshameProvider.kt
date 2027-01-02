package com.hinoesean.ashame

import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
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
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup

/**
 * Ashame Fansub (ashamefansub.github.io) — Japanese drama/movie, Indonesian
 * subtitles. Static GitHub Pages site: the catalog is plain JSON
 * (/data/katalog.json, katalog-data-series.json, katalog-data-movie.json),
 * detail pages are static HTML with schema.org JSON-LD, and every episode
 * download goes through a safelink shortener (sfl.gl / pndk.to / sfe.ad).
 * loadLinks follows the shortlink redirect and hands the final host to
 * CloudStream's extractors; if the shortener serves a bot challenge, no
 * link is produced (never bypassed).
 */
class AshameProvider : MainAPI() {
    override var mainUrl = "https://ashamefansub.github.io"
    override var name = "Ashame"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie)

    override val mainPage = mainPageOf("home" to "Beranda")

    private val ua =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private data class Item(
        val title: String,
        val url: String,
        val category: String,
        val status: String,
        val poster: String?,
    )

    private val shortenerHosts = listOf("sfl.gl", "pndk.to", "sfe.ad")

    private suspend fun fetchText(url: String): String =
        app.get(
            url,
            headers = mapOf("User-Agent" to ua, "Referer" to "$mainUrl/"),
            timeout = 15L,
        ).text

    private suspend fun catalog(path: String): List<Item> {
        val arr = JSONArray(fetchText("$mainUrl$path"))
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val title = o.optString("title").trim()
            val rel = o.optString("url").trim()
            if (title.isEmpty() || rel.isEmpty()) return@mapNotNull null
            Item(
                title = title,
                url = if (rel.startsWith("http")) rel else mainUrl + rel,
                category = o.optString("category"),
                status = o.optString("status"),
                poster = o.optString("thumbnail").takeIf { it.startsWith("http") },
            )
        }
    }

    private fun Item.toCard(): SearchResponse =
        if (category == "movie") {
            newMovieSearchResponse(title, url, TvType.Movie) { posterUrl = poster }
        } else {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) { posterUrl = poster }
        }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)
        val all = catalog("/data/katalog.json")
        val lists = mutableListOf<HomePageList>()
        val ongoing = all.filter { it.category == "series" && it.status == "ongoing" }
        val series = all.filter { it.category == "series" }
        val movies = all.filter { it.category == "movie" }
        if (ongoing.isNotEmpty()) lists.add(HomePageList("Series On Going", ongoing.map { it.toCard() }))
        if (series.isNotEmpty()) lists.add(HomePageList("Series / Dorama", series.map { it.toCard() }))
        if (movies.isNotEmpty()) lists.add(HomePageList("Movie", movies.map { it.toCard() }))
        return newHomePageResponse(lists, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        return catalog("/data/katalog.json")
            .filter { it.title.lowercase().contains(q) }
            .map { it.toCard() }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val doc = Jsoup.parse(fetchText(url), url)
        var title = doc.selectFirst("h1")?.text()?.trim().orEmpty()
        var plot: String? = null
        var poster: String? = null
        var genres: List<String> = emptyList()
        var year: Int? = null
        // schema.org JSON-LD carries the clean metadata
        for (script in doc.select("script[type=application/ld+json]")) {
            try {
                val o = JSONObject(script.data())
                if (o.optString("name").isNotBlank()) title = o.optString("name").trim()
                plot = o.optString("description").takeIf { it.isNotBlank() } ?: plot
                poster = o.optString("image").takeIf { it.startsWith("http") } ?: poster
                val g = o.optJSONArray("genre")
                if (g != null) genres = (0 until g.length()).map { g.optString(it) }
                    .filter { it.isNotBlank() }
                year = Regex("""\d{4}""").find(o.optString("startDate"))
                    ?.value?.toIntOrNull() ?: year
            } catch (_: Exception) {
            }
        }
        if (title.isEmpty()) {
            title = doc.title().substringBefore(" Subtitle").trim()
        }
        if (poster == null) {
            poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?.takeIf { it.startsWith("http") }
        }
        if (year == null) {
            year = Regex("""\((\d{4})\)""").find(doc.title())?.groupValues?.get(1)?.toIntOrNull()
        }
        val isMovie = url.contains("/film/")
        val links = downloadLinks(doc)
        return if (isMovie) {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                posterUrl = poster
                this.plot = plot
                this.year = year
                tags = genres
            }
        } else {
            val episodes = links.mapIndexed { idx, (label, href) ->
                val num = label.filter { it.isDigit() }.toIntOrNull() ?: (idx + 1)
                newEpisode("$url|$href") {
                    episode = num
                    name = "Episode $num"
                }
            }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                posterUrl = poster
                this.plot = plot
                this.year = year
                tags = genres
            }
        }
    }

    /** Episode/movie download anchors: safelink shorteners only. */
    private fun downloadLinks(doc: org.jsoup.nodes.Document): List<Pair<String, String>> {
        val seen = mutableSetOf<String>()
        return doc.select("a[href]").mapNotNull { a ->
            val href = a.attr("abs:href").ifEmpty { a.attr("href") }
            if (shortenerHosts.none { href.contains(it) }) return@mapNotNull null
            if (!seen.add(href)) return@mapNotNull null
            a.text().trim() to href
        }
    }

    /**
     * Bot-challenge / safelink-interstitial markers. Verified from the VM
     * 2027-01-02: sfl.gl answers plain HTTP with a Cloudflare managed
     * challenge (403 "Just a moment...", cf_chl), while pndk.to / sfe.ad
     * redirect to a safelinkearn ad article that carries no destination
     * link in its HTML. Neither is bypassed; both simply yield no link.
     */
    private fun isBlockedPage(code: Int, body: String): Boolean {
        if (code == 403 || code == 503) return true
        val markers = listOf(
            "just a moment", "cf_chl", "challenges.cloudflare.com",
            "attention required", "verify you are human", "turnstile",
            "safelinkearn.com",
        )
        return markers.any { body.contains(it, true) }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        var found = false
        try {
            val pageUrl = data.substringBefore("|")
            val shortlinks = if (data.contains("|")) {
                listOf(data.substringAfter("|"))
            } else {
                // Movie: data is the detail page itself.
                downloadLinks(Jsoup.parse(fetchText(pageUrl), pageUrl)).map { it.second }
            }
            for (short in shortlinks) {
                try {
                    if (resolveShortlink(short, pageUrl, subtitleCallback, callback)) {
                        found = true
                    }
                } catch (e: Exception) {
                    if (e is java.util.concurrent.CancellationException) throw e
                    // One bad shortlink must never crash playback.
                }
            }
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
        }
        return found
    }

    /** Follow one safelink redirect chain; true only if a link was emitted. */
    private suspend fun resolveShortlink(
        short: String,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (!short.startsWith("http")) return false
        val response = try {
            app.get(
                short,
                headers = mapOf("User-Agent" to ua, "Referer" to pageUrl),
                allowRedirects = true,
                timeout = 15L,
            )
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            return false
        }
        var finalUrl = response.url.takeIf { it.startsWith("http") } ?: return false
        // Still on the shortener (challenge) or a blocked page: clean
        // "no links", never a bypass attempt.
        if (shortenerHosts.any { finalUrl.contains(it) }) return false
        if (response.code == 403 || response.code == 503) return false
        // Direct file first, before touching the body (never download a
        // whole video just to inspect it).
        val path = finalUrl.substringBefore("?").lowercase()
        if (path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".m3u8")) {
            callback(
                newExtractorLink(
                    source = name,
                    name = name,
                    url = finalUrl,
                    type = if (path.endsWith(".m3u8")) {
                        ExtractorLinkType.M3U8
                    } else {
                        ExtractorLinkType.VIDEO
                    },
                ) { referer = pageUrl }
            )
            return true
        }
        val body = try {
            response.text
        } catch (_: Exception) {
            ""
        }
        if (isBlockedPage(response.code, body)) return false
        // A plain meta-refresh to the real host is just another redirect.
        Regex(
            """<meta[^>]+http-equiv=["']refresh["'][^>]+content=["'][^"']*url=([^"']+)["']""",
            RegexOption.IGNORE_CASE,
        ).find(body)?.groupValues?.get(1)?.trim()?.let { refresh ->
            if (refresh.startsWith("http") &&
                shortenerHosts.none { refresh.contains(it) }
            ) {
                finalUrl = refresh
            }
        }
        // Real file host (MediaFire / PixelDrain / GoFile / ...): hand it to
        // CloudStream's extractors, guarded — an extractor throwing here was
        // the instant bounce-out on the phone.
        return try {
            loadExtractor(finalUrl, pageUrl, subtitleCallback, callback)
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            false
        }
    }
}
