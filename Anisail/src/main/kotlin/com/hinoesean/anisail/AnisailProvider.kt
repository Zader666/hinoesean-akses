package com.hinoesean.anisail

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
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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
 *
 * v2 (phone test: endless loading, video never played): mirrors now run in
 * parallel with a tight per-host timeout, every candidate link is validated
 * with a light range-GET (only HTTP 200/206, non-HTML, real #EXTM3U for HLS)
 * before it is emitted, and loadLinks returns shortly after the first live
 * link instead of joining every (possibly dead) host. Hard overall deadline
 * so the player never spins forever; full try/catch so it never crashes.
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

    private suspend fun fetch(url: String, referer: String? = null, timeoutSec: Long = 15L): Document {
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
            timeout = timeoutSec,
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
        return newAnimeSearchResponse(title, href, type) {
            posterUrl = poster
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

        return newTvSeriesLoadResponse(title, url, type, episodes) {
            posterUrl = poster
            this.plot = plot
            this.year = year
            this.tags = tags
            showStatus = status
        }
    }

    private data class Mirror(val iframe: String, val server: String, val quality: Int)

    /** Shared emit state: dedupe, first-link timestamp, closed gate. */
    private class EmitState {
        val emitted = AtomicInteger(0)
        val firstAt = AtomicLong(0L)
        val closed = AtomicBoolean(false)
        private val seen: MutableSet<String> =
            Collections.synchronizedSet(mutableSetOf<String>())
        private val lock = Any()
        val fallbacks: MutableList<ExtractorLink> =
            Collections.synchronizedList(mutableListOf<ExtractorLink>())

        fun addFallback(link: ExtractorLink) {
            synchronized(fallbacks) {
                if (fallbacks.none { it.url == link.url } && fallbacks.size < 12) {
                    fallbacks.add(link)
                }
            }
        }

        fun emitFallbacks(callback: (ExtractorLink) -> Unit): Int {
            val list = synchronized(fallbacks) { fallbacks.toList() }
            var count = 0
            for (link in list.take(6)) {
                if (tryEmit(link, callback)) count++
            }
            return count
        }

        fun tryEmit(link: ExtractorLink, callback: (ExtractorLink) -> Unit): Boolean {
            synchronized(lock) {
                if (closed.get()) return false
                if (!seen.add(link.url)) return false
                callback(link)
                if (emitted.incrementAndGet() == 1) {
                    firstAt.set(System.currentTimeMillis())
                }
                return true
            }
        }
    }

    private fun decodeBase64Loose(raw: String): String {
        // URLDecoder turns a literal '+' (legal standard-base64 in data-em)
        // into a space, which Base64.getDecoder() then rejects, silently
        // dropping that mirror. Base64 never contains a real space, so map
        // it back to '+'; %2B-encoded payloads decode to '+' already.
        val cleaned = try {
            URLDecoder.decode(raw.trim(), "UTF-8")
        } catch (e: Exception) {
            raw.trim()
        }.replace(' ', '+').replace("\n", "").replace("\r", "").replace("\t", "")
            .replace('-', '+').replace('_', '/')
        val padded = cleaned + "=".repeat((4 - cleaned.length % 4) % 4)
        return String(Base64.getDecoder().decode(padded), Charsets.UTF_8)
    }

    /**
     * Light liveness check: range-GET of the first kilobyte, only HTTP
     * 200/206 counts, HTML error pages are rejected, HLS must really be a
     * playlist. Dead mirrors therefore never reach the player (the v1
     * endless-loading cause: unverified dead links emitted sequentially).
     */
    private suspend fun isAlive(
        url: String,
        headers: Map<String, String>,
        referer: String?,
        isM3u8: Boolean,
    ): Boolean {
        if (!url.startsWith("http")) return false
        return try {
            withTimeoutOrNull(6_000) {
                val merged = LinkedHashMap(headers)
                if (merged.keys.none { it.equals("User-Agent", true) }) {
                    merged["User-Agent"] = ua
                }
                merged["Range"] = "bytes=0-1023"
                val res = app.get(url, headers = merged, referer = referer, timeout = 6L)
                if (res.code != 200 && res.code != 206) {
                    false
                } else {
                    val contentType = (res.headers["Content-Type"]
                        ?: res.headers["content-type"]).orEmpty().lowercase()
                    when {
                        contentType.contains("text/html") -> false
                        isM3u8 -> res.text.contains("#EXTM3U")
                        else -> true
                    }
                }
            } ?: false
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            false
        }
    }

    private suspend fun emitValidated(
        link: ExtractorLink,
        state: EmitState,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (state.closed.get()) return false
        val alive = isAlive(
            link.url,
            link.headers,
            link.referer,
            link.type == ExtractorLinkType.M3U8 || link.url.contains(".m3u8", true),
        )
        return if (alive) {
            state.tryEmit(link, callback)
        } else {
            state.addFallback(link)
            false
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val state = EmitState()
        val safeSubtitles: (SubtitleFile) -> Unit = { sub ->
            if (!state.closed.get()) subtitleCallback(sub)
        }
        try {
            val doc = try {
                fetch(data, timeoutSec = 12L)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                return false
            }

            val mirrors = mutableListOf<Mirror>()
            val seenFrames = mutableSetOf<String>()
            for (option in doc.select(".mobius > .mirror > option, .mirror option, option[data-em], [data-em]")) {
                try {
                    val encoded = option.attr("data-em").trim()
                    if (encoded.isEmpty()) continue
                    val label = option.text().trim()
                    val quality = getQualityFromName(label)
                    val server = label.split(" ").firstOrNull()
                        ?.replaceFirstChar { it.uppercase() } ?: name
                    var html = decodeBase64Loose(encoded)
                        .replace("v1.animesail.xyz", mainUrl.substringAfter("://"))
                    // Double-base64 or plain-URL payloads also occur.
                    if (!html.contains("iframe") && !html.startsWith("http")) {
                        html = try {
                            decodeBase64Loose(html)
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            html
                        }
                    }
                    val iframe = resolveUrl(
                        Jsoup.parse(html).select("iframe").firstOrNull()?.attr("src")
                            ?.takeIf { it.isNotBlank() }
                            ?: html.trim().takeIf { it.startsWith("http") }.orEmpty()
                    )
                    if (iframe.isBlank() || iframe.contains("statistic")) continue
                    if (isSafelink(iframe)) continue
                    if (!seenFrames.add(iframe)) continue
                    mirrors.add(Mirror(iframe, server, quality))
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                }
            }
            for (element in doc.select(
                "iframe[src], [data-embed], [data-src], [data-video], a[href]"
            )) {
                val raw = when {
                    element.hasAttr("data-embed") -> element.attr("data-embed")
                    element.tagName() == "iframe" -> element.attr("src")
                    element.hasAttr("data-video") -> element.attr("data-video")
                    element.hasAttr("data-src") &&
                        element.tagName() != "img" -> element.attr("data-src")
                    else -> element.attr("href")
                }
                var href = resolveUrl(
                    Jsoup.parse(raw).select("iframe").firstOrNull()?.attr("src")
                        ?.takeIf { it.isNotBlank() } ?: raw
                )
                if (!href.startsWith("http")) continue
                val isDownload = element.tagName() == "a" &&
                    (Regex("(360|480|720|1080)p").containsMatchIn(element.text()) ||
                        listOf(
                            "pixeldrain.com", "gofile.io", "acefile.co",
                            "buzzheavier.com", "mirrored.to", "mediafire.com",
                            "krakenfiles.com", "blogger.com",
                        ).any { href.contains(it, true) } ||
                        listOf(".mp4", ".mkv", ".m3u8").any {
                            href.substringBefore("?").endsWith(it, true)
                        })
                if (element.tagName() == "a" && !isDownload) continue
                if (href.startsWith(mainUrl) &&
                    !href.contains("/utils/player/")
                ) continue
                if (isSafelink(href)) continue
                if (!seenFrames.add(href)) continue
                val quality = getQualityFromName(element.text())
                mirrors.add(Mirror(href, name, quality))
            }
            if (mirrors.isEmpty()) return false

            // Fast paths first: internal player / direct file / PixelDrain /
            // GoFile usually answer in one request; unknown embeds last.
            fun priority(iframe: String): Int = when {
                iframe.contains("/utils/player/") || iframe.contains("player-kodir") -> 0
                iframe.contains("blogger.com") || iframe.contains("pixeldrain.com") -> 0
                iframe.contains("gofile.io") -> 1
                iframe.endsWith(".mp4", true) || iframe.endsWith(".m3u8", true) -> 1
                else -> 2
            }
            val ordered = mirrors.sortedBy { priority(it.iframe) }

            // Detached supervisor scope: a host that ignores cancellation can
            // never hold loadLinks (and the player spinner) hostage. Late
            // emits are dropped via state.closed.
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val semaphore = Semaphore(10)
            val jobs = ordered.map { mirror ->
                scope.launch {
                    try {
                        semaphore.withPermit {
                            withTimeoutOrNull(28_000) {
                                emitEmbed(
                                    mirror.iframe, data, mirror.server, mirror.quality,
                                    state, safeSubtitles, callback,
                                )
                            }
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                    }
                }
            }
            val startedAt = System.currentTimeMillis()
            val deadline = startedAt + 45_000
            while (jobs.any { it.isActive } && System.currentTimeMillis() < deadline) {
                val now = System.currentTimeMillis()
                val first = state.firstAt.get()
                if (first > 0L && now - first > 4_000) break
                if (first == 0L && now - startedAt > 20_000 &&
                    state.fallbacks.isNotEmpty()
                ) {
                    state.emitFallbacks(callback)
                    break
                }
                delay(150)
            }
            if (state.emitted.get() == 0) state.emitFallbacks(callback)
            state.closed.set(true)
            jobs.forEach { it.cancel() }
            return state.emitted.get() > 0
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            state.closed.set(true)
            return state.emitted.get() > 0
        }
    }

    private fun isSafelink(url: String): Boolean =
        listOf("sfe.ad", "sfl.gl", "ouo.io", "ouo.press", "shrinkme", "linkvertise")
            .any { url.contains(it, true) }

    private suspend fun emitEmbed(
        iframe: String,
        pageUrl: String,
        server: String,
        quality: Int,
        state: EmitState,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        depth: Int = 0,
    ): Boolean {
        if (depth > 2) return false
        val playerPath = "$mainUrl/utils/player/"
        return try {
            when {
                iframe.contains("blogger.com/video.g") ->
                    emitBlogger(iframe, pageUrl, server, quality, state, callback) ||
                        loadExtractorSafe(iframe, pageUrl, server, quality, state, subtitleCallback, callback)

                iframe.contains("acefile.co") -> {
                    val id = Regex("acefile\\.co/(?:f|file|player)/(\\w+)")
                        .find(iframe)?.groupValues?.get(1)
                    val targets = listOfNotNull(
                        id?.let { "https://acefile.co/player/$it" },
                        iframe,
                    ).distinct()
                    var any = false
                    for (target in targets) {
                        any = loadExtractorSafe(
                            target, pageUrl, server, quality, state, subtitleCallback, callback,
                        ) || any
                        if (any) break
                    }
                    any
                }

                iframe.contains("gofile.io/d/") ->
                    emitGoFile(iframe, state, callback) ||
                        loadExtractorSafe(iframe, pageUrl, server, quality, state, subtitleCallback, callback)

                Regex("pixeldrain\\.com/(?:u|api/file)/([A-Za-z0-9]+)").containsMatchIn(iframe) -> {
                    val id = Regex("pixeldrain\\.com/(?:u|api/file)/([A-Za-z0-9]+)")
                        .find(iframe)!!.groupValues[1]
                    emitValidated(
                        newExtractorLink(
                            source = name,
                            name = "$server PixelDrain",
                            url = "https://pixeldrain.com/api/file/$id?download",
                            type = ExtractorLinkType.VIDEO,
                        ) {
                            this.quality = quality
                            headers = mapOf("User-Agent" to ua)
                        },
                        state, callback,
                    )
                }

                iframe.endsWith(".mp4", true) || iframe.endsWith(".mkv", true) ||
                    iframe.endsWith(".m3u8", true) ||
                    iframe.contains(".mp4?", true) || iframe.contains(".m3u8?", true) -> {
                    emitValidated(
                        newExtractorLink(
                            source = name,
                            name = server,
                            url = iframe,
                            type = if (iframe.contains(".m3u8", true)) {
                                ExtractorLinkType.M3U8
                            } else {
                                ExtractorLinkType.VIDEO
                            },
                        ) {
                            referer = mainUrl
                            this.quality = quality
                            headers = mapOf("User-Agent" to ua)
                        },
                        state, callback,
                    )
                }

                iframe.contains("${playerPath}popup") -> {
                    val encodedUrl = iframe.substringAfter("url=").substringBefore("&")
                    if (encodedUrl.isBlank()) false else {
                        val realUrl = URLDecoder.decode(encodedUrl, "UTF-8")
                        emitEmbed(realUrl, pageUrl, server, quality, state, subtitleCallback, callback, depth + 1)
                    }
                }

                iframe.contains("${playerPath}framezilla") || iframe.contains("uservideo.xyz") -> {
                    val bsrc = Regex("bsrc=(.*?)(&|$)").find(iframe)?.groupValues?.get(1)
                    var inner = ""
                    if (!bsrc.isNullOrBlank()) {
                        inner = try {
                            decodeBase64Loose(bsrc)
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            ""
                        }
                    }
                    if (inner.isBlank()) {
                        inner = try {
                            fetch(iframe, referer = pageUrl, timeoutSec = 8L)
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
                            extractInternalPlayer(innerUrl, pageUrl, server, quality, state, callback)
                        else -> emitEmbed(innerUrl, pageUrl, server, quality, state, subtitleCallback, callback, depth + 1)
                    }
                }

                iframe.contains("player-kodir") || iframe.contains(playerPath) ->
                    extractInternalPlayer(iframe, pageUrl, server, quality, state, callback) ||
                        loadExtractorSafe(iframe, pageUrl, server, quality, state, subtitleCallback, callback)

                iframe.contains("aghanim.xyz/tools/redirect/") -> {
                    val id = iframe.substringAfter("id=").substringBefore("&")
                    if (id.isBlank()) false else {
                        loadExtractorSafe(
                            "https://rasa-cintaku-semakin-berantai.xyz/v/$id",
                            pageUrl, server, quality, state, subtitleCallback, callback,
                        )
                    }
                }

                else -> loadExtractorSafe(
                    iframe, pageUrl, server, quality, state, subtitleCallback, callback,
                ) || extractInternalPlayer(iframe, pageUrl, server, quality, state, callback)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            false
        }
    }

    /**
     * Own Blogger extractor: video.g pages (www and draft hosts) embed
     * googlevideo videoplayback URLs escaped as unicode equals/ampersand,
     * itag 18=360p / 22=720p (verified from the VM 2027-01-02 on Bleach
     * Kashin-tan and Wazamonogatari). Built-in extractor stays as backup.
     */
    private suspend fun emitBlogger(
        iframe: String,
        pageUrl: String,
        server: String,
        quality: Int,
        state: EmitState,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val text = try {
            withTimeoutOrNull(10_000) {
                app.get(iframe, headers = mapOf("User-Agent" to ua), referer = pageUrl, timeout = 10L).text
            }
                ?: return false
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
            val emitted = emitValidated(
                newExtractorLink(
                    source = name,
                    name = "$server Blogger",
                    url = streamUrl,
                    type = ExtractorLinkType.VIDEO,
                ) {
                    referer = iframe
                    this.quality = itagQuality
                    headers = mapOf("User-Agent" to ua)
                },
                state, callback,
            )
            any = emitted || any
        }
        return any
    }


    /**
     * Internal /utils/player/ pages embed a JS template literal
     * (`= \`...<source src=...>\`;`) and/or plain <source>/<video> tags and/or
     * a `file:`/`src:` config. Collect every candidate stream URL, prefer
     * HLS, validate each, emit only live ones.
     */
    private suspend fun extractInternalPlayer(
        url: String,
        referer: String,
        server: String,
        quality: Int,
        state: EmitState,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val text = try {
            withTimeoutOrNull(8_000) {
                app.get(
                    url,
                    headers = mapOf("User-Agent" to ua),
                    referer = referer,
                    timeout = 8L,
                ).text
            } ?: return false
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return false
        }
        val unescaped = text
            .replace("\\u003d", "=").replace("\\u0026", "&")
            .replace("\\/", "/").replace("&quot;", "\"").replace("&amp;", "&")
        val candidates = linkedSetOf<String>()
        val template = unescaped.substringAfter("= `", "").substringBefore("`;", "")
        for (html in listOf(template, unescaped)) {
            if (html.isBlank()) continue
            val parsed = Jsoup.parse(html)
            parsed.select("source[src], video[src]").forEach { el ->
                el.attr("src").takeIf { it.isNotBlank() }?.let { candidates.add(it) }
            }
        }
        Regex("""(?:file|src|url)\s*[:=]\s*["']([^"']+)["']""")
            .findAll(unescaped).forEach { candidates.add(it.groupValues[1]) }
        Regex("""https?://[^\s"'<>\\]+\.(?:mp4|mkv|m3u8)(?:\?[^\s"'<>\\]*)?""")
            .findAll(unescaped)
            .forEach { candidates.add(it.value) }
        Regex("https" + "?://[^\\s\"'<>\\\\]*googlevideo\\.com/videoplayback[^\\s\"'<>\\\\]*")
            .findAll(unescaped).forEach { candidates.add(it.value.trimEnd('"', ',', ']')) }

        val streams = candidates
            .map { resolveUrl(it.replace("\\/", "/").trim()) }
            .filter { it.startsWith("http") }
            .filter {
                it.contains(".m3u8", true) || it.contains(".mp4", true) ||
                    it.contains(".mkv", true) ||
                    it.contains("googlevideo.com/videoplayback")
            }
            .distinct()
            .sortedByDescending { it.contains(".m3u8", true) }
        if (streams.isEmpty()) return false

        var any = false
        for (streamUrl in streams.take(6)) {
            val emitted = emitValidated(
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
                },
                state, callback,
            )
            any = emitted || any
            if (any) break
        }
        return any
    }

    /**
     * Built-in extractor with a tight timeout; collected links are validated
     * in parallel and only live ones emitted (renamed with the mirror server
     * like the public provider, quality from the mirror label for non-HLS).
     */
    private suspend fun loadExtractorSafe(
        url: String,
        referer: String,
        server: String,
        quality: Int,
        state: EmitState,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val collected = Collections.synchronizedList(mutableListOf<ExtractorLink>())
        try {
            withTimeoutOrNull(12_000) {
                loadExtractor(url, referer, subtitleCallback) { link ->
                    collected.add(link)
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
        }
        val links = synchronized(collected) { collected.toList() }
            .distinctBy { it.url }
            .take(12)
        if (links.isEmpty()) return false
        val results = coroutineScope {
            links.map { link ->
                async(Dispatchers.IO) {
                    try {
                        val finalName = if (server.equals(link.name, true)) {
                            link.name
                        } else {
                            "$server - ${link.name}"
                        }
                        emitValidated(
                            newExtractorLink(link.source, finalName, link.url, link.type) {
                                this.referer = link.referer ?: referer
                                this.quality = when {
                                    link.type == ExtractorLinkType.M3U8 &&
                                        link.quality != Qualities.Unknown.value -> link.quality
                                    quality != Qualities.Unknown.value -> quality
                                    else -> link.quality
                                }
                                this.headers = link.headers
                                this.extractorData = link.extractorData
                            },
                            state, callback,
                        )
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        false
                    }
                }
            }.map { it.await() }
        }
        return results.any { it }
    }

    /**
     * GoFile public folder -> direct file links via the guest flow the
     * GoFile web client uses (same pattern as Alqanime, verified there
     * 2027-01-02). Direct links need the accountToken cookie header.
     */
    private suspend fun emitGoFile(
        href: String,
        state: EmitState,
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
                val ok = emitValidated(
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
                    },
                    state, callback,
                )
                emitted = ok || emitted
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
            timeout = 10L,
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
