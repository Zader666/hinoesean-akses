package com.hinoesean.lendrive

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
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * Lendrive (lendrive.web.id) — WordPress (Themesia) anime/donghua/movie
 * download site, Indonesian subtitles, x265/HEVC releases. No streaming
 * embed: episode/movie posts list download anchors in `.soraurlx` blocks
 * grouped by resolution (`<strong>`), and every download anchor goes
 * through the sfe.ad shortener. The shortener redirect is followed and a
 * link is only emitted when it lands on a known file host (or a direct
 * video file); anything else (e.g. an anti-bot challenge page) is dropped
 * cleanly — never bypassed. PixelDrain resolves to its direct file API and
 * GoFile folders are resolved in-provider (guest API, same flow as
 * Alqanime); the other hosts go through CloudStream's built-in extractors.
 *
 * Home/search cards are `article.bs > .bsx > a` with the title in `.tt`
 * (or the anchor `title`), type in `.typez` and the poster as the card
 * image. Cards may link to `/anime/<slug>/` or to a root post slug.
 */
class LendriveProvider : MainAPI() {
    override var mainUrl = "https://lendrive.web.id"
    override var name = "Lendrive"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.TvSeries, TvType.Movie)

    override val mainPage = mainPageOf("home" to "Beranda")

    private val ua =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val navSlugs = setOf(
        "genres", "season", "ongoing", "bookmark", "bd-hevc-1080p",
        "pengaturan-mx-player-pro", "random", "az-lists", "kesini",
    )

    /** File hosts a resolved download link is allowed to land on. */
    private val fileHosts = listOf(
        "pixeldrain", "gofile", "mediafire", "acefile",
        "drive.google", "mega", "krakenfiles", "buzzheavier",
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
        .replace(Regex("(?i)\\(\\s*dual\\s*subs?\\s*\\)"), " ")
        .replace(Regex("(?i)\\bsubtitle\\s+indonesia\\b"), " ")
        .replace(Regex("(?i)\\bsub\\s*indo\\b"), " ")
        .replace(Regex("(?i)\\bx265\\s*/\\s*hevc\\b"), " ")
        .replace(Regex("(?i)\\b(?:x265|hevc)\\b"), " ")
        .replace(Regex("(?i)\\s*[-–—:]?\\s*ep(?:isode)?\\.?\\s*\\d+.*$"), "")
        .replace(Regex("\\s+"), " ")
        .trim()
        .trim('-', '–', '—', ':', '|')
        .trim()

    private fun imageUrl(img: Element?): String? {
        if (img == null) return null
        for (attr in listOf("src", "data-src", "data-lazy-src")) {
            val value = img.attr(attr).trim()
            if (value.startsWith("http")) return value
            if (value.startsWith("//")) return "https:$value"
        }
        val srcset = img.attr("srcset").trim()
        if (srcset.isNotBlank()) {
            val first = srcset.split(',').firstOrNull()?.trim()
                ?.substringBefore(' ')?.trim().orEmpty()
            if (first.startsWith("http")) return first
            if (first.startsWith("//")) return "https:$first"
        }
        return null
    }

    private fun cardFrom(article: Element): SearchResponse? {
        val anchor: Element = article.select(".bsx a[href]").firstOrNull()
            ?: article.select("a[href]").firstOrNull() ?: return null
        val href = resolveUrl(anchor.attr("href"))
        if (!href.startsWith(mainUrl)) return null
        // Cards link to /anime/<slug>/ or to a root post; anything else
        // (navigation, genre/season archives, ...) is not a title.
        val segments = href.removePrefix(mainUrl)
            .substringBefore('?').substringBefore('#')
            .trim('/').split('/').filter { it.isNotEmpty() }
        val slug = when {
            segments.size == 1 -> segments[0]
            segments.size == 2 && segments[0].equals("anime", true) -> segments[1]
            else -> return null
        }
        if (slug.isEmpty() || slug.lowercase() in navSlugs) return null
        val title = cleanTitle(
            anchor.select(".tt").firstOrNull()?.text()?.trim().orEmpty()
                .ifBlank { anchor.attr("title") }
        )
        if (title.length < 2) return null
        val poster = imageUrl(anchor.select("img").firstOrNull())
        val type = anchor.select(".typez").firstOrNull()?.text()?.trim().orEmpty()
        val isMovie = type.contains("Movie", true)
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
            "Popular Today",
            "Latest Release",
            "List Batch/Complete x265/HEVC",
            "List BD/Bluray x265/HEVC",
            "List Movie x265/HEVC",
            "List Donghua x265/HEVC",
        )
        // Walk headings and cards in document order; cards belong to the
        // most recent known section heading. Card titles are also <h2>
        // inside article.bs — those must not reset the current section
        // (that bug left exactly one card per section on the phone).
        val bySection = linkedMapOf<String, MutableList<SearchResponse>>()
        var current: String? = null
        for (element in doc.select("h2, h3, article.bs")) {
            if (element.tagName() != "article") {
                if (element.parents().any { it.hasClass("bs") }) continue
                val text = element.text().trim()
                val matched = sectionNames.firstOrNull {
                    text.equals(it, true) || text.contains(it, true)
                }
                if (matched != null) current = matched
                continue
            }
            val section = current ?: continue
            val card = cardFrom(element) ?: continue
            val list = bySection.getOrPut(section) { mutableListOf() }
            if (list.none { it.url == card.url }) list.add(card)
        }
        // Top up thin sections from their category/list pages.
        val supplements = mapOf(
            "List Batch/Complete x265/HEVC" to "$mainUrl/complete/",
            "List Movie x265/HEVC" to "$mainUrl/movie/",
            "List Donghua x265/HEVC" to "$mainUrl/donghua/",
            "Latest Release" to "$mainUrl/anime/?status=&type=&order=update",
        )
        for ((section, url) in supplements) {
            val list = bySection.getOrPut(section) { mutableListOf() }
            if (list.size >= 12) continue
            runCatching {
                withTimeoutOrNull(20_000) {
                    for (card in cardsIn(fetch(url).body())) {
                        if (list.size >= 30) break
                        if (list.none { it.url == card.url }) list.add(card)
                    }
                }
            }
        }
        var lists = sectionNames.mapNotNull { name ->
            val cards = bySection[name].orEmpty().take(30)
            if (cards.isEmpty()) null else HomePageList(name, cards)
        }
        if (lists.isEmpty()) {
            // Heading markup changed: still show the home cards.
            val cards = cardsIn(doc.body()).take(30)
            if (cards.isNotEmpty()) lists = listOf(HomePageList("Latest Release", cards))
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
        val title = cleanTitle(rawTitle).ifBlank { rawTitle }
        val poster: String? = imageUrl(doc.select(".thumb img").firstOrNull())
            ?: imageUrl(doc.select(".thumbnail img").firstOrNull())
            ?: doc.select("meta[property=og:image]").firstOrNull()?.attr("content")
                ?.takeIf { it.startsWith("http") }
        val plot: String? = listOf(".sinopc p", ".entry-content p")
            .firstNotNullOfOrNull { selector ->
                doc.select(selector)
                    .map { it.text().trim() }.filter { it.isNotEmpty() }
                    .joinToString("\n\n").takeIf { it.isNotBlank() }
            }
        val tags: List<String> = doc.select(".genxed a").map { it.text().trim() }
            .filter { it.isNotEmpty() }.distinct()
        val year = Regex("\\b(?:19|20)\\d{2}\\b").find(
            doc.select(".spe").text()
        )?.value?.toIntOrNull()

        // Episode posts are listed in .eplister; each episode's data is
        // its own post URL (loadLinks fetches that post for the anchors).
        val episodeEntries = doc.select(".eplister li a[href]").mapNotNull { anchor ->
            val href = resolveUrl(anchor.attr("href"))
            if (!href.startsWith("http")) return@mapNotNull null
            val number = Regex("\\d+").find(
                anchor.select(".epl-num").firstOrNull()?.text().orEmpty()
            )?.value?.toIntOrNull()
                ?: Regex("(?i)episode[-_ ]?(\\d+)").find(href)
                    ?.groupValues?.get(1)?.toIntOrNull()
            href to number
        }.distinctBy { it.first }

        return if (episodeEntries.isEmpty()) {
            newMovieLoadResponse(title, url, TvType.Movie, "$url|0") {
                posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        } else {
            val ordered = if (episodeEntries.all { it.second != null }) {
                episodeEntries.sortedBy { it.second }
            } else {
                episodeEntries
            }
            val episodes = ordered.map { (href, number) ->
                newEpisode("$href|0") {
                    episode = number
                    name = if (number != null) "Episode $number" else "Episode"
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
        var found = false
        try {
            withTimeoutOrNull(90_000L) {
                val pageUrl = data.substringBefore("|")
                // Episode data is always "<href>|0"; recover the episode
                // number from the post slug so a GoFile folder shared by
                // several episodes can be filtered to this one.
                val episode = Regex("(?i)episode[-_ ]?(\\d+)").find(pageUrl)
                    ?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val doc = fetch(pageUrl)

                // Download anchors grouped by resolution in .soraurlx
                // blocks (quality in <strong>); fall back to any external
                // anchor in the post body when there are none.
                val anchors = mutableListOf<Triple<String, String, Int>>()
                for (block in doc.select(".soraurlx")) {
                    val quality = getQualityFromName(
                        block.select("strong").firstOrNull()?.text().orEmpty()
                    )
                    for (anchor in block.select("a[href]")) {
                        val href = resolveUrl(anchor.attr("href"))
                        if (!href.startsWith("http")) continue
                        val label = anchor.text().trim().ifBlank { "Link" }
                        anchors.add(Triple(href, label, quality))
                    }
                }
                if (anchors.isEmpty()) {
                    for (anchor in doc.select(".entry-content a[href]")) {
                        val href = resolveUrl(anchor.attr("href"))
                        if (!href.startsWith("http") || href.startsWith(mainUrl)) continue
                        val label = anchor.text().trim().ifBlank { "Link" }
                        anchors.add(Triple(href, label, getQualityFromName(label)))
                    }
                }

                val seen = mutableSetOf<String>()
                for ((href, label, quality) in anchors) {
                    if (!seen.add(href)) continue
                    found = try {
                        emitDownloadLink(
                            href, label, quality, episode, seen,
                            subtitleCallback, callback,
                        )
                    } catch (e: Exception) {
                        if (e is java.util.concurrent.CancellationException) throw e
                        false
                    } || found
                }
            }
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            // Any failure above just means no links; links already emitted
            // through the callback stay emitted.
        }
        return found
    }

    /**
     * Follow the sfe.ad shortener (if that is what the anchor is) and emit
     * only when the redirect lands on a known file host or a direct video
     * file. Landing anywhere else — an anti-bot challenge, a safelink
     * interstitial, the shortener itself — returns false cleanly.
     */
    private suspend fun emitDownloadLink(
        href: String,
        label: String,
        quality: Int,
        episode: Int,
        seen: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        var target = href
        if (hostOf(href).contains("sfe.ad")) {
            val res = app.get(
                href,
                headers = mapOf("User-Agent" to ua, "Referer" to "$mainUrl/"),
                timeout = 15L,
            )
            target = res.url.takeIf { it.isNotBlank() } ?: return false
        }
        if (!seen.add("target:$target")) return false
        val host = hostOf(target)
        val isDirectFile = Regex("(?i)\\.(?:mp4|mkv|m3u8)(?:[?#].*)?$")
            .containsMatchIn(target)
        val isFileHost = fileHosts.any { host.contains(it) }
        if (!isFileHost && !isDirectFile) return false
        return emitHostLink(target, label, quality, episode, subtitleCallback, callback)
    }

    private fun hostOf(url: String): String = try {
        URI(url).host?.lowercase().orEmpty()
    } catch (e: Exception) {
        url.lowercase()
    }

    private suspend fun emitHostLink(
        href: String,
        label: String,
        quality: Int,
        episode: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        // GoFile: resolve it here (guest API below); CloudStream's GoFile
        // extractor no longer produces links for these folders.
        if (href.contains("gofile.io/d/")) {
            if (emitGoFile(href, episode, callback)) return true
            // Fall through to the built-in extractor as a last resort.
        }
        // PixelDrain: direct file API.
        Regex("pixeldrain\\.com/(?:u|api/file)/([A-Za-z0-9]+)").find(href)?.let { match ->
            val id = match.groupValues[1]
            callback(
                newExtractorLink(
                    source = "Lendrive",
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
        val host = hostOf(href)
        val isFileHostPage = fileHosts.any { host.contains(it) }
        if (!isFileHostPage &&
            Regex("(?i)\\.(?:mp4|mkv|m3u8)(?:[?#].*)?$").containsMatchIn(href)
        ) {
            callback(
                newExtractorLink(
                    source = "Lendrive",
                    name = "Lendrive $label",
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
        // Everything else (MediaFire, AceFile, GoFile, Drive, Mega,
        // KrakenFiles, BuzzHeavier, ...) goes through CloudStream's
        // built-in extractors.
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
     * Same resolver as Alqanime (verified there from the VM 2027-01-02).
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
                val padded = episode.toString().padStart(2, '0')
                files.filter { (fileName, _) ->
                    Regex("""(?i)(?:^|[_\-\s.])(?:ep?|episode)?0*$episode(?:[_\-\s.]|$)""")
                        .containsMatchIn(fileName) ||
                        fileName.contains("_${padded}_") ||
                        fileName.contains("_$padded.")
                }
            } else {
                emptyList()
            }
            val chosen = episodeFiles.ifEmpty { files }
            for ((fileName, link) in chosen) {
                callback(
                    newExtractorLink(
                        source = "Lendrive",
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
