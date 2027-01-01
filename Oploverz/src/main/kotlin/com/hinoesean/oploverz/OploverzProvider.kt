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
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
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
        "trending" to "Sedang Trending",
        "latest" to "Rilis Terbaru",
        "added" to "Tayangan Baru Ditambahkan",
        "list" to "Daftar Judul",
    )

    private val ua =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private suspend fun fetchDoc(url: String): Document {
        val res = app.get(url, headers = mapOf("User-Agent" to ua, "Referer" to "$mainUrl/"))
        return Jsoup.parse(res.text, url)
    }

    private fun card(title: String, href: String, poster: String?): SearchResponse? {
        val clean = title.trim()
        if (clean.isEmpty()) return null
        val url = if (href.startsWith("http")) href else "$mainUrl$href"
        return if (url.contains("/movie/")) {
            newMovieSearchResponse(clean, url, TvType.Movie) { posterUrl = poster }
        } else {
            newAnimeSearchResponse(clean, url, TvType.Anime) { posterUrl = poster }
        }
    }

    /** Cards from one home section (between its heading and the next). */
    private fun sectionCards(doc: Document, heading: String): List<SearchResponse> {
        val head = doc.select("h2").firstOrNull { it.text().trim() == heading }
            ?: return emptyList()
        var section = head.parent()
        while (section != null && section.select("a[href^=/series/], a[href^=/movie/]").isEmpty()) {
            section = section.parent()
        }
        // Walk up until the container holds cards but not the next heading.
        while (section != null) {
            val headings = section.select("h2").map { it.text().trim() }
            if (headings.size > 1) break
            val parent = section.parent() ?: break
            if (parent.select("h2").size > 1) break
            section = parent
        }
        val root = section ?: return emptyList()
        val seen = mutableSetOf<String>()
        return root.select("a[href^=/series/], a[href^=/movie/]")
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
    }

    /**
     * Full title index from the SvelteKit devalue payload of /series.
     * Each title object carries slug/title/poster; values may be indices
     * into the payload array, so resolve them.
     */
    private suspend fun titleIndex(): List<Triple<String, String, String?>> {
        val text = try {
            app.get(
                "$mainUrl/series/__data.json",
                headers = mapOf("User-Agent" to ua, "Referer" to "$mainUrl/series"),
            ).text
        } catch (_: Exception) {
            return emptyList()
        }
        val root = try {
            com.fasterxml.jackson.databind.ObjectMapper().readTree(text)
        } catch (_: Exception) {
            return emptyList()
        }
        val nodes = root.path("nodes")
        var array: com.fasterxml.jackson.databind.JsonNode? = null
        for (node in nodes) {
            val data = node.path("data")
            if (data.isArray && data.size() > 1000) array = data
        }
        val arr = array ?: return emptyList()
        fun resolve(node: com.fasterxml.jackson.databind.JsonNode?): String? {
            if (node == null) return null
            if (node.isTextual) return node.asText()
            if (node.isNumber) {
                val target = arr.get(node.asInt()) ?: return null
                return if (target.isTextual) target.asText() else null
            }
            return null
        }
        val out = mutableListOf<Triple<String, String, String?>>()
        val seen = mutableSetOf<String>()
        for (item in arr) {
            if (!item.isObject || !item.has("slug") || !item.has("title")) continue
            val slug = resolve(item.get("slug")) ?: continue
            val title = resolve(item.get("title"))?.trim().orEmpty()
            if (title.isEmpty() || !seen.add(slug)) continue
            val poster = resolve(item.get("poster"))?.takeIf { it.startsWith("http") }
            val type = resolve(item.get("releaseType")).orEmpty()
            val href = if (type.equals("Movie", true)) "/movie/$slug" else "/series/$slug"
            out.add(Triple(title, href, poster))
        }
        return out
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)
        val cards = if (request.data == "list") {
            titleIndex().take(60).mapNotNull { (title, href, poster) ->
                card(title, href, poster)
            }
        } else {
            val doc = fetchDoc(mainUrl)
            sectionCards(doc, request.name)
        }
        return newHomePageResponse(
            if (cards.isEmpty()) emptyList() else listOf(HomePageList(request.name, cards)),
            hasNext = false,
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        return titleIndex()
            .filter { it.first.contains(q, ignoreCase = true) }
            .take(40)
            .mapNotNull { (title, href, poster) -> card(title, href, poster) }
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
        if (title.isEmpty()) return null
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
        val plot = doc.selectFirst("meta[name=description]")?.attr("content")
        val genreText = doc.select("dd").firstOrNull { dd ->
            dd.previousElementSibling()?.text()?.contains("Genre", true) == true
        }?.text().orEmpty()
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
            newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
                posterUrl = poster
                this.plot = plot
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

        suspend fun emit(link: String, label: String, referer: String) {
            if (!seen.add(link)) return
            callback(
                newExtractorLink(
                    source = name,
                    name = label,
                    url = link,
                    type = if (link.contains(".m3u8")) {
                        ExtractorLinkType.M3U8
                    } else {
                        ExtractorLinkType.VIDEO
                    },
                ) {
                    this.referer = referer
                    headers = mapOf("User-Agent" to ua)
                }
            )
            found = true
        }

        // Direct media files.
        for (match in Regex("""https?://[^\s"'\\<>]+\.(?:mp4|m3u8)(?:\?[^\s"'\\<>]*)?""")
            .findAll(text)) {
            emit(match.value, name, data)
        }

        // Blogger embeds: the embed page carries googlevideo stream URLs.
        // CloudStream's built-in extractor does not open these, so do it here.
        val bloggerRegex = Regex(
            """https?://(?:www\.)?blogger\.com/video\.g\?token=[A-Za-z0-9_\-]+"""
        )
        for (embed in bloggerRegex.findAll(text).map { it.value }.distinct()) {
            try {
                val embedPage = app.get(
                    embed,
                    headers = mapOf("User-Agent" to ua, "Referer" to data),
                ).text
                val decoded = embedPage
                    .replace("\\u003d", "=")
                    .replace("\\u0026", "&")
                    .replace("\\/", "/")
                    .replace("&quot;", "\"")
                    .replace("&amp;", "&")
                val links = Regex("""https://[^\s"']*googlevideo\.com/videoplayback[^\s"']*""")
                    .findAll(decoded)
                    .map { it.value }
                    .distinct()
                    // itag 18 = 360p mp4, 22 = 720p mp4; skip 3gp/audio-only.
                    .filter { link ->
                        val itag = Regex("""[?&]itag=(\d+)""").find(link)
                            ?.groupValues?.get(1)
                        itag == null || itag in setOf("18", "22", "37", "59", "78")
                    }
                    .toList()
                for (link in links) emit(link, "$name Blogger", "https://www.blogger.com/")
            } catch (_: Exception) {
            }
        }

        // Filedon: the view page props carry the storage path + bucket URL.
        val filedonRegex = Regex("""https?://filedon\.co/(?:view|embed|e)/[A-Za-z0-9]+""")
        for (embed in filedonRegex.findAll(text).map { it.value }.distinct()) {
            try {
                val viewPage = app.get(
                    embed,
                    headers = mapOf("User-Agent" to ua, "Referer" to data),
                ).text.replace("\\/", "/").replace("&quot;", "\"")
                val path = Regex(""""path":"([^"]+\.(?:mp4|mkv|webm))"""")
                    .find(viewPage)?.groupValues?.get(1)
                val bucket = Regex(""""s3_url":"(https://[^"]+)"""")
                    .find(viewPage)?.groupValues?.get(1)
                if (path != null && bucket != null) {
                    val encoded = path.split("/").joinToString("/") {
                        java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20")
                    }
                    emit("$bucket/$encoded", "$name Filedon", embed)
                }
            } catch (_: Exception) {
            }
        }

        // Other known embed/file hosts go through CloudStream's extractors.
        val hostRegex = Regex(
            """https?://(?:www\.)?(?:doodstream\.com/e/[A-Za-z0-9]+|filemoon\.[a-z]+/e/[A-Za-z0-9]+|mp4upload\.com/embed-[A-Za-z0-9]+\.html|streamtape\.com/e/[A-Za-z0-9]+|vidhide[a-z]*\.[a-z]+/(?:v|embed)/[A-Za-z0-9]+|filelions\.[a-z]+/(?:v|embed)/[A-Za-z0-9]+)"""
        )
        for (embed in hostRegex.findAll(text).map { it.value }.distinct()) {
            try {
                if (loadExtractor(embed, data, subtitleCallback, callback)) found = true
            } catch (_: Exception) {
            }
        }
        return found
    }
}
