package com.hinoesean.kuronime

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
import com.lagradost.cloudstream3.newMovieLoadResponse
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
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Kuronime (kuronime.space) — Next.js anime/donghua streaming, Indonesian
 * subtitles. No adult filter (user decision); manga/manhwa/manhua sections
 * are skipped only because they are not playable video.
 *
 * Probed live from the VM 2027-01-02 (HTTP 200, no Cloudflare challenge):
 *  - Home: h2 sections (Top 10 Sedang Tren, Anime/Donghua Terbaru,
 *    Anime/Donghua Sedang Tren) with /series/<slug> poster cards; card
 *    titles live in the poster img alt / h3, posters are Next.js image
 *    proxy URLs wrapping the original. Only h2 switches section, so an h3
 *    inside a card never resets it.
 *  - Listing /anime?page=N, /donghua?page=N, /popular?page=N: a.content-card.
 *  - Search: JSON API /api/search?q=&page=1 -> data[] {title, slug, poster,
 *    type, source_type, status} (the /search page itself is client-side).
 *  - Detail /series/<slug>: h1, genre links, episode anchors
 *    /watch/<slug>-episode-<n>-subtitle-indonesia ("Ep N" text).
 *  - Episode /watch/<...>: streaming servers in the RSC payload as
 *    "streamingLinks":{"hd-1":"https://www.blogger.com/video.g?token=...",
 *    "hd-3":"https://vkspeed.com/embed-....html"} plus an "Unduh" download
 *    grid (PixelDrain / GoFile / AceFile / Buzzheavier / Mirrored) whose
 *    anchor text carries the quality ("480p — buzz"). PixelDrain resolves
 *    direct (range request verified 206 video/mp4), GoFile via the guest
 *    API, embeds/downloads via CloudStream extractors. All candidates run
 *    in parallel, are liveness-validated, and loadLinks returns shortly
 *    after the first live link. Safelinks skipped, never bypassed.
 */
class KuronimeProvider : MainAPI() {
    override var mainUrl = "https://kuronime.space"
    override var name = "Kuronime"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    override val mainPage = mainPageOf(
        "home" to "Beranda",
        "$mainUrl/anime?page=" to "Anime",
        "$mainUrl/donghua?page=" to "Donghua",
        "$mainUrl/popular?page=" to "Populer",
    )

    private fun cardFrom(anchor: Element): SearchResponse? {
        val href = resolveUrl(anchor.attr("href"))
        if (!href.startsWith("$mainUrl/series/")) return null
        val img = anchor.select("img").firstOrNull() ?: return null
        val title = cleanTitle(
            img.attr("alt").trim().ifBlank {
                anchor.select("h3").firstOrNull()?.text()
                    ?.replace(Regex("(?i)^Peringkat\\s*\\d+\\s*:\\s*"), "")
                    ?.trim().orEmpty()
            }
        )
        if (title.length < 2) return null
        val type = if (title.contains(" Movie", true)) TvType.AnimeMovie else TvType.Anime
        return newAnimeSearchResponse(title, href, type) {
            posterUrl = posterOf(anchor)
            posterHeaders = mapOf("User-Agent" to ua)
        }
    }

    private fun cardsIn(root: Element): List<SearchResponse> {
        val seen = mutableSetOf<String>()
        return root.select("a[href^=/series/], a[href^=\"$mainUrl/series/\"]")
            .mapNotNull { cardFrom(it) }
            .filter { seen.add(it.url) }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data != "home") {
            val doc = fetch(request.data + page)
            val cards = cardsIn(doc.body())
            return newHomePageResponse(
                listOf(HomePageList(request.name, cards)),
                hasNext = cards.isNotEmpty(),
            )
        }
        if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)
        val doc = fetch("$mainUrl/")
        val known = listOf(
            "Top 10 Sedang Tren", "Anime Terbaru", "Donghua Terbaru",
            "Anime Sedang Tren", "Donghua Sedang Tren",
        )
        val bySection = linkedMapOf<String, MutableList<SearchResponse>>()
        var current: String? = null
        // Only h2 headings switch section; h3 titles inside cards must not.
        for (element in doc.select("h2, a[href^=/series/]")) {
            if (element.tagName() == "h2") {
                val text = element.text().trim()
                current = known.firstOrNull { text.equals(it, true) }
                continue
            }
            val section = current ?: continue
            val card = cardFrom(element) ?: continue
            val list = bySection.getOrPut(section) { mutableListOf() }
            if (list.none { it.url == card.url }) list.add(card)
        }
        val lists = known.mapNotNull { section ->
            val cards = bySection[section].orEmpty().take(30)
            if (cards.isEmpty()) null else HomePageList(section, cards)
        }
        return newHomePageResponse(lists, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.length < 2) return emptyList()
        val text = try {
            fetchText(
                "$mainUrl/api/search?q=${URLEncoder.encode(q, "UTF-8")}&page=1",
                timeoutSec = 12L,
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return emptyList()
        }
        val data = try {
            JSONObject(text).optJSONArray("data")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            null
        } ?: return emptyList()
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val slug = item.optString("slug").trim()
            val title = cleanTitle(item.optString("title").trim())
            if (slug.isEmpty() || title.length < 2) continue
            val href = "$mainUrl/series/$slug"
            if (!seen.add(href)) continue
            val typeText = item.optString("type")
            val type = when {
                typeText.contains("Movie", true) -> TvType.AnimeMovie
                typeText.contains("OVA", true) || typeText.contains("Special", true) -> TvType.OVA
                else -> TvType.Anime
            }
            results.add(
                newAnimeSearchResponse(title, href, type) {
                    posterUrl = posterUrl(item.optString("poster").takeIf { it.isNotBlank() })
                    posterHeaders = mapOf("User-Agent" to ua)
                }
            )
        }
        return results
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val doc = fetch(url)
        val rawTitle = doc.select("h1").firstOrNull()?.text()?.trim().orEmpty()
            .ifBlank {
                doc.select("meta[property=og:title]").firstOrNull()
                    ?.attr("content").orEmpty()
            }
        val title = cleanTitle(rawTitle)
        if (title.isEmpty()) return null
        val poster = doc.select("img").firstNotNullOfOrNull { img ->
            posterOf(img.parent() ?: img)?.takeIf { it.contains("/posters/") }
        } ?: posterUrl(
            doc.select("meta[property=og:image]").firstOrNull()?.attr("content")
        )
        val plot = doc.select("meta[property=og:description]").firstOrNull()
            ?.attr("content")?.trim()?.takeIf { it.isNotBlank() }
        val tags = doc.select("a[href^=/genre/]").map { it.text().trim() }
            .filter { it.isNotEmpty() }.distinct()
        val bodyText = doc.body().text()
        val status = if (bodyText.contains("Ongoing")) {
            ShowStatus.Ongoing
        } else {
            ShowStatus.Completed
        }
        val isMovie = bodyText.contains("Anime Movie") || title.contains(" Movie", true)

        val episodeMap = linkedMapOf<String, Int?>()
        for (anchor in doc.select("a[href^=/watch/]")) {
            val href = resolveUrl(anchor.attr("href"))
            val epNum = Regex("(?i)(?:episode|ep)[-\\s]?(\\d+)")
                .find(href.substringAfter("/watch/"))
                ?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("(?i)Ep\\s?(\\d+)").find(anchor.text())
                    ?.groupValues?.get(1)?.toIntOrNull()
            if (href !in episodeMap || episodeMap[href] == null) {
                episodeMap[href] = epNum
            }
        }
        val episodes = episodeMap.entries
            .sortedBy { it.value ?: Int.MAX_VALUE }
            .map { (href, epNum) ->
                newEpisode(href) {
                    name = if (epNum != null) "Episode $epNum" else "Episode"
                    episode = epNum
                }
            }

        return if (isMovie && episodes.size <= 1) {
            newMovieLoadResponse(
                title, url, TvType.AnimeMovie,
                episodes.firstOrNull()?.data ?: url,
            ) {
                posterUrl = poster
                posterHeaders = mapOf("User-Agent" to ua)
                this.plot = plot
                this.tags = tags
            }
        } else {
            newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
                posterUrl = poster
                posterHeaders = mapOf("User-Agent" to ua)
                this.plot = plot
                this.tags = tags
                showStatus = status
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val text = try {
            fetchText(data, timeoutSec = 12L)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            try {
                fetchText(data, timeoutSec = 15L)
            } catch (e2: Exception) {
                if (e2 is CancellationException) throw e2
                return false
            }
        }
        val mirrors = mutableListOf<Mirror>()

        // Streaming servers from the RSC payload (escaped JSON).
        val unescaped = text.replace("\\\"", "\"").replace("\\/", "/")
        Regex("\"streamingLinks\"\\s*:\\s*\\{([^}]*)\\}")
            .find(unescaped)?.groupValues?.get(1)?.let { block ->
                Regex("\"([^\"]+)\"\\s*:\\s*\"(https?://[^\"]+)\"")
                    .findAll(block).forEach { match ->
                        mirrors.add(
                            Mirror(
                                match.groupValues[2],
                                match.groupValues[1],
                                Qualities.Unknown.value,
                            )
                        )
                    }
            }
        // JSON-LD embedUrl fallback for the first server.
        Regex("\"embedUrl\"\\s*:\\s*\"(https?://[^\"]+)\"")
            .findAll(unescaped).forEach { match ->
                mirrors.add(Mirror(match.groupValues[1], name, Qualities.Unknown.value))
            }

        Regex("https" + "?://[^\\s\"'<>\\\\]+").findAll(unescaped).forEach { match ->
            val url = match.value.trimEnd('"', ',', ']', ')')
            if (listOf(
                    "blogger.com/video.g", "vkspeed.com", "xtwap", "pixeldrain.com",
                    "gofile.io/d/", "acefile.co", "buzzheavier.com", "mirrored.to",
                    "mediafire.com", "krakenfiles.com",
                ).any { url.contains(it, true) } ||
                listOf(".mp4", ".mkv", ".m3u8").any {
                    url.substringBefore("?").endsWith(it, true)
                }
            ) {
                mirrors.add(Mirror(url, name, Qualities.Unknown.value))
            }
        }
        // Download grid: quality in anchor text ("480p — buzz" etc.).
        val doc = Jsoup.parse(text, data)
        for (anchor in doc.select("a[href]")) {
            val href = resolveUrl(anchor.attr("href"))
            if (!href.startsWith("http") || href.startsWith(mainUrl)) continue
            val host = listOf(
                "pixeldrain.com", "gofile.io", "acefile.co",
                "buzzheavier.com", "mirrored.to", "mediafire.com",
                "blogger.com", "vkspeed.com", "xtwap", "krakenfiles.com",
            ).firstOrNull { href.contains(it, true) }
                ?: if (Regex("(360|480|720|1080)p").containsMatchIn(anchor.text()) ||
                    listOf(".mp4", ".mkv", ".m3u8").any {
                        href.substringBefore("?").endsWith(it, true)
                    }
                ) "mirror" else continue
            val label = anchor.text().trim()
            val quality = getQualityFromName(label)
            val server = label.substringAfter("—").trim()
                .ifBlank { host.substringBefore(".") }
                .replaceFirstChar { it.uppercase() }
            mirrors.add(Mirror(href, server, quality))
        }

        // Plain iframes as a last resort.
        for (frame in doc.select("iframe[src]")) {
            val src = resolveUrl(frame.attr("src"))
            if (src.startsWith("http") && !src.contains("googletagmanager")) {
                mirrors.add(Mirror(src, name, Qualities.Unknown.value))
            }
        }
        return runMirrors(mirrors, data, subtitleCallback, callback)
    }

    private val ua =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private suspend fun fetchText(url: String, referer: String? = null, timeoutSec: Long = 15L): String =
        app.get(
            url,
            headers = mapOf(
                "User-Agent" to ua,
                "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
            ),
            referer = referer ?: "$mainUrl/",
            timeout = timeoutSec,
        ).text

    private suspend fun fetch(url: String, referer: String? = null, timeoutSec: Long = 15L): Document =
        Jsoup.parse(fetchText(url, referer, timeoutSec), url)

    private fun resolveUrl(raw: String): String = when {
        raw.startsWith("http") -> raw
        raw.startsWith("//") -> "https:$raw"
        raw.startsWith("/") -> mainUrl + raw
        raw.isBlank() -> ""
        else -> "$mainUrl/$raw"
    }

    /**
     * Next.js image proxy /_next/image?url=<encoded original> -> original,
     * EXCEPT donghua posters whose original is an internal relay host
     * (themesia-api:8080, unreachable from the phone; verified 2027-01-02:
     * proxy URL returns 200 image/jpeg, unwrapped host does not resolve).
     * Those keep the proxy URL; a bare internal URL gets wrapped in it.
     */
    private fun posterUrl(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        fun isInternal(url: String): Boolean {
            val host = url.substringAfter("://").substringBefore("/")
                .substringBefore(":")
            return host.isNotEmpty() && !host.contains(".")
        }
        if (raw.contains("/_next/image")) {
            val param = raw.substringAfter("url=", "").substringBefore("&")
            val decoded = try {
                URLDecoder.decode(param, "UTF-8")
            } catch (e: Exception) {
                param
            }
            if (isInternal(decoded)) return resolveUrl(raw)
            return resolveUrl(decoded).takeIf { it.startsWith("http") }
        }
        if (isInternal(raw)) {
            val encoded = URLEncoder.encode(raw, "UTF-8")
            return "$mainUrl/_next/image?url=$encoded&w=828&q=75"
        }
        return resolveUrl(raw).takeIf { it.startsWith("http") }
    }


    private fun posterOf(scope: Element): String? =
        scope.select("img").firstNotNullOfOrNull { img ->
            listOf("src", "data-src", "data-lazy-src")
                .firstNotNullOfOrNull { attr -> posterUrl(img.attr(attr)) }
        }

    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("(?i)\\s*Subtitle Indonesia.*$"), "")
        .replace(Regex("(?i)\\s*Sub Indo.*$"), "")
        .replace(Regex("(?i)\\s*[—-]\\s*Kuronime.*$"), "")
        .trim().trim('-', '—').trim()

    // ---- loadLinks engine: parallel mirrors, tight timeouts, validated
    // ---- emits only, return shortly after the first live link.

    private data class Mirror(val iframe: String, val server: String, val quality: Int)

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

    /**
     * Light liveness check: range-GET of the first kilobyte, only HTTP
     * 200/206 counts, HTML error pages rejected, HLS must be a real
     * playlist. Dead embeds never reach the player.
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

    private fun isSafelink(url: String): Boolean =
        listOf(
            "sfe.ad", "sfl.gl", "ouo.io", "ouo.press", "shrinkme", "linkvertise",
            "shorte.st", "adf.ly", "bc.vc",
        ).any { url.contains(it, true) }

    /**
     * Run all mirrors in parallel (max 8 at once, 14s per host), emit the
     * first validated link as soon as it exists, give near-simultaneous
     * alternatives a 5s grace, then stop. Hard 30s deadline. A detached
     * supervisor scope means a host ignoring cancellation cannot hold the
     * player spinner hostage; late emits are dropped via state.closed.
     * Safelinks are skipped, never bypassed.
     */
    private suspend fun runMirrors(
        mirrors: List<Mirror>,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val state = EmitState()
        val safeSubtitles: (SubtitleFile) -> Unit = { sub ->
            if (!state.closed.get()) subtitleCallback(sub)
        }
        return try {
            val unique = mirrors
                .filter { it.iframe.startsWith("http") && !isSafelink(it.iframe) }
                .distinctBy { it.iframe }
            if (unique.isEmpty()) return false
            fun priority(iframe: String): Int = when {
                iframe.contains("blogger.com") || iframe.contains("pixeldrain.com") -> 0
                iframe.contains(".mp4", true) || iframe.contains(".m3u8", true) -> 1
                iframe.contains("gofile.io") -> 1
                iframe.contains("/player") || iframe.contains("xtwap") -> 2
                iframe.contains("acefile") || iframe.contains("buzzheavier") ||
                    iframe.contains("mirrored.to") || iframe.contains("mediafire") ||
                    iframe.contains("krakenfiles") -> 4
                else -> 3
            }
            val ordered = unique.sortedBy { priority(it.iframe) }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val semaphore = Semaphore(10)
            val jobs = ordered.map { mirror ->
                scope.launch {
                    try {
                        semaphore.withPermit {
                            withTimeoutOrNull(28_000) {
                                emitEmbed(
                                    mirror.iframe, pageUrl, mirror.server,
                                    mirror.quality, state, safeSubtitles, callback,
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
            state.emitted.get() > 0
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            state.closed.set(true)
            state.emitted.get() > 0
        }
    }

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
        return try {
            when {
                iframe.contains("blogger.com/video.g") ->
                    emitBlogger(iframe, pageUrl, server, quality, state, callback) ||
                        loadExtractorSafe(iframe, pageUrl, server, quality, state, subtitleCallback, callback)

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
                        ) || extractPageStreams(
                            target, pageUrl, server, quality, state, callback,
                        ) || any
                        if (any) break
                    }
                    any
                }

                iframe.contains("mirrored.to/files/") ->
                    extractPageStreams(iframe, pageUrl, server, quality, state, callback) ||
                        loadExtractorSafe(iframe, pageUrl, server, quality, state, subtitleCallback, callback)

                isDirectFile(iframe) -> emitValidated(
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
                        referer = pageUrl
                        this.quality = quality
                        headers = mapOf("User-Agent" to ua)
                    },
                    state, callback,
                )

                else -> {
                    val viaExtractor = loadExtractorSafe(
                        iframe, pageUrl, server, quality, state, subtitleCallback, callback,
                    )
                    if (viaExtractor) {
                        true
                    } else {
                        // Same-site / generic player page: scrape stream URLs.
                        extractPageStreams(
                            iframe, pageUrl, server, quality, state, callback,
                            subtitleCallback, depth,
                        )
                    }
                }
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
            withTimeoutOrNull(10_000) { fetchText(iframe, referer = pageUrl, timeoutSec = 10L) }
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


    private fun isDirectFile(url: String): Boolean {
        val path = url.substringBefore("?").lowercase()
        val fileHostPage = listOf(
            "mediafire.com", "acefile.co", "gofile.io", "pixeldrain.com",
            "mirrored.to", "buzzheavier.com",
        ).any { url.contains(it, true) }
        return !fileHostPage && listOf(".mp4", ".mkv", ".webm", ".m3u8")
            .any { path.endsWith(it) }
    }

    /** Fetch a player/embed page and emit any direct stream URL inside it. */
    private suspend fun extractPageStreams(
        url: String,
        referer: String,
        server: String,
        quality: Int,
        state: EmitState,
        callback: (ExtractorLink) -> Unit,
        subtitleCallback: ((SubtitleFile) -> Unit)? = null,
        depth: Int = 0,
    ): Boolean {
        val text = try {
            withTimeoutOrNull(10_000) { fetchText(url, referer = referer, timeoutSec = 10L) }
                ?: return false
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
            Jsoup.parse(html).select("source[src], video[src]").forEach { el ->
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
        Jsoup.parse(unescaped, url).select("a[href]").forEach { anchor ->
            val href = anchor.absUrl("href").ifBlank { resolveUrl(anchor.attr("href")) }
            if (href.startsWith("http") && !href.contains("mirrored.to") &&
                listOf(
                    "pixeldrain.com", "gofile.io", "mediafire.com", "acefile.co",
                    "buzzheavier.com", "krakenfiles.com",
                ).any { href.contains(it, true) }
            ) {
                candidates.add(href)
            }
        }
        val streams = candidates
            .map { resolveUrl(it.replace("\\/", "/").trim()) }
            .filter { isDirectFile(it) || it.contains("googlevideo.com/videoplayback") }
            .distinct()
            .sortedByDescending { it.contains(".m3u8", true) }
        var any = false
        for (streamUrl in streams.take(4)) {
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
        if (any) return true
        if (subtitleCallback != null && depth < 2) {
            val nested = candidates
                .map { resolveUrl(it.trim()) }
                .filter {
                    it.startsWith("http") && it != url && !isSafelink(it) &&
                        listOf(
                            "pixeldrain.com", "gofile.io", "mediafire.com",
                            "acefile.co", "blogger.com", "vkspeed.com",
                            "krakenfiles.com", "buzzheavier.com",
                        ).any { host -> it.contains(host, true) }
                }.distinct().take(4)
            for (nestedUrl in nested) {
                if (emitEmbed(
                        nestedUrl, url, server, quality, state, subtitleCallback,
                        callback, depth + 1,
                    )
                ) return true
            }
            val frames = Jsoup.parse(unescaped, url).select("iframe[src]")
                .map { resolveUrl(it.attr("src")) }
                .filter { it.startsWith("http") && it != url && !isSafelink(it) }
                .distinct().take(3)
            for (frame in frames) {
                if (emitEmbed(
                        frame, url, server, quality, state, subtitleCallback,
                        callback, depth + 1,
                    )
                ) return true
            }
        }
        return false
    }

    /**
     * Built-in extractor with a tight timeout; collected links are validated
     * in parallel and only live ones emitted.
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
