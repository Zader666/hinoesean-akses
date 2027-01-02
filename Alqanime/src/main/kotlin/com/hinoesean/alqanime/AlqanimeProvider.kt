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
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * Alqanime (alqanime.net) — WordPress anime batch site, Indonesian subtitles.
 * No streaming embed: each title page lists per-episode download links
 * (AceFile / MediaFire / PixelDrain / GoFile) grouped by resolution in
 * `.soraddl` blocks. PixelDrain links resolve to a direct file URL and
 * GoFile folders are resolved in-provider (guest API); the other hosts go
 * through CloudStream's built-in extractors.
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
        // Section headings live in `.releases`; "Lagi Hangat Saat ini" is an
        // h2 while the others are h3 (verified 2027-01-02), and card titles
        // are h2 too, so the heading selector must stay scoped to .releases.
        for (element in doc.select(".releases h2, .releases h3, article.bs")) {
            if (element.tagName() == "h2" || element.tagName() == "h3") {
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

    /**
     * Episode blocks: `.soraddl` with an `Episode NN` heading. BD batch
     * titles instead have `Batch` (zip archives) plus a `Per Episode`
     * container whose per-quality host folders/lists hold every episode
     * file (e.g. Sousou no Frieren BD: "Per Episode 01 - 16" PixelDrain
     * lists; Frieren 2nd Season: "Per Episode" GoFile folders, verified
     * 2027-01-02). The heading match is anchored so "Per Episode 01 - 16"
     * is not misread as episode 1.
     * Returns (episode number or null, is per-episode container, block).
     */
    private fun episodeBlocks(doc: Document): List<Triple<Int?, Boolean, Element>> =
        doc.select(".soraddl").map { block ->
            val heading = block.select(".sorattl h3, h3").firstOrNull()?.text()?.trim().orEmpty()
            val ep = Regex("(?i)^episode\\s*0*(\\d+)").find(heading)
                ?.groupValues?.get(1)?.toIntOrNull()
            Triple(ep, heading.contains("Per Episode", true), block)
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

        val blocks = episodeBlocks(doc)
        var episodeNumbers = blocks.mapNotNull { it.first }.distinct().sorted()
        val isMovieType =
            Regex("Tipe:\\s*Movie", RegexOption.IGNORE_CASE).containsMatchIn(doc.text())
        // BD batch series: no per-episode blocks, but a Per Episode
        // container plus an episode count in `.spe` ("Episode: 28").
        if (episodeNumbers.isEmpty() && !isMovieType && blocks.any { it.second }) {
            val count = Regex("(?i)Episode:\\s*(\\d+)").find(doc.select(".spe").text())
                ?.groupValues?.get(1)?.toIntOrNull() ?: 0
            if (count > 1) episodeNumbers = (1..count).toList()
        }
        val isMovie = episodeNumbers.isEmpty() || isMovieType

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
        val doc = try {
            fetch(pageUrl)
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            return false
        }
        var found = false
        val seen = mutableSetOf<String>()

        for ((blockEpisode, isPerEpisode, block) in episodeBlocks(doc)) {
            // Series: only the chosen episode, plus Per Episode containers
            // (their host folders/lists are filtered by episode filename);
            // Batch blocks are zip archives and skipped. Movie: every block.
            if (episode != 0 && blockEpisode != episode && !isPerEpisode) continue
            for (row in block.select("table tr")) {
                val quality = getQualityFromName(
                    row.select(".res").firstOrNull()?.text().orEmpty()
                )
                for (anchor in row.select(".slink a[href]")) {
                    val href = resolveUrl(anchor.attr("href"))
                    if (!href.startsWith("http") || href.startsWith(mainUrl)) continue
                    if (!seen.add(href)) continue
                    val label = anchor.text().trim().ifBlank { "Link" }
                    found = try {
                        emitHostLink(
                            href, label, quality, episode, subtitleCallback, callback,
                        )
                    } catch (e: Exception) {
                        if (e is java.util.concurrent.CancellationException) throw e
                        false
                    } || found
                }
            }
        }
        return found
    }

    private suspend fun emitHostLink(
        href: String,
        label: String,
        quality: Int,
        episode: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        // GoFile: resolve it here. Some titles (e.g. Monogatari Wazamonogatari,
        // verified 2027-01-02) list only AceFile (404) + one GoFile folder
        // shared by every episode/resolution, and CloudStream's GoFile
        // extractor no longer produces links for it, so those titles showed
        // "Tidak Ada Tautan" while PixelDrain/MediaFire titles played.
        if (href.contains("gofile.io/d/")) {
            if (emitGoFile(href, episode, callback)) return true
            // Fall through to the built-in extractor as a last resort.
        }
        // PixelDrain list (Per Episode containers): resolve in-provider,
        // keeping only the chosen episode's file.
        Regex("pixeldrain\\.com/l/([A-Za-z0-9]+)").find(href)?.let { match ->
            if (emitPixelDrainList(match.groupValues[1], quality, episode, callback)) {
                return true
            }
        }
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
        // Direct video files. File-host pages whose URL merely contains the
        // file name (MediaFire ".../file.mp4/file") are not direct files;
        // they belong to the extractors below.
        val isFileHostPage = listOf(
            "mediafire.com", "acefile.co", "gofile.io", "pixeldrain.com",
        ).any { href.contains(it, true) }
        if (!isFileHostPage &&
            (href.contains(".mp4", true) || href.contains(".mkv", true) ||
                href.contains(".m3u8", true))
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
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            false
        }
    }

    /**
     * GoFile public folder -> direct file links, via the same guest flow the
     * GoFile web client uses: POST /accounts for a guest token, then
     * GET /contents/{code} with a dynamic X-Website-Token
     * (sha256 of "UA::en-US::token::4-hour-window::salt"; the old static
     * token is rejected as error-notPremium). Direct links only serve the
     * file with the accountToken cookie, so it rides in the link headers.
     * Verified from the VM 2027-01-02 against the Wazamonogatari folder
     * (8 files: episodes 01-02 x 360/480/720/1080p, range request 206).
     */
    private suspend fun emitGoFile(
        href: String,
        episode: Int,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val code = Regex("""gofile\.io/d/([A-Za-z0-9]+)""").find(href)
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
                timeout = 15L,
            ).text
            val data = JSONObject(text).optJSONObject("data") ?: return false
            val children = data.optJSONObject("children") ?: return false
            val files = children.keys().asSequence()
                .mapNotNull { children.optJSONObject(it) }
                .filter { it.optString("type") == "file" }
                .map { it.optString("name") to it.optString("link") }
                .filter { (fileName, link) ->
                    link.startsWith("http") &&
                        listOf(".mp4", ".mkv", ".webm", ".m3u8")
                            .any { fileName.contains(it, true) }
                }
                .toList()
            if (files.isEmpty()) return false
            // A folder shared by several episodes names files per episode
            // ("..._01_720p.mp4"); keep only the chosen episode when such
            // names exist, otherwise the folder is per-episode already.
            val episodeFiles = if (episode > 0) {
                files.filter { (fileName, _) -> isEpisodeFile(fileName, episode) }
            } else {
                emptyList()
            }
            val chosen = episodeFiles.ifEmpty { files }
            for ((fileName, link) in chosen) {
                callback(
                    newExtractorLink(
                        source = "Alqanime",
                        name = "GoFile",
                        url = link,
                        type = if (fileName.contains(".m3u8", true)) {
                            ExtractorLinkType.M3U8
                        } else {
                            ExtractorLinkType.VIDEO
                        },
                    ) {
                        this.quality = getQualityFromName(fileName)
                        headers = mapOf(
                            "User-Agent" to ua,
                            "Cookie" to "accountToken=$token",
                        )
                    }
                )
            }
            true
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            false
        }
    }

    /** True when a host file name carries the given episode number. */
    private fun isEpisodeFile(fileName: String, episode: Int): Boolean {
        val padded = episode.toString().padStart(2, '0')
        return Regex("""(?i)(?:^|[_\-\s.])(?:ep?|episode)?0*$episode(?:[_\-\s.]|$)""")
            .containsMatchIn(fileName) ||
            fileName.contains("_${padded}_") ||
            fileName.contains("_$padded.")
    }

    /**
     * PixelDrain list -> direct file links via GET /api/list/{id}
     * (verified 2027-01-02 on Frieren BD 720p list snxPrGST: 16 mp4
     * files named "..._BD_01_720p.mp4", range request 206).
     */
    private suspend fun emitPixelDrainList(
        listId: String,
        quality: Int,
        episode: Int,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        return try {
            val text = app.get(
                "https://pixeldrain.com/api/list/$listId",
                headers = mapOf("User-Agent" to ua),
                timeout = 15L,
            ).text
            val filesArray = JSONObject(text).optJSONArray("files") ?: return false
            var emitted = false
            for (i in 0 until filesArray.length()) {
                val file = filesArray.optJSONObject(i) ?: continue
                val fileName = file.optString("name")
                val fileId = file.optString("id")
                if (fileId.isBlank() ||
                    listOf(".mp4", ".mkv", ".webm")
                        .none { fileName.contains(it, true) }
                ) {
                    continue
                }
                if (episode > 0 && !isEpisodeFile(fileName, episode)) continue
                callback(
                    newExtractorLink(
                        source = "Alqanime",
                        name = "PixelDrain",
                        url = "https://pixeldrain.com/api/file/$fileId?download",
                        type = ExtractorLinkType.VIDEO,
                    ) {
                        this.quality = getQualityFromName(fileName).takeIf { it > 0 }
                            ?: quality
                        headers = mapOf("User-Agent" to ua)
                    }
                )
                emitted = true
            }
            emitted
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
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
            timeout = 15L,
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
