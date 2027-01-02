package com.hinoesean.animeindo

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
import com.lagradost.cloudstream3.utils.Qualities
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
 * AnimeIndo (animeindo.me) — WordPress streaming anime sub Indo.
 * Verified from the VM 2027-01-02: home/search cards are
 * `article.bs > .bsx > a.tip` (title in the anchor title / `.sr-card-title`),
 * detail pages live under `/anime/<slug>/` with episodes in
 * `.eplister li a` (`.epl-num`), and episode pages carry one
 * `<template id="sr-server-N"><iframe ...></template>` per server plus a
 * matching `<select class="mirror">` label list. Servers seen: Mega,
 * Terabox, Blogger, OK.ru, Linkbox, uservideo, and shortener mirrors
 * (short.ink etc.) which are skipped — safelinks are never bypassed.
 */
class AnimeIndoProvider : MainAPI() {
    override var mainUrl = "https://animeindo.me"
    override var name = "AnimeIndo"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    override val mainPage = mainPageOf("home" to "Beranda")

    private val ua =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val shortenerHosts = listOf(
        "short.ink", "t2m.io", "100proa.com", "sfl.gl", "sfe.ad", "pndk.to",
        "ouo.io", "shrinkme", "linkvertise", "adf.ly", "bit.ly",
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
        .replace(Regex("(?i)\\s*\\[END\\].*$"), "")
        .trim()

    private fun cardFrom(article: Element): SearchResponse? {
        val anchor: Element = article.select(".bsx a.tip").firstOrNull()
            ?: article.select("a[href]").firstOrNull() ?: return null
        val href = resolveUrl(anchor.attr("href"))
        if (!href.startsWith(mainUrl)) return null
        val path = href.removePrefix(mainUrl).trim('/')
        if (path.isEmpty()) return null
        // Series cards point to /anime/<slug>/, "Episode terbaru" cards point
        // to the episode page itself; both are loadable (load() resolves an
        // episode URL back to its series page).
        val isSeries = path.startsWith("anime/") && path.removePrefix("anime/")
            .let { it.isNotEmpty() && !it.contains('/') }
        val isEpisode = !path.contains('/') && path.contains("episode")
        if (!isSeries && !isEpisode) return null
        val title = cleanTitle(
            anchor.select(".sr-card-title, .ntitle").firstOrNull()?.text()?.trim().orEmpty()
                .ifBlank { anchor.attr("title") }
                .replace(Regex("(?i)\\s*Episode\\s*\\d+.*$"), "")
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
        val isMovie = type.contains("Movie", true)
        return if (isMovie) {
            newMovieSearchResponse(title, href, TvType.AnimeMovie) { posterUrl = poster }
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
            "Sedang tayang", "Donghua Terbaru", "Episode terbaru", "Selesai & siap maraton",
        )
        val bySection = linkedMapOf<String, MutableList<SearchResponse>>()
        var current: String? = null
        for (element in doc.select("h2, article.bs")) {
            if (element.tagName() == "h2") {
                val text = element.text().trim()
                current = sectionNames.firstOrNull { text.equals(it, true) }
                continue
            }
            val section = current ?: continue
            val card = cardFrom(element) ?: continue
            val list = bySection.getOrPut(section) { mutableListOf() }
            if (list.none { it.url == card.url }) list.add(card)
        }
        val lists = sectionNames.mapNotNull { sectionName ->
            val cards = bySection[sectionName].orEmpty().take(30)
            if (cards.isEmpty()) null else HomePageList(sectionName, cards)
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
        var doc = fetch(url)
        // Episode URL (from "Episode terbaru" cards): jump to the series page
        // via the "Semua episode" nav link when present.
        if (!url.contains("/anime/")) {
            val seriesUrl = doc.select(".nvs-all a[href]").firstOrNull()
                ?.attr("href")?.let { resolveUrl(it) }
                ?.takeIf { it.contains("/anime/") }
            if (seriesUrl != null) doc = fetch(seriesUrl)
        }
        val rawTitle = doc.select("h1").firstOrNull()?.text()?.trim().orEmpty()
        if (rawTitle.isEmpty()) return null
        val title = cleanTitle(rawTitle)
        val poster: String? = doc.select(".thumb img").firstOrNull()
            ?.let { img ->
                listOf("src", "data-src").firstNotNullOfOrNull { attr ->
                    img.attr(attr).takeIf { it.startsWith("http") }
                }
            }
            ?: doc.select("meta[property=og:image]").firstOrNull()?.attr("content")
        val plot: String? = doc.select(".entry-content p")
            .map { it.text().trim() }.filter { it.isNotEmpty() }
            .joinToString("\n\n").takeIf { it.isNotBlank() }
        val tags: List<String> = doc.select(".genxed a").map { it.text().trim() }
            .filter { it.isNotEmpty() }.distinct()
        val speText = doc.select(".spe").text()
        val year = Regex("(\\d{4})").find(speText)?.groupValues?.get(1)?.toIntOrNull()
        val isMovie = Regex("Tipe:\\s*Movie", RegexOption.IGNORE_CASE).containsMatchIn(speText)

        val episodes = doc.select(".eplister li a[href]").mapNotNull { anchor ->
            val epUrl = resolveUrl(anchor.attr("href"))
            if (!epUrl.startsWith(mainUrl)) return@mapNotNull null
            val num = anchor.select(".epl-num").firstOrNull()?.text()?.trim()?.toIntOrNull()
                ?: Regex("(?i)episode[- ]0*(\\d+)").find(epUrl)
                    ?.groupValues?.get(1)?.toIntOrNull()
                ?: return@mapNotNull null
            num to epUrl
        }.distinctBy { it.first }.sortedBy { it.first }

        return if (isMovie || episodes.size <= 1) {
            val data = episodes.firstOrNull()?.second ?: url
            newMovieLoadResponse(title, url, TvType.AnimeMovie, data) {
                posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        } else {
            newTvSeriesLoadResponse(
                title, url, TvType.Anime,
                episodes.map { (num, epUrl) ->
                    newEpisode(epUrl) {
                        episode = num
                        name = "Episode $num"
                    }
                },
            ) {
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
        val html = try {
            withTimeoutOrNull(20_000) { fetchText(data) } ?: return false
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return false
        }
        // Server labels in select order, embeds in template order; the
        // player-container iframe duplicates template 0.
        val labels = Regex(
            """<select[^>]*class="mirror"[^>]*>(.*?)</select>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        ).find(html)?.groupValues?.get(1)
            ?.let { select ->
                Regex("""<option[^>]*>(.*?)</option>""", RegexOption.DOT_MATCHES_ALL)
                    .findAll(select)
                    .map { it.groupValues[1].replace(Regex("<[^>]+>"), "").trim() }
                    .toList()
            }.orEmpty()
        val embeds = Regex(
            """<template[^>]*id="sr-server-\d+"[^>]*>\s*<iframe[^>]+src="([^"]+)"""",
            RegexOption.IGNORE_CASE,
        ).findAll(html).map { it.groupValues[1].replace("&amp;", "&") }.toList()
            .ifEmpty {
                Regex("""<iframe[^>]+src="([^"]+)"""", RegexOption.IGNORE_CASE)
                    .findAll(html).map { it.groupValues[1].replace("&amp;", "&") }
                    .filter { it.startsWith("http") && !it.contains("animeindo.me") }
                    .distinct().toList()
            }
        if (embeds.isEmpty()) return false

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

        val jobs = embeds.mapIndexed { index, embed ->
            val label = labels.getOrNull(index)?.ifBlank { null } ?: "Server ${index + 1}"
            embed to label
        }.filter { (embed, _) ->
            embed.startsWith("http") &&
                shortenerHosts.none { embed.contains(it, true) }
        }
        if (jobs.isEmpty()) return false

        var found = false
        try {
            withTimeoutOrNull(45_000) {
                supervisorScope {
                    jobs.map { (embed, label) ->
                        async {
                            try {
                                resolveEmbed(embed, label, data, subtitleCallback) { emit(it) }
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

    private suspend fun resolveEmbed(
        embed: String,
        label: String,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        emit: (ExtractorLink) -> Boolean,
    ): Boolean {
        val quality = getQualityFromName(label)
        // PixelDrain direct file API.
        Regex("pixeldrain\\.com/(?:u|api/file)/([A-Za-z0-9]+)").find(embed)?.let { match ->
            return emit(
                newExtractorLink(
                    source = name,
                    name = "$label PixelDrain",
                    url = "https://pixeldrain.com/api/file/${match.groupValues[1]}?download",
                    type = ExtractorLinkType.VIDEO,
                ) {
                    this.quality = quality
                    headers = mapOf("User-Agent" to ua)
                }
            )
        }
        if (embed.contains("gofile.io/d/")) {
            if (emitGoFile(embed, label, emit)) return true
        }
        if (embed.contains("blogger.com/video.g")) {
            if (emitBlogger(embed, pageUrl, label, quality, emit)) return true
        }
        // Direct stream/file URLs.
        val path = embed.substringBefore("?").lowercase()
        if (listOf(".m3u8", ".mp4", ".mkv", ".webm").any { path.endsWith(it) }) {
            return emit(
                newExtractorLink(
                    source = name,
                    name = label,
                    url = embed,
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
        // Mega / Terabox / OK.ru / Linkbox / uservideo / ... via built-ins.
        return try {
            withTimeoutOrNull(20_000) {
                loadExtractor(embed, pageUrl, subtitleCallback) { emit(it) }
            } ?: false
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            false
        }
    }

    /**
     * Own Blogger extractor (same approach as Kusonime, verified there
     * 2027-01-02): video.g pages embed googlevideo videoplayback URLs
     * escaped as unicode equals/ampersand; itag 18=360p / 22=720p.
     */
    private suspend fun emitBlogger(
        embed: String,
        pageUrl: String,
        label: String,
        quality: Int,
        emit: (ExtractorLink) -> Boolean,
    ): Boolean {
        val text = try {
            withTimeoutOrNull(12_000) { fetchText(embed, timeoutSec = 12L) } ?: return false
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return false
        }
        val unescaped = text
            .replace("\\u003d", "=").replace("\\u0026", "&")
            .replace("\\/", "/").replace("&quot;", "\"").replace("&amp;", "&")
        val urls = Regex(
            "https" + "?://[^\\s\"'<>\\\\]*googlevideo\\.com/videoplayback[^\\s\"'<>\\\\]*"
        ).findAll(unescaped).map { it.value.trimEnd('"', ',', ']') }
            .filter { it.contains("itag=") }
            .distinct()
            .sortedByDescending {
                when (Regex("itag=(\\d+)").find(it)?.groupValues?.get(1)) {
                    "22", "37", "59" -> 720
                    "18", "34", "43" -> 360
                    else -> 0
                }
            }.toList()
        var any = false
        for (streamUrl in urls.take(4)) {
            val itagQuality = when (Regex("itag=(\\d+)").find(streamUrl)?.groupValues?.get(1)) {
                "22", "37", "59" -> Qualities.P720.value
                "18", "34", "43" -> Qualities.P360.value
                else -> quality
            }
            val emitted = emit(
                newExtractorLink(
                    source = name,
                    name = "$label Blogger",
                    url = streamUrl,
                    type = ExtractorLinkType.VIDEO,
                ) {
                    referer = embed
                    this.quality = itagQuality
                    headers = mapOf("User-Agent" to ua)
                }
            )
            any = emitted || any
        }
        return any
    }

    /**
     * GoFile public folder -> direct file links via the guest flow the web
     * client uses (same as Alqanime, verified 2027-01-02).
     */
    private suspend fun emitGoFile(
        href: String,
        label: String,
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
            var any = false
            for ((fileName, link) in files) {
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
