package com.hinoesean.oploverz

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
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/**
 * Oploverz (oploverz.xin) provider for the HinoeSean Akses repository.
 *
 * The site is a SvelteKit app: catalog/detail pages are server-rendered HTML,
 * and episode/movie watch pages carry their stream sources inside the
 * SvelteKit `__data.json` payload (Blogger video embeds, Filedon, etc.).
 * Adult/erotic titles are hidden everywhere.
 */
class OploverzProvider : MainAPI() {
    override var mainUrl = "https://oploverz.xin"
    override var name = "Oploverz"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.TvSeries, TvType.Movie)

    override val mainPage = mainPageOf(
        "home" to "Rilis Terbaru",
        "list" to "Daftar Judul",
    )

    private val ua =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val adultRegex = Regex(
        """(?i)\b(hentai|ecchi|bokep|porn\w*|adult|erotic\w*|xxx|jav|nude|nudity|underwear|panties|lingerie)\b|(?<!\d)(18|21)\+(?!\d)"""
    )

    private fun isBlocked(text: String): Boolean = adultRegex.containsMatchIn(text)

    private suspend fun fetchDoc(url: String): Document {
        val res = app.get(url, headers = mapOf("User-Agent" to ua, "Referer" to "$mainUrl/"))
        return Jsoup.parse(res.text, url)
    }

    private fun card(title: String, href: String, poster: String?): SearchResponse? {
        val clean = title.trim()
        if (clean.isEmpty() || isBlocked(clean)) return null
        val url = if (href.startsWith("http")) href else "$mainUrl$href"
        return if (url.contains("/movie/")) {
            newMovieSearchResponse(clean, url, TvType.Movie) { posterUrl = poster }
        } else {
            newAnimeSearchResponse(clean, url, TvType.Anime) { posterUrl = poster }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)
        return if (request.data == "list") {
            val doc = fetchDoc("$mainUrl/series")
            val cards = doc.select("a[href^=/series/], a[href^=/movie/]")
                .mapNotNull { a ->
                    val href = a.attr("href")
                    if (href.contains("/episode/") || href.count { it == '/' } != 2) {
                        return@mapNotNull null
                    }
                    card(a.text(), href, null)
                }
                .distinctBy { it.url }
                .take(60)
            newHomePageResponse(
                if (cards.isEmpty()) emptyList() else listOf(HomePageList(request.name, cards)),
                hasNext = false,
            )
        } else {
            val doc = fetchDoc(mainUrl)
            val seen = mutableSetOf<String>()
            val cards = doc.select("a[href^=/series/], a[href^=/movie/]")
                .mapNotNull { a ->
                    val href = a.attr("href")
                    if (href.contains("/episode/") || href.count { it == '/' } != 2) {
                        return@mapNotNull null
                    }
                    if (!seen.add(href)) return@mapNotNull null
                    val img = a.selectFirst("img")
                    val title = img?.attr("alt")?.removePrefix("Poster ")?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?: a.selectFirst("p")?.text()?.trim().orEmpty()
                    val poster = img?.attr("src")?.takeIf { it.startsWith("http") }
                    card(title, href, poster)
                }
                .take(40)
            newHomePageResponse(
                if (cards.isEmpty()) emptyList() else listOf(HomePageList(request.name, cards)),
                hasNext = false,
            )
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty() || isBlocked(q)) return emptyList()
        // The site search is client-side over the full alphabetical index.
        val doc = fetchDoc("$mainUrl/series")
        return doc.select("a[href^=/series/], a[href^=/movie/]")
            .mapNotNull { a ->
                val href = a.attr("href")
                if (href.contains("/episode/") || href.count { it == '/' } != 2) {
                    return@mapNotNull null
                }
                val title = a.text().trim()
                if (!title.contains(q, ignoreCase = true)) return@mapNotNull null
                card(title, href, null)
            }
            .distinctBy { it.url }
            .take(40)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val doc = fetchDoc(url)
        val rawTitle = doc.selectFirst("meta[property=og:title]")?.attr("content")
            ?: doc.title()
        val title = rawTitle
            .removePrefix("Nonton ")
            .substringBefore(" Sub Indo")
            .substringBefore(" | Oploverz")
            .trim()
        if (title.isEmpty() || isBlocked(title)) return null
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
        val plot = doc.selectFirst("meta[name=description]")?.attr("content")
        val genreText = doc.select("dd").firstOrNull { dd ->
            dd.previousElementSibling()?.text()?.contains("Genre", true) == true
        }?.text().orEmpty()
        if (isBlocked(genreText)) return null
        val tags = genreText.split(",").map { it.trim() }.filter { it.isNotEmpty() }

        return if (url.contains("/movie/")) {
            // Watch page is /movie/<slug>/<id>; fall back to the detail URL.
            val watch = doc.select("a[href^=/movie/]")
                .map { it.attr("href") }
                .firstOrNull { Regex("""/movie/[^/]+/\d+""").matches(it) }
            val data = if (watch != null) "$mainUrl$watch" else url
            newMovieLoadResponse(title, url, TvType.Movie, data) {
                posterUrl = poster
                this.plot = plot
                this.tags = tags
            }
        } else {
            val slug = url.substringAfter("/series/").substringBefore("/")
            val episodeNumbers = doc.select("a[href*=/episode/]")
                .mapNotNull { a ->
                    Regex("""/episode/(\d+)""").find(a.attr("href"))
                        ?.groupValues?.get(1)?.toIntOrNull()
                }
                .distinct()
                .sorted()
            val episodes = episodeNumbers.map { ep ->
                newEpisode("$mainUrl/series/$slug/episode/$ep") {
                    episode = ep
                    name = "Episode $ep"
                }
            }
            newAnimeLoadResponse(title, url, TvType.Anime) {
                posterUrl = poster
                this.plot = plot
                this.tags = tags
                addEpisodes(com.lagradost.cloudstream3.DubStatus.Subbed, episodes)
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        // Stream sources live in the SvelteKit data payload of the watch page.
        val payloadUrl = data.trimEnd('/') + "/__data.json"
        val payload = try {
            app.get(
                payloadUrl,
                headers = mapOf("User-Agent" to ua, "Referer" to data),
            ).text
        } catch (_: Exception) {
            ""
        }
        val page = try {
            app.get(data, headers = mapOf("User-Agent" to ua, "Referer" to "$mainUrl/")).text
        } catch (_: Exception) {
            ""
        }
        val text = payload + "\n" + page.replace("\\u002F", "/").replace("\\/", "/")

        var found = false
        val seen = mutableSetOf<String>()

        // Direct media files.
        Regex("""https?://[^\s"'\\<>]+\.(?:mp4|m3u8)(?:\?[^\s"'\\<>]*)?""")
            .findAll(text)
            .map { it.value }
            .filter { seen.add(it) }
            .forEach { link ->
                callback(
                    newExtractorLink(
                        source = name,
                        name = name,
                        url = link,
                        type = if (link.contains(".m3u8")) {
                            ExtractorLinkType.M3U8
                        } else {
                            ExtractorLinkType.VIDEO
                        },
                    ) { referer = data }
                )
                found = true
            }

        // Known embed/file hosts go through CloudStream's extractors.
        val hostRegex = Regex(
            """https?://(?:www\.)?(?:blogger\.com/video\.g\?token=[A-Za-z0-9_\-]+|filedon\.co/(?:view|embed|e)/[A-Za-z0-9]+|doodstream\.com/e/[A-Za-z0-9]+|filemoon\.[a-z]+/e/[A-Za-z0-9]+|mp4upload\.com/embed-[A-Za-z0-9]+\.html|streamtape\.com/e/[A-Za-z0-9]+|vidhide[a-z]*\.[a-z]+/(?:v|embed)/[A-Za-z0-9]+|filelions\.[a-z]+/(?:v|embed)/[A-Za-z0-9]+)"""
        )
        val embeds = hostRegex.findAll(text).map { it.value }.distinct().toList()
        for (embed in embeds) {
            try {
                if (loadExtractor(embed, data, subtitleCallback, callback)) found = true
            } catch (_: Exception) {
            }
        }
        return found
    }
}
