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
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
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
 * (AceFile / MediaFire / PixelDrain / MiteDrive / Google Drive) grouped by
 * resolution. PixelDrain links resolve to a direct file URL; the other hosts
 * go through CloudStream's built-in extractors.
 */
class AlqanimeProvider : MainAPI() {
    override var mainUrl = "https://alqanime.net"
    override var name = "Alqanime"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.TvSeries, TvType.Movie)

    override val mainPage = mainPageOf(
        "home" to "Beranda",
        "latest" to "Rilisan Terbaru",
    )

    private val ua =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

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

    private fun Element.poster(): String? {
        val img: Element = select("img").firstOrNull() ?: return null
        return listOf("data-src", "data-lazy-src", "srcset", "src")
            .firstNotNullOfOrNull { attr ->
                img.attr(attr).takeIf { it.isNotBlank() }
                    ?.substringBefore(" ")?.takeIf { it.startsWith("http") }
            }
    }

    private fun cardFrom(anchor: Element): SearchResponse? {
        val href = resolveUrl(anchor.attr("href"))
        if (!href.startsWith(mainUrl)) return null
        val path = href.removePrefix(mainUrl).trim('/')
        if (path.isEmpty() || path.contains('/')) return null
        if (path in setOf("wp-admin", "wp-login.php", "feed", "comments")) return null
        val titleAttr = anchor.attr("title").ifBlank {
            anchor.select("img").firstOrNull()?.attr("alt").orEmpty()
        }
        val title = cleanTitle(titleAttr.ifBlank { anchor.text() })
        if (title.length < 2) return null
        val poster = anchor.poster()
            ?: anchor.parent()?.poster()
            ?: anchor.parent()?.parent()?.poster()
        val isMovie = titleAttr.contains("Movie", true) ||
            anchor.text().contains("Movie", true)
        return if (isMovie) {
            newMovieSearchResponse(title, href, TvType.Movie) { posterUrl = poster }
        } else {
            newAnimeSearchResponse(title, href, TvType.Anime) { posterUrl = poster }
        }
    }

    private fun cardsIn(root: Element): List<SearchResponse> {
        val seen = mutableSetOf<String>()
        return root.select("a[href]").mapNotNull { cardFrom(it) }
            .filter { seen.add(it.url) }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data == "latest") {
            val url = if (page <= 1) "$mainUrl/" else "$mainUrl/page/$page/"
            val doc = fetch(url)
            val cards = cardsIn(doc.body())
            return newHomePageResponse(
                if (cards.isEmpty()) emptyList()
                else listOf(HomePageList("Rilisan Terbaru", cards)),
                hasNext = doc.select("a.next, .pagination a:contains(Next)").firstOrNull() != null,
            )
        }
        if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)
        val doc = fetch("$mainUrl/")
        val sectionNames = listOf(
            "Lagi Hangat", "Rilisan Terbaru", "Selesai Tayang", "Film Layar Lebar",
        )
        val lists = mutableListOf<HomePageList>()
        val headings: List<Element> = doc.select("h1, h2, h3")
        for (heading in headings) {
            val headingText = heading.text().trim()
            val name = sectionNames.firstOrNull { headingText.contains(it, true) }
                ?: continue
            if (lists.any { it.name == name }) continue
            // Collect cards between this heading and the next section heading.
            val container = heading.parent() ?: continue
            var cards = cardsIn(container)
            if (cards.size < 3) {
                // Walk following siblings until the next known heading.
                val collected = mutableListOf<SearchResponse>()
                var node = heading.nextElementSibling()
                var guard = 0
                while (node != null && guard++ < 40) {
                    if (node.tagName() in setOf("h1", "h2", "h3") &&
                        sectionNames.any { node.text().contains(it, true) }
                    ) break
                    collected += cardsIn(node)
                    node = node.nextElementSibling()
                }
                if (collected.isNotEmpty()) cards = collected
            }
            val unique = cards.distinctBy { it.url }.take(30)
            if (unique.isNotEmpty()) lists.add(HomePageList(name, unique))
        }
        if (lists.isEmpty()) {
            val cards = cardsIn(doc.body())
            if (cards.isNotEmpty()) lists.add(HomePageList("Rilisan Terbaru", cards))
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

    override suspend fun load(url: String): LoadResponse? {
        val doc = fetch(url)
        val rawTitle = doc.select("h1").firstOrNull()?.text()?.trim().orEmpty()
        if (rawTitle.isEmpty()) return null
        val title = cleanTitle(rawTitle)
        val poster: String? = doc.select("meta[property=og:image]").firstOrNull()?.attr("content")
            ?: doc.select("article img, .thumb img, .poster img").firstOrNull()?.let { img ->
                resolveUrl(img.attr("src").ifBlank { img.attr("data-src") })
                    .takeIf { it.isNotBlank() }
            }
        val plot: String? = doc.select("p").map { it.text().trim() }
            .firstOrNull { it.length > 80 && !it.contains("Download episode", true) }
        val year = Regex("Dirilis:\\s*(\\d{4})").find(doc.text())
            ?.groupValues?.get(1)?.toIntOrNull()
        val tags: List<String> = doc.select("a[href*=/genre/]").map { it.text().trim() }
            .filter { it.isNotEmpty() }.distinct()

        // Episodes: headings like "Episode 10" / "Episode 01" / "Batch".
        val episodeNumbers = sortedSetOf<Int>()
        doc.select("h2, h3, h4").forEach { heading ->
            Regex("(?i)episode\\s*0*(\\d+)").find(heading.text())
                ?.groupValues?.get(1)?.toIntOrNull()?.let { episodeNumbers.add(it) }
        }
        val isMovie = rawTitle.contains("Movie", true) ||
            Regex("Tipe:\\s*Movie", RegexOption.IGNORE_CASE).containsMatchIn(doc.text()) ||
            episodeNumbers.isEmpty()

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

        // Walk headings; links under "Episode NN" belong to that episode,
        // links under "Batch" are skipped for series (archives, not streams).
        var currentEpisode: Int? = null
        var inBatch = false
        val elements = doc.select("h2, h3, h4, a[href]")
        for (element in elements) {
            if (element.tagName() in setOf("h2", "h3", "h4")) {
                val text = element.text()
                inBatch = text.contains("batch", true)
                currentEpisode = Regex("(?i)episode\\s*0*(\\d+)").find(text)
                    ?.groupValues?.get(1)?.toIntOrNull()
                continue
            }
            val href = resolveUrl(element.attr("href"))
            if (!href.startsWith("http") || href.startsWith(mainUrl)) continue
            if (episode != 0 && (inBatch || currentEpisode != episode)) continue
            if (!seen.add(href)) continue
            val label = element.text().trim().ifBlank { "Link" }
            val rowText = element.parent()?.parent()?.text().orEmpty()
            val quality = getQualityFromName(
                Regex("(360|480|720|1080)p").find(rowText)?.value ?: label
            )
            found = emitHostLink(href, label, quality, subtitleCallback, callback) || found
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
                    name = "PixelDrain $label",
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
        // Everything else (MediaFire, AceFile, MiteDrive, Google Drive, ...)
        // goes through CloudStream's built-in extractors.
        return try {
            loadExtractor(href, "$mainUrl/", subtitleCallback, callback)
        } catch (_: Exception) {
            false
        }
    }
}
