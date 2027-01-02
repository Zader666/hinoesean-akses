package com.hinoesean.anisail

import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CancellationException

/**
 * Anisail (anisail.com) — anime/donghua streaming, Indonesian subtitles.
 * No adult filter (user decision).
 *
 * The site sits behind a Cloudflare managed challenge for this VM's IP
 * (curl and Camoucat both stop at "Just a moment...", not bypassed), so the
 * page structure follows the active public AnimeSail provider for this same
 * domain (HatsuneMikuUwU/AnimeX), rewritten here:
 *  - listing pages /rilisan-anime-terbaru/, /rilisan-donghua-terbaru/ and
 *    /movie-terbaru/ with `article` cards (`.tt > h2` title, `div.limit img`
 *    poster); episode URLs are normalised to the series page /anime/<slug>
 *  - search `?s=` with `div.listupd article` cards
 *  - detail /anime/<slug>: h1.entry-title, info table (Tipe/Dirilis/Status/
 *    Genre/Durasi), episode list `ul.daftar > li`
 *  - episode page: mirror servers in `.mobius > .mirror > option[data-em]`
 *    (base64 iframe HTML). Internal players under /utils/player/ expose a
 *    direct source; other embeds go through CloudStream's extractors.
 *    PixelDrain resolves direct and GoFile folders use the guest-API
 *    resolver (same pattern as Alqanime) when they appear.
 */
class AnisailProvider : MainAPI() {
    override var mainUrl = "https://anisail.com"
    override var name = "Anisail"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    override val mainPage = mainPageOf(
        "$mainUrl/rilisan-anime-terbaru/page/" to "Ongoing Anime",
        "$mainUrl/rilisan-donghua-terbaru/page/" to "Ongoing Donghua",
        "$mainUrl/movie-terbaru/page/" to "Movie",
    )

    private val ua =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private suspend fun fetch(url: String, referer: String? = null): Document {
        val res = app.get(
            url,
            headers = mapOf(
                "User-Agent" to ua,
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            ),
            cookies = mapOf(
                "_as_ipin_ct" to "ID",
                "_as_ipin_tz" to "Asia/Jakarta",
                "_as_ipin_lc" to "id-ID",
            ),
            referer = referer ?: "$mainUrl/",
            timeout = 20L,
        )
        return Jsoup.parse(res.text, url)
    }

    private fun resolveUrl(raw: String): String = when {
        raw.startsWith("http") -> raw
        raw.startsWith("//") -> "https:$raw"
        raw.startsWith("/") -> mainUrl + raw
        raw.isBlank() -> ""
        else -> "$mainUrl/$raw"
    }

    /** Episode/movie release URL -> the series page /anime/<slug>. */
    private fun seriesUrl(uri: String): String {
        if (uri.contains("/anime/")) return uri
        var slug = uri.substringAfter("$mainUrl/").trim('/')
        slug = when {
            slug.contains("-episode-") -> slug.substringBefore("-episode")
            Regex("-movie-\\d+$", RegexOption.IGNORE_CASE).containsMatchIn(slug) ->
                slug.replace(Regex("-movie-\\d+$", RegexOption.IGNORE_CASE), "-movie")
            else -> slug
        }
        return if (slug.isEmpty() || slug.contains('/')) uri else "$mainUrl/anime/$slug"
    }

    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("(?i)\\s*Episode\\s*\\d+.*$"), "")
        .replace(Regex("(?i)\\s*Subtitle Indonesia.*$"), "")
        .replace(Regex("(?i)\\s*Sub Indo.*$"), "")
        .trim().trim('-').trim()

    private fun cardFrom(article: Element): SearchResponse? {
        val anchor = article.select("a[href]").firstOrNull() ?: return null
        val href = seriesUrl(resolveUrl(anchor.attr("href")))
        if (!href.startsWith(mainUrl)) return null
        val rawTitle = article.select(".tt > h2").firstOrNull()?.text()?.trim().orEmpty()
            .ifBlank { anchor.attr("title") }
        val title = cleanTitle(rawTitle)
        if (title.length < 2) return null
        val img = article.select("div.limit img, img").firstOrNull()
        val poster = img?.let {
            listOf("src", "data-src", "data-lazy-src")
                .firstNotNullOfOrNull { attr -> it.attr(attr).takeIf { v -> v.startsWith("http") } }
        }
        val typeText = article.select(".tt > span").firstOrNull()?.text().orEmpty()
        val type = if (typeText.contains("Movie", true) || rawTitle.contains(" Movie", true)) {
            TvType.AnimeMovie
        } else {
            TvType.Anime
        }
        val epNum = Regex("(?i)Episode\\s?(\\d+)").find(rawTitle)
            ?.groupValues?.get(1)?.toIntOrNull()
        return newAnimeSearchResponse(title, href, type) {
            posterUrl = poster
            addSub(epNum)
        }
    }

    private fun cardsIn(root: Element): List<SearchResponse> {
        val seen = mutableSetOf<String>()
        return root.select("article").mapNotNull { cardFrom(it) }
            .filter { seen.add(it.url) }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = fetch(request.data + page)
        val cards = cardsIn(doc.body())
        return newHomePageResponse(
            listOf(HomePageList(request.name, cards)),
            hasNext = cards.isNotEmpty(),
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val doc = fetch("$mainUrl/?s=${URLEncoder.encode(q, "UTF-8")}")
        val root: Element = doc.select("div.listupd").firstOrNull() ?: doc.body()
        return cardsIn(root)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    private fun infoCell(doc: Document, label: String): String =
        doc.select("tbody th:contains($label)").firstOrNull()
            ?.nextElementSibling()?.text()?.trim().orEmpty()

    override suspend fun load(url: String): LoadResponse? {
        val doc = fetch(url)
        val rawTitle = doc.select("h1.entry-title").firstOrNull()?.text()?.trim().orEmpty()
            .ifBlank {
                doc.select("meta[property=og:title]").firstOrNull()
                    ?.attr("content").orEmpty()
            }
        val title = cleanTitle(rawTitle)
        if (title.isEmpty()) return null
        val poster = doc.select("div.entry-content > img").firstOrNull()
            ?.attr("src")?.takeIf { it.startsWith("http") }
            ?: doc.select("meta[property=og:image]").firstOrNull()?.attr("content")
        val typeText = infoCell(doc, "Tipe")
        val type = when {
            typeText.contains("OVA", true) || typeText.contains("Special", true) -> TvType.OVA
            typeText.contains("Movie", true) -> TvType.AnimeMovie
            else -> TvType.Anime
        }
        val year = infoCell(doc, "Dirilis").toIntOrNull()
        val status = when (infoCell(doc, "Status")) {
            "Ongoing" -> ShowStatus.Ongoing
            else -> ShowStatus.Completed
        }
        val plot = doc.select("div.entry-content > p")
            .map { it.text().trim() }.filter { it.isNotEmpty() }
            .joinToString("\n\n").takeIf { it.isNotBlank() }
        val tags = doc.select("tbody th:contains(Genre)").firstOrNull()
            ?.nextElementSibling()?.select("a")?.map { it.text().trim() }
            ?.filter { it.isNotEmpty() }?.distinct().orEmpty()

        val episodes = doc.select("ul.daftar > li").mapNotNull { li ->
            val anchor = li.select("a[href]").firstOrNull() ?: return@mapNotNull null
            val link = resolveUrl(anchor.attr("href"))
            if (!link.startsWith("http")) return@mapNotNull null
            val epName = anchor.text().trim()
            val epNum = Regex("(?i)Episode\\s?(\\d+)").find(epName)
                ?.groupValues?.get(1)?.toIntOrNull()
                ?: if (type == TvType.AnimeMovie) 1 else null
            newEpisode(link) {
                name = epName.ifBlank { "Episode ${epNum ?: ""}".trim() }
                episode = epNum
            }
        }.reversed()

        return newAnimeLoadResponse(title, url, type) {
            posterUrl = poster
            this.plot = plot
            this.year = year
            this.tags = tags
            showStatus = status
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val doc = try {
            fetch(data)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return false
        }
        var found = false
        val seen = mutableSetOf<String>()
        val deadline = System.currentTimeMillis() + 60_000

        // Mirror servers: base64 iframe HTML in option[data-em].
        for (option in doc.select(".mobius > .mirror > option")) {
            if (System.currentTimeMillis() > deadline) break
            val encoded = option.attr("data-em").trim()
            if (encoded.isEmpty()) continue
            val label = option.text().trim()
            val quality = getQualityFromName(label)
            val server = label.split(" ").firstOrNull()
                ?.replaceFirstChar { it.uppercase() } ?: name
            val iframe = try {
                val html = String(Base64.getDecoder().decode(encoded), Charsets.UTF_8)
                    .replace("v1.animesail.xyz", mainUrl.substringAfter("://"))
                resolveUrl(Jsoup.parse(html).select("iframe").firstOrNull()?.attr("src").orEmpty())
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                ""
            }
            if (iframe.isBlank() || iframe.contains("statistic")) continue
            if (!seen.add(iframe)) continue
            found = try {
                emitEmbed(iframe, data, server, quality, subtitleCallback, callback)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                false
            } || found
        }

        // Plain iframes / download anchors as fallback.
        if (!found) {
            for (element in doc.select("iframe[src], a[href]")) {
                if (System.currentTimeMillis() > deadline) break
                val href = resolveUrl(
                    element.attr(if (element.tagName() == "iframe") "src" else "href")
                )
                if (!href.startsWith("http") || href.startsWith(mainUrl)) continue
                if (!seen.add(href)) continue
                found = try {
                    emitEmbed(href, data, name, Qualities.Unknown.value, subtitleCallback, callback)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    false
                } || found
            }
        }
        return found
    }

    private suspend fun emitEmbed(
        iframe: String,
        pageUrl: String,
        server: String,
        quality: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val playerPath = "$mainUrl/utils/player/"
        return when {
            iframe.contains("gofile.io/d/") -> emitGoFile(iframe, callback) ||
                loadExtractorSafe(iframe, pageUrl, subtitleCallback, callback)

            Regex("pixeldrain\\.com/(?:u|api/file)/([A-Za-z0-9]+)").containsMatchIn(iframe) -> {
                val id = Regex("pixeldrain\\.com/(?:u|api/file)/([A-Za-z0-9]+)")
                    .find(iframe)!!.groupValues[1]
                callback(
                    newExtractorLink(
                        source = name,
                        name = "$server PixelDrain",
                        url = "https://pixeldrain.com/api/file/$id?download",
                        type = ExtractorLinkType.VIDEO,
                    ) {
                        this.quality = quality
                        headers = mapOf("User-Agent" to ua)
                    }
                )
                true
            }

            iframe.endsWith(".mp4", true) || iframe.endsWith(".mkv", true) ||
                iframe.endsWith(".m3u8", true) -> {
                callback(
                    newExtractorLink(
                        source = name,
                        name = server,
                        url = iframe,
                        type = if (iframe.endsWith(".m3u8", true)) {
                            ExtractorLinkType.M3U8
                        } else {
                            ExtractorLinkType.VIDEO
                        },
                    ) {
                        referer = mainUrl
                        this.quality = quality
                        headers = mapOf("User-Agent" to ua)
                    }
                )
                true
            }

            iframe.contains("${playerPath}popup") -> {
                val encodedUrl = iframe.substringAfter("url=").substringBefore("&")
                if (encodedUrl.isBlank()) false else {
                    val realUrl = URLDecoder.decode(encodedUrl, "UTF-8")
                    emitEmbed(realUrl, pageUrl, server, quality, subtitleCallback, callback)
                }
            }

            iframe.contains("${playerPath}framezilla") || iframe.contains("uservideo.xyz") -> {
                val bsrc = Regex("bsrc=(.*?)(&|$)").find(iframe)?.groupValues?.get(1)
                var inner = ""
                if (!bsrc.isNullOrBlank()) {
                    inner = try {
                        String(Base64.getDecoder().decode(bsrc), Charsets.UTF_8)
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        ""
                    }
                }
                if (inner.isBlank()) {
                    inner = try {
                        fetch(iframe, referer = pageUrl)
                            .select("iframe").firstOrNull()?.attr("src").orEmpty()
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        ""
                    }
                }
                val innerUrl = resolveUrl(inner)
                when {
                    innerUrl.isBlank() -> false
                    innerUrl.contains(playerPath) || innerUrl.contains("player-kodir") ->
                        extractInternalPlayer(innerUrl, pageUrl, server, quality, callback)
                    else -> emitEmbed(innerUrl, pageUrl, server, quality, subtitleCallback, callback)
                }
            }

            iframe.contains("player-kodir") || iframe.contains(playerPath) ->
                extractInternalPlayer(iframe, pageUrl, server, quality, callback)

            else -> loadExtractorSafe(iframe, pageUrl, subtitleCallback, callback)
        }
    }

    /** Internal /utils/player/ pages expose a direct <source>/<video> URL. */
    private suspend fun extractInternalPlayer(
        url: String,
        referer: String,
        server: String,
        quality: Int,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val text = try {
            app.get(
                url,
                headers = mapOf("User-Agent" to ua),
                referer = referer,
                timeout = 15L,
            ).text
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return false
        }
        val template = text.substringAfter("= `", "").substringBefore("`;", "")
        val link = listOf(template, text).firstNotNullOfOrNull { html ->
            if (html.isBlank()) null else {
                val parsed = Jsoup.parse(html)
                parsed.select("source").lastOrNull()?.attr("src")?.takeIf { it.isNotBlank() }
                    ?: parsed.select("video").firstOrNull()?.attr("src")?.takeIf { it.isNotBlank() }
            }
        } ?: Regex("(?:file|src):\\s*[\"']([^\"']+\\.(?:mp4|mkv|m3u8)[^\"']*)[\"']")
            .find(text)?.groupValues?.get(1)
            ?: return false
        val streamUrl = resolveUrl(link)
        if (!streamUrl.startsWith("http")) return false
        callback(
            newExtractorLink(
                source = name,
                name = server,
                url = streamUrl,
                type = if (streamUrl.contains(".m3u8", true)) {
                    ExtractorLinkType.M3U8
                } else {
                    ExtractorLinkType.VIDEO
                },
            ) {
                this.referer = url
                this.quality = quality
                headers = mapOf("User-Agent" to ua)
            }
        )
        return true
    }

    private suspend fun loadExtractorSafe(
        url: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = try {
        loadExtractor(url, referer, subtitleCallback, callback)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        false
    }

    /**
     * GoFile public folder -> direct file links via the guest flow the
     * GoFile web client uses (same pattern as Alqanime, verified there
     * 2027-01-02). Direct links need the accountToken cookie header.
     */
    private suspend fun emitGoFile(
        href: String,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val code = Regex("gofile\\.io/d/([A-Za-z0-9]+)").find(href)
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
            val children = JSONObject(text).optJSONObject("data")
                ?.optJSONObject("children") ?: return false
            var emitted = false
            for (key in children.keys()) {
                val file = children.optJSONObject(key) ?: continue
                if (file.optString("type") != "file") continue
                val fileName = file.optString("name")
                val link = file.optString("link")
                if (!link.startsWith("http")) continue
                if (listOf(".mp4", ".mkv", ".webm", ".m3u8")
                        .none { fileName.contains(it, true) }
                ) continue
                callback(
                    newExtractorLink(
                        source = name,
                        name = "GoFile",
                        url = link,
                        type = if (fileName.contains(".m3u8", true)) {
                            ExtractorLinkType.M3U8
                        } else {
                            ExtractorLinkType.VIDEO
                        },
                    ) {
                        quality = getQualityFromName(fileName)
                        headers = mapOf(
                            "User-Agent" to ua,
                            "Cookie" to "accountToken=$token",
                        )
                    }
                )
                emitted = true
            }
            emitted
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
