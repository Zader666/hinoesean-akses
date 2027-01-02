package com.hinoesean.drivenime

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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * Drivenime (drivenime.com) — WordPress anime batch download site, sub Indo.
 * Verified from the VM 2027-01-02: cards are `.post.excerpt` (title in
 * `h2.title a`, poster `data-lazy-src`), detail pages group download links
 * in `.download-eps` blocks (`li > strong` quality + host anchors:
 * GoFile / Krakenfiles / MediaFire / Mirrored / PixelDrain).
 *
 * Honest playback warning: most batch links are .rar archives (PixelDrain
 * info API confirmed `application/x-rar-compressed` on the sampled title),
 * some GoFile folders are dead, and movie posts route through s.id
 * shorteners. Archives and shorteners are skipped (never bypassed), so
 * many titles will show "Tidak Ada Tautan"; only direct video files
 * (GoFile video files, PixelDrain video mime, extractor hosts) play.
 */
class DrivenimeProvider : MainAPI() {
    override var mainUrl = "https://drivenime.com"
    override var name = "Drivenime"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    override val mainPage = mainPageOf("home" to "Batch Terbaru")

    private val ua =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val shortenerHosts = listOf(
        "s.id", "mir.cr", "short.ink", "t2m.io", "sfl.gl", "sfe.ad", "pndk.to",
        "ouo.io", "linkvertise", "adf.ly", "bit.ly",
    )

    private val navSlugs = setOf(
        "genre", "page", "anime", "wp-admin", "wp-login.php", "feed", "comments",
        "request", "donasi", "about", "contact",
    )

    private suspend fun fetchText(url: String, timeoutSec: Long = 20L): String =
        app.get(
            url,
            headers = mapOf("User-Agent" to ua, "Referer" to "$mainUrl/"),
            timeout = timeoutSec,
        ).text

    private suspend fun fetch(url: String): Document =
        Jsoup.parse(fetchText(url), url)

    private fun resolveUrl(raw: String): String = when {
        raw.startsWith("http") -> raw
        raw.startsWith("//") -> "https:$raw"
        raw.startsWith("/") -> mainUrl + raw
        raw.isBlank() -> ""
        else -> "$mainUrl/$raw"
    }

    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("(?i)\\s*Subtitle Indonesia.*$"), "")
        .replace(Regex("(?i)\\s*Sub Indo.*$"), "")
        .replace(Regex("(?i)\\s*Batch.*$"), "")
        .replace(Regex("(?i)\\s*\\[END\\].*$"), "")
        .trim()

    private fun cardFrom(post: Element): SearchResponse? {
        val anchor: Element = post.select("h2.title a[href]").firstOrNull()
            ?: post.select("a#featured-thumbnail[href]").firstOrNull()
            ?: return null
        val href = resolveUrl(anchor.attr("href"))
        if (!href.startsWith(mainUrl)) return null
        val slug = href.removePrefix(mainUrl).trim('/')
        if (slug.isEmpty() || slug.contains('/') || slug in navSlugs) return null
        val title = cleanTitle(
            anchor.text().trim().ifBlank { anchor.attr("title") }
        )
        if (title.length < 2) return null
        val img: Element? = post.select(".featured-thumbnail img, img").firstOrNull()
        val poster = img?.let {
            listOf("data-lazy-src", "data-src", "src")
                .firstNotNullOfOrNull { attr ->
                    it.attr(attr).takeIf { v -> v.startsWith("http") }
                }
        }
        val isMovie = title.contains("Movie", true) || slug.contains("movie")
        return if (isMovie) {
            newMovieSearchResponse(title, href, TvType.AnimeMovie) { posterUrl = poster }
        } else {
            newAnimeSearchResponse(title, href, TvType.Anime) { posterUrl = poster }
        }
    }

    private fun cardsIn(root: Element): List<SearchResponse> {
        val seen = mutableSetOf<String>()
        return root.select(".post.excerpt").mapNotNull { cardFrom(it) }
            .filter { seen.add(it.url) }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) "$mainUrl/" else "$mainUrl/page/$page/"
        val doc = fetch(url)
        val cards = cardsIn(doc.body()).take(30)
        if (cards.isEmpty()) return newHomePageResponse(emptyList(), hasNext = false)
        return newHomePageResponse(
            listOf(HomePageList("Batch Terbaru", cards)),
            hasNext = true,
        )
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
            .ifBlank {
                doc.select("meta[property=og:title]").firstOrNull()
                    ?.attr("content").orEmpty()
            }
        if (rawTitle.isEmpty()) return null
        val title = cleanTitle(rawTitle)
        val poster: String? =
            doc.select("meta[property=og:image]").firstOrNull()?.attr("content")
                ?.takeIf { it.startsWith("http") }
        val plot: String? = doc.select(".post-single-content p, .entry-content p")
            .map { it.text().trim() }.filter { it.length > 40 }
            .take(4).joinToString("\n\n").takeIf { it.isNotBlank() }
        val tags: List<String> = doc.select("a[href*=/genre/]")
            .map { it.text().trim() }.filter { it.isNotEmpty() }.distinct().take(12)
        val year = Regex("\\((\\d{4})\\)").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("(?i)(?:released|rilis|tahun)[^0-9]*(\\d{4})")
                .find(doc.text())?.groupValues?.get(1)?.toIntOrNull()

        // Batch range from the download heading, e.g. "Episode 1-13 [END]".
        val heading = doc.select("h2.entry-title").joinToString(" ") { it.text() }
        val range = Regex("(?i)episode\\s*0*(\\d+)\\s*[-–]\\s*0*(\\d+)").find(heading)
        val single = Regex("(?i)episode\\s*0*(\\d+)").find(heading)
            ?.groupValues?.get(1)?.toIntOrNull()
        val isMovie = title.contains("Movie", true) ||
            (range == null && single == null)

        return if (isMovie) {
            newMovieLoadResponse(title, url, TvType.AnimeMovie, "$url|0") {
                posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        } else {
            val from = range?.groupValues?.get(1)?.toIntOrNull() ?: single ?: 1
            val to = range?.groupValues?.get(2)?.toIntOrNull() ?: single ?: from
            val episodes = (from..to).map { ep ->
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
            withTimeoutOrNull(20_000) { fetch(pageUrl) } ?: return false
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return false
        }
        data class Job(val href: String, val label: String, val quality: Int)
        val jobs = mutableListOf<Job>()
        val seenHref = mutableSetOf<String>()
        for (block in doc.select(".download-eps")) {
            val format = block.select("p b, p strong").firstOrNull()?.text()?.trim().orEmpty()
            for (row in block.select("li")) {
                val qualityText = row.select("strong").firstOrNull()?.text().orEmpty()
                val quality = getQualityFromName(qualityText)
                for (anchor in row.select("a[href]")) {
                    val href = resolveUrl(anchor.attr("href"))
                    if (!href.startsWith("http") || href.startsWith(mainUrl)) continue
                    if (shortenerHosts.any { href.contains(it, true) }) continue
                    // Batch archives cannot stream; skip .rar/.zip targets.
                    val lower = href.lowercase()
                    if (lower.contains(".rar") || lower.contains(".zip")) continue
                    if (!seenHref.add(href)) continue
                    val host = anchor.text().trim().ifBlank { "Link" }
                    val label = listOf(format, qualityText, host)
                        .filter { it.isNotBlank() }.joinToString(" ")
                    jobs.add(Job(href, label, quality))
                }
            }
        }
        if (jobs.isEmpty()) return false

        val seen = mutableSetOf<String>()
        val lock = Any()
        fun emit(link: ExtractorLink): Boolean = synchronized(lock) {
            if (seen.add(link.url)) {
                callback(link)
                true
            } else {
                false
            }
        }

        var found = false
        try {
            withTimeoutOrNull(50_000) {
                supervisorScope {
                    jobs.map { job ->
                        async {
                            try {
                                resolveHost(
                                    job.href, job.label, job.quality, episode,
                                    pageUrl, subtitleCallback,
                                ) { emit(it) }
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                false
                            }
                        }
                    }.awaitAll().any { it }
                }
            }?.let { found = it }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
        }
        return found || synchronized(lock) { seen.isNotEmpty() }
    }

    private suspend fun resolveHost(
        href: String,
        label: String,
        quality: Int,
        episode: Int,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        emit: (ExtractorLink) -> Boolean,
    ): Boolean {
        // PixelDrain: only emit when the file is actually a video — batch
        // posts point at .rar archives (verified via the info API).
        Regex("pixeldrain\\.com/(?:u|api/file)/([A-Za-z0-9]+)").find(href)?.let { match ->
            val id = match.groupValues[1]
            val info = try {
                withTimeoutOrNull(10_000) {
                    app.get(
                        "https://pixeldrain.com/api/file/$id/info",
                        headers = mapOf("User-Agent" to ua),
                        timeout = 10L,
                    ).text
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                null
            } ?: return false
            val json = try {
                JSONObject(info)
            } catch (e: Exception) {
                return false
            }
            val mime = json.optString("mime_type")
            val fileName = json.optString("name")
            val isVideo = mime.startsWith("video/") ||
                listOf(".mp4", ".mkv", ".webm").any { fileName.contains(it, true) }
            if (!isVideo) return false
            // A single batch file cannot serve a chosen episode.
            if (episode > 0 && !fileName.contains(episode.toString())) return false
            return emit(
                newExtractorLink(
                    source = name,
                    name = "$label PixelDrain",
                    url = "https://pixeldrain.com/api/file/$id?download",
                    type = ExtractorLinkType.VIDEO,
                ) {
                    this.quality = quality
                    headers = mapOf("User-Agent" to ua)
                }
            )
        }
        if (href.contains("gofile.io/d/")) {
            if (emitGoFile(href, label, episode, emit)) return true
            return false
        }
        val path = href.substringBefore("?").lowercase()
        if (listOf(".m3u8", ".mp4", ".mkv", ".webm").any { path.endsWith(it) }) {
            return emit(
                newExtractorLink(
                    source = name,
                    name = label,
                    url = href,
                    type = if (path.endsWith(".m3u8")) {
                        ExtractorLinkType.M3U8
                    } else {
                        ExtractorLinkType.VIDEO
                    },
                ) {
                    this.quality = quality
                    referer = pageUrl
                    headers = mapOf("User-Agent" to ua, "Referer" to pageUrl)
                }
            )
        }
        // Krakenfiles / MediaFire / Terabox / ... via built-in extractors.
        return try {
            withTimeoutOrNull(20_000) {
                loadExtractor(href, pageUrl, subtitleCallback) { emit(it) }
            } ?: false
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            false
        }
    }

    /**
     * GoFile public folder -> direct video file links via the guest flow
     * the web client uses (same as Alqanime, verified 2027-01-02).
     * Archive-only or dead folders yield nothing.
     */
    private suspend fun emitGoFile(
        href: String,
        label: String,
        episode: Int,
        emit: (ExtractorLink) -> Boolean,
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
            val chosen = episodeFiles.ifEmpty { if (episode > 0) emptyList() else files }
            if (chosen.isEmpty()) return false
            var any = false
            for ((fileName, link) in chosen) {
                val emitted = emit(
                    newExtractorLink(
                        source = name,
                        name = "$label GoFile",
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
                any = emitted || any
            }
            any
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
