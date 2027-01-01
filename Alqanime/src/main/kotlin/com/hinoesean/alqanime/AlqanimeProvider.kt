package com.hinoesean.alqanime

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
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Alqanime (alqanime.net) — WordPress anime batch site, Indonesian subtitles.
 * No streaming embed: each title page lists per-episode download links
 * (AceFile / MediaFire / PixelDrain / GoFile) grouped by resolution in
 * `.soraddl` blocks. PixelDrain links resolve to a direct file URL; the
 * other hosts go through CloudStream's built-in extractors.
 *
 * Home/search cards are `article.bs > .bsx > a.tip` with the clean title in
 * `.ntitle`, type in `.typez` and the poster as the card image.
 */
class AlqanimeProvider : MainAPI() {
    override var mainUrl = "https://alqanime.net"
    override var name = "Alqanime"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.TvSeries, TvType.Movie)

    override val mainPage = mainPageOf("home" to "Beranda")

    private val ua =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val navSlugs = setOf(
        "cara-download-di-alqanime", "faq", "daftar-anime", "genre", "genres",
        "ongoing", "season", "jadwal-rilis", "batch", "movie", "tv", "ona",
        "wp-admin", "wp-login.php", "feed", "comments",
    )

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

    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("(?i)\\s*Sub Indo.*$"), "")
        .replace(Regex("(?i)\\s*Batch.*$"), "")
        .replace(Regex("(?i)\\s*Episode\\s*\\(?\\d+.*$"), "")
        .trim()

    private fun cardFrom(article: Element): SearchResponse? {
        val anchor: Element = article.select(".bsx a.tip").firstOrNull()
            ?: article.select("a[href]").firstOrNull() ?: return null
        val href = resolveUrl(anchor.attr("href"))
        if (!href.startsWith(mainUrl)) return null
        val slug = href.removePrefix(mainUrl).trim('/')
        if (slug.isEmpty() || slug.contains('/') || slug in navSlugs) return null
        val title = cleanTitle(
            anchor.select(".ntitle").firstOrNull()?.text()?.trim().orEmpty()
                .ifBlank { anchor.attr("title") }
        )
        if (title.length < 2) return null
        val img: Element? = anchor.select("img").firstOrNull()
        val poster = img?.let {
            listOf("src", "data-src", "data-lazy-src")
                .firstNotNullOfOrNull { attr ->
                    it.attr(attr).takeIf { v -> v.startsWith("http") }
                }
        }
        val type = anchor.select(".typez").firstOrNull()?.text()?.trim().orEmpty()
        val isMovie = type.contains("Movie", true) ||
            anchor.attr("title").contains(" Movie", true)
        return if (isMovie) {
            newMovieSearchResponse(title, href, TvType.Movie) { posterUrl = poster }
        } else {
            newAnimeSearchResponse(title, href, TvType.Anime) { posterUrl = poster }
        }
    }

    private fun cardsIn(root: Element): List<SearchResponse> {
        val seen = mutableSetOf<String>()
        return root.select("article.bs").mapNotNull { cardFrom(it) }
            .filter { seen.add(it.url) }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)
        val doc = fetch("$mainUrl/")
        val sectionNames = listOf(
            "Lagi Hangat Saat ini", "Rilisan Terbaru", "Selesai Tayang", "Film Layar Lebar",
        )
        // Walk headings and cards in document order; cards belong to the
        // most recent known section heading.
        val bySection = linkedMapOf<String, MutableList<SearchResponse>>()
        var current: String? = null
        for (element in doc.select("h3, article.bs")) {
            if (element.tagName() == "h3") {
                val text = element.text().trim()
                current = sectionNames.firstOrNull { text.equals(it, true) }
                continue
            }
            val section = current ?: continue
            val card = cardFrom(element) ?: continue
            val list = bySection.getOrPut(section) { mutableListOf() }
            if (list.none { it.url == card.url }) list.add(card)
        }
        val lists = sectionNames.mapNotNull { name ->
            val cards = bySection[name].orEmpty().take(30)
            if (cards.isEmpty()) null else HomePageList(name, cards)
        }
        return newHomePageResponse(lists, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val doc = fetch("$mainUrl/?s=${URLEncoder.encode(q, "UTF-8")}")
        return cardsIn(doc.body())
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    /** Episode blocks: `.soraddl` with an `Episode NN` heading (or Batch). */
    private fun episodeBlocks(doc: Document): List<Pair<Int?, Element>> =
        doc.select(".soraddl").map { block ->
            val heading = block.select(".sorattl h3, h3").firstOrNull()?.text().orEmpty()
            val ep = Regex("(?i)episode\\s*0*(\\d+)").find(heading)
                ?.groupValues?.get(1)?.toIntOrNull()
            ep to block
        }

    override suspend fun load(url: String): LoadResponse? {
        val doc = fetch(url)
        val rawTitle = doc.select("h1").firstOrNull()?.text()?.trim().orEmpty()
        if (rawTitle.isEmpty()) return null
        val title = cleanTitle(rawTitle)
        val poster: String? = doc.select(".thumb img").firstOrNull()?.attr("src")
            ?.takeIf { it.startsWith("http") }
            ?: doc.select("meta[property=og:image]").firstOrNull()?.attr("content")
        val plot: String? = doc.select(".entry-content p")
            .map { it.text().trim() }.filter { it.isNotEmpty() }
            .joinToString("\n\n").takeIf { it.isNotBlank() }
        val tags: List<String> = doc.select(".genxed a").map { it.text().trim() }
            .filter { it.isNotEmpty() }.distinct()
        val year = Regex("(\\d{4})").find(
            doc.select(".spe").text()
        )?.groupValues?.get(1)?.toIntOrNull()

        val episodeNumbers = episodeBlocks(doc).mapNotNull { it.first }.distinct().sorted()
        val isMovie = episodeNumbers.isEmpty() ||
            Regex("Tipe:\\s*Movie", RegexOption.IGNORE_CASE).containsMatchIn(doc.text())

        return if (isMovie) {
            newMovieLoadResponse(title, url, TvType.Movie, "$url|0") {
                posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        } else {
            val episodes = episodeNumbers.map { ep ->
                newEpisode("$url|$ep") {
                    episode = ep
                    name = "Episode $ep"
                }
            }
            newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
                posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val pageUrl = data.substringBefore("|")
        val episode = data.substringAfter("|", "0").toIntOrNull() ?: 0
        val doc = fetch(pageUrl)
        var found = false
        val seen = mutableSetOf<String>()

        for ((blockEpisode, block) in episodeBlocks(doc)) {
            // Series: only the chosen episode; Batch blocks (no number) are
            // archives and skipped. Movie: every block.
            if (episode != 0 && blockEpisode != episode) continue
            for (row in block.select("table tr")) {
                val quality = getQualityFromName(
                    row.select(".res").firstOrNull()?.text().orEmpty()
                )
                for (anchor in row.select(".slink a[href]")) {
                    val href = resolveUrl(anchor.attr("href"))
                    if (!href.startsWith("http") || href.startsWith(mainUrl)) continue
                    if (!seen.add(href)) continue
                    val label = anchor.text().trim().ifBlank { "Link" }
                    found = emitHostLink(href, label, quality, subtitleCallback, callback) || found
                }
            }
        }
        return found
    }

    private suspend fun emitHostLink(
        href: String,
        label: String,
        quality: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        // PixelDrain: direct file API.
        Regex("pixeldrain\\.com/(?:u|api/file)/([A-Za-z0-9]+)").find(href)?.let { match ->
            val id = match.groupValues[1]
            callback(
                newExtractorLink(
                    source = "Alqanime",
                    name = "PixelDrain",
                    url = "https://pixeldrain.com/api/file/$id?download",
                    type = ExtractorLinkType.VIDEO,
                ) {
                    this.quality = quality
                    headers = mapOf("User-Agent" to ua)
                }
            )
            return true
        }
        // Direct video files.
        if (href.contains(".mp4", true) || href.contains(".mkv", true) ||
            href.contains(".m3u8", true)
        ) {
            callback(
                newExtractorLink(
                    source = "Alqanime",
                    name = "Alqanime $label",
                    url = href,
                    type = if (href.contains(".m3u8", true)) {
                        ExtractorLinkType.M3U8
                    } else {
                        ExtractorLinkType.VIDEO
                    },
                ) {
                    this.quality = quality
                    headers = mapOf("User-Agent" to ua, "Referer" to "$mainUrl/")
                }
            )
            return true
        }
        // Everything else (MediaFire, AceFile, GoFile, ...)
        // goes through CloudStream's built-in extractors.
        return try {
            loadExtractor(href, "$mainUrl/", subtitleCallback, callback)
        } catch (_: Exception) {
            false
        }
    }
}
