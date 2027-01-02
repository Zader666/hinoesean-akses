package com.hinoesean.anoboy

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
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64

/**
 * Anoboy (anoboy.be) — WordPress streaming/download anime sub Indo.
 * Verified from the VM 2027-01-02: cards are `a.abch-card` (episode cards
 * link to `/<slug>-episode-N-subtitle-indonesia/`, series cards to
 * `/anime/<slug>/`), detail pages list episodes as cards in
 * `.abseries-grid`, and episode pages carry a Blogger player iframe plus
 * `.abep-download-row` download hosts per quality (AceFile / GoFile /
 * Buzzheavier / PixelDrain / Mirrored). PixelDrain files sampled are real
 * video/mp4 per episode, so playback should work directly.
 */
class AnoboyProvider : MainAPI() {
    override var mainUrl = "https://anoboy.be"
    override var name = "Anoboy"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    override val mainPage = mainPageOf("home" to "Beranda")

    private val ua =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val shortenerHosts = listOf(
        "s.id", "mir.cr", "short.ink", "t2m.io", "sfl.gl", "sfe.ad", "pndk.to",
        "ouo.io", "linkvertise", "adf.ly", "bit.ly",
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
        .replace(Regex("(?i)Selesai$"), "")
        .trim()

    private fun cardFrom(anchor: Element): SearchResponse? {
        val href = resolveUrl(anchor.attr("href"))
        if (!href.startsWith(mainUrl)) return null
        val path = href.removePrefix(mainUrl).trim('/')
        if (path.isEmpty()) return null
        val isSeries = path.startsWith("anime/") && path.removePrefix("anime/")
            .let { it.isNotEmpty() && !it.contains('/') }
        val isEpisode = !path.contains('/') &&
            (path.contains("episode") || path.endsWith("subtitle-indonesia"))
        if (!isSeries && !isEpisode) return null
        val title = cleanTitle(
            anchor.select("h3").firstOrNull()?.text()?.trim().orEmpty()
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
        val isMovie = title.contains("Movie", true)
        return if (isMovie) {
            newMovieSearchResponse(title, href, TvType.AnimeMovie) { posterUrl = poster }
        } else {
            newAnimeSearchResponse(title, href, TvType.Anime) { posterUrl = poster }
        }
    }

    private fun cardsIn(root: Element): List<SearchResponse> {
        val seen = mutableSetOf<String>()
        return root.select("a.abch-card").mapNotNull { cardFrom(it) }
            .filter { seen.add(it.url) }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)
        // Home sections only carry a handful of cards; the site's view
        // pages (?abch_view=latest/movie/ongoing/live-action) list ~50
        // cards each (verified 2027-01-02), so sections are filled from
        // those. View pagination returns page 1 again, so no page 2.
        val docs = supervisorScope {
            listOf("", "?abch_view=latest", "?abch_view=movie", "?abch_view=ongoing", "?abch_view=live-action")
                .map { suffix ->
                    async {
                        try {
                            fetch("$mainUrl/$suffix")
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            null
                        }
                    }
                }.awaitAll()
        }
        val home = docs[0]
        val sectionNames = listOf(
            "Episode Terbaru", "Movie", "Live Action", "Baru ditambahkan",
        )
        val bySection = linkedMapOf<String, MutableList<SearchResponse>>()
        fun addCards(section: String, cards: List<SearchResponse>) {
            val list = bySection.getOrPut(section) { mutableListOf() }
            for (card in cards) {
                if (list.none { it.url == card.url }) list.add(card)
            }
        }
        if (home != null) {
            var current: String? = "Episode Terbaru"
            for (element in home.select("h2, a.abch-card")) {
                if (element.tagName() == "h2") {
                    val text = element.text().replace("✚", "").trim()
                    current = sectionNames.firstOrNull { text.equals(it, true) }
                    continue
                }
                val section = current ?: continue
                val card = cardFrom(element) ?: continue
                addCards(section, listOf(card))
            }
        }
        docs[1]?.let { addCards("Episode Terbaru", cardsIn(it.body())) }
        docs[2]?.let { addCards("Movie", cardsIn(it.body())) }
        docs[4]?.let { addCards("Live Action", cardsIn(it.body())) }
        docs[3]?.let { addCards("Baru ditambahkan", cardsIn(it.body())) }
        docs[1]?.let { addCards("Baru ditambahkan", cardsIn(it.body())) }
        val lists = sectionNames.mapNotNull { sectionName ->
            val cards = bySection[sectionName].orEmpty().take(50)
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
        var seriesUrl = url
        // Episode URL (from latest-episode cards): the first /anime/ link on
        // the page is a nav link (One Piece), so derive the series slug from
        // the episode slug, else use the "Semua Episode" (.abep-all) link.
        if (!url.contains("/anime/")) {
            val slug = url.trimEnd('/').substringAfterLast('/')
            val base = slug
                .replace(Regex("(?i)-episode-\\d+.*$"), "")
                .replace(Regex("(?i)-part-\\d+.*$"), "")
                .replace(Regex("(?i)-subtitle-indonesia$"), "")
            val candidates = listOf("$mainUrl/anime/$base/") +
                doc.select("a.abep-all[href]").map { resolveUrl(it.attr("href")) }
            for (candidate in candidates.distinct()) {
                if (!candidate.contains("/anime/")) continue
                try {
                    val candidateDoc = fetch(candidate)
                    if (candidateDoc.select(".abseries-grid").isNotEmpty()) {
                        doc = candidateDoc
                        seriesUrl = candidate
                        break
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                }
            }
        }
        val rawTitle = doc.select("h1").firstOrNull()?.text()?.trim().orEmpty()
        if (rawTitle.isEmpty()) return null
        val title = cleanTitle(rawTitle)
        var poster: String? =
            doc.select("meta[property=og:image]").firstOrNull()?.attr("content")
                ?.takeIf { it.startsWith("http") }
                ?: doc.select(".abseries-information img[src], .abep-information img[src]")
                    .firstOrNull()?.attr("src")?.takeIf { it.startsWith("http") }
        val info = doc.select(".abseries-information, .abep-information").firstOrNull()
        val plot: String? = info?.select("p")
            ?.map { it.text().trim() }
            ?.filter { it.length > 40 && !it.startsWith(title) }
            ?.take(3)?.joinToString("\n\n")?.takeIf { it.isNotBlank() }
            ?: doc.select("meta[name=description]").firstOrNull()?.attr("content")
                ?.takeIf { it.isNotBlank() }
        val tags: List<String> = doc.select("a[href*=/genres/]")
            .map { it.text().trim() }.filter { it.isNotEmpty() }.distinct().take(12)

        fun episodesIn(pageDoc: Document): List<Triple<Int, String, String>> =
            pageDoc.select(".abseries-grid a.abch-card[href]").mapNotNull { anchor ->
                val epUrl = resolveUrl(anchor.attr("href"))
                if (!epUrl.startsWith(mainUrl)) return@mapNotNull null
                val label = anchor.attr("title").ifBlank { anchor.text() }
                val num = Regex("(?i)episode[- ]0*(\\d+)")
                    .find(label + " " + epUrl)
                    ?.groupValues?.get(1)?.toIntOrNull() ?: 1
                val part = Regex("(?i)part[- ]0*(\\d+)").find(label + " " + epUrl)
                    ?.groupValues?.get(1)?.toIntOrNull()
                val epName = if (part != null) "Part $part" else "Episode $num"
                Triple(num, epUrl, epName)
            }
        var episodes = episodesIn(doc)
        // Long series paginate episodes via ?episode_page=N (One Piece).
        if (doc.select("a[href*=episode_page=]").isNotEmpty() && seriesUrl.contains("/anime/")) {
            val extra = supervisorScope {
                (2..30).map { pageNum ->
                    async {
                        try {
                            episodesIn(fetch("$seriesUrl?episode_page=$pageNum"))
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            emptyList()
                        }
                    }
                }.awaitAll().flatten()
            }
            episodes = episodes + extra
        }
        // Fallback: some series pages (e.g. live action) render an empty
        // .abseries-grid even when episode posts exist; collect episode
        // cards anywhere on the page, then via site search by title,
        // keeping only slugs that start with the series slug.
        if (episodes.isEmpty()) {
            val seriesSlug = seriesUrl.trimEnd('/').substringAfterLast('/')
            fun matching(pageDoc: Document): List<Triple<Int, String, String>> =
                pageDoc.select("a.abch-card[href]").mapNotNull { anchor ->
                    val epUrl = resolveUrl(anchor.attr("href"))
                    val epSlug = epUrl.trimEnd('/').substringAfterLast('/')
                    if (!epUrl.startsWith(mainUrl) || epUrl.contains("/anime/")) {
                        return@mapNotNull null
                    }
                    if (!epSlug.startsWith(seriesSlug)) return@mapNotNull null
                    val num = Regex("(?i)episode[- ]0*(\\d+)")
                        .find(epSlug)?.groupValues?.get(1)?.toIntOrNull() ?: 1
                    Triple(num, epUrl, "Episode $num")
                }
            episodes = matching(doc)
            if (episodes.isEmpty()) {
                try {
                    episodes = matching(
                        fetch("$mainUrl/?s=${URLEncoder.encode(title, "UTF-8")}")
                    )
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                }
            }
        }
        episodes = episodes.distinctBy { it.second }
            .sortedWith(compareBy({ it.first }, { it.third }))

        if (poster == null && episodes.isNotEmpty()) {
            poster = try {
                fetch(episodes.first().second)
                    .select("meta[property=og:image]").firstOrNull()?.attr("content")
                    ?.takeIf { it.startsWith("http") }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                null
            }
        }

        val statusText = info?.text().orEmpty()
        val isMovie = title.contains("Movie", true) ||
            (episodes.size <= 1 && statusText.contains("Durasi") &&
                !statusText.contains("Ongoing", true) &&
                episodes.firstOrNull()?.third == "Episode 1" &&
                !seriesUrl.contains("/anime/"))
        return if (isMovie && episodes.size <= 1) {
            val data = episodes.firstOrNull()?.second ?: url
            newMovieLoadResponse(title, url, TvType.AnimeMovie, data) {
                posterUrl = poster
                this.plot = plot
                this.tags = tags
            }
        } else {
            newTvSeriesLoadResponse(
                title, url, TvType.Anime,
                episodes.map { (num, epUrl, epName) ->
                    newEpisode(epUrl) {
                        episode = num
                        name = epName
                    }
                },
            ) {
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
        val doc = try {
            withTimeoutOrNull(20_000) { fetch(data) } ?: return false
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return false
        }
        data class Job(val href: String, val label: String, val quality: Int)
        val jobs = mutableListOf<Job>()
        val seenHref = mutableSetOf<String>()
        fun addJob(href: String, label: String, quality: Int) {
            if (!href.startsWith("http") || href.startsWith(mainUrl)) return
            if (shortenerHosts.any { href.contains(it, true) }) return
            if (seenHref.add(href)) jobs.add(Job(href, label, quality))
        }
        // Player iframe (Blogger; src may be lazy in data-litespeed-src).
        for (iframe in doc.select("iframe")) {
            val src = listOf("data-litespeed-src", "data-src", "src")
                .firstNotNullOfOrNull { attr ->
                    iframe.attr(attr).takeIf { it.startsWith("http") }
                } ?: continue
            addJob(resolveUrl(src), "Streaming", Qualities.Unknown.value)
        }
        // Alternative servers live in a select.mirror dropdown whose option
        // values are base64-encoded iframe HTML (verified 2027-01-02 on
        // movie pages: HD-1/HD-2/Video). v3 never read them, so movies
        // whose main embed was challenged/dead had no fallback server.
        for (option in doc.select("select.mirror option[value]")) {
            val label = option.text().trim()
            if (label.isBlank() || label.contains("Select", true)) continue
            var decoded = option.attr("value").trim()
            repeat(2) {
                if (decoded.contains("http")) return@repeat
                decoded = try {
                    decodeBase64Loose(decoded)
                } catch (e: Exception) {
                    return@repeat
                }
            }
            val urls = Regex("""https?://[^\s"'<>\\]+""")
                .findAll(decoded.replace("&amp;", "&"))
                .map { it.value.trimEnd('"', '\'', ')') }
                .distinct().toList()
            for (mirrorUrl in urls) {
                addJob(resolveUrl(mirrorUrl), label, Qualities.Unknown.value)
            }
        }
        // Download block (.abep-downloads) + hosts per quality row.
        for (anchor in doc.select(".abep-downloads a[href], .abep-download a[href]")) {
            addJob(resolveUrl(anchor.attr("href")), "Download", Qualities.Unknown.value)
        }
        for (row in doc.select(".abep-download-row")) {
            val qualityText = row.select("strong").firstOrNull()?.text().orEmpty()
            val quality = getQualityFromName(qualityText)
            for (anchor in row.select("a[href]")) {
                val host = anchor.text().trim().ifBlank { "Link" }
                addJob(
                    resolveUrl(anchor.attr("href")),
                    "$qualityText $host".trim(),
                    quality,
                )
            }
        }
        if (jobs.isEmpty()) return false
        jobs.sortBy { job ->
            when {
                job.href.contains("pixeldrain.com") -> 0
                job.href.contains("gofile.io") -> 1
                job.href.contains("abyssplayer.com") ||
                    job.href.contains("hydrax") -> 2
                job.href.contains("blogger.com") -> 3
                // Challenged/JS-driven embeds last; they are skipped
                // cleanly when they refuse, never bypassed.
                job.href.contains("upbolt") || job.href.contains("filedon") -> 5
                else -> 4
            }
        }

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
                                    job.href, job.label, job.quality, data,
                                    subtitleCallback,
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
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        emit: (ExtractorLink) -> Boolean,
    ): Boolean {
        Regex("pixeldrain\\.com/(?:u|api/file)/([A-Za-z0-9]+)").find(href)?.let { match ->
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
        if (href.contains("gofile.io/d/")) {
            if (emitGoFile(href, label, emit)) return true
        }
        if (href.contains("blogger.com/video.g")) {
            if (emitBlogger(href, label, quality, emit)) return true
        }
        // Abyss/Hydrax embeds (movie server on Anoboy) need the dedicated
        // extractor ported from Lk21; built-ins return nothing for them.
        val host = runCatching { java.net.URI(href).host.orEmpty() }.getOrDefault("")
        if (AbyssPlayer.isAbyssHost(host)) {
            val ok = try {
                withTimeoutOrNull(25_000) {
                    AbyssPlayer.extract(label, href, pageUrl, subtitleCallback) { emit(it) }
                } ?: false
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                false
            }
            if (ok) return true
        }
        // Generic embed scrape (upbolt / turbovidhls / filedon / ...):
        // fetch the embed page and lift direct HLS/mp4 URLs out of it.
        if (emitEmbedScrape(href, label, quality, pageUrl, emit)) return true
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
        // AceFile / Buzzheavier / Mirrored / ... via built-in extractors.
        return try {
            withTimeoutOrNull(20_000) {
                loadExtractor(href, pageUrl, subtitleCallback) { emit(it) }
            } ?: false
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            false
        }
    }

    private suspend fun emitEmbedScrape(
        embed: String,
        label: String,
        quality: Int,
        pageUrl: String,
        emit: (ExtractorLink) -> Boolean,
    ): Boolean {
        if (embed.contains("pixeldrain.com") || embed.contains("gofile.io")) return false
        val text = try {
            withTimeoutOrNull(12_000) {
                app.get(
                    embed,
                    headers = mapOf("User-Agent" to ua, "Referer" to pageUrl),
                    timeout = 12L,
                ).text
            } ?: return false
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return false
        }
        if (text.contains("Just a moment") || text.contains("cf-challenge")) return false
        val unescaped = text.replace("\\/", "/").replace("&amp;", "&")
        val urls = Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
            .findAll(unescaped).map { it.value }.distinct().take(6).toList()
        var any = false
        for (streamUrl in urls) {
            val emitted = emit(
                newExtractorLink(
                    source = name,
                    name = "$label Embed",
                    url = streamUrl,
                    type = if (streamUrl.contains(".m3u8")) {
                        ExtractorLinkType.M3U8
                    } else {
                        ExtractorLinkType.VIDEO
                    },
                ) {
                    this.quality = quality
                    referer = embed
                    headers = mapOf("User-Agent" to ua, "Referer" to embed)
                }
            )
            any = emitted || any
        }
        return any
    }

    /**
     * Own Blogger extractor (same approach as Kusonime, verified there
     * 2027-01-02): video.g pages embed googlevideo videoplayback URLs
     * escaped as unicode equals/ampersand; itag 18=360p / 22=720p.
     */
    private suspend fun emitBlogger(
        embed: String,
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
     * GoFile public folder -> direct video file links via the guest flow
     * the web client uses (same as Alqanime, verified 2027-01-02).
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

    private fun decodeBase64Loose(raw: String): String {
        val cleaned = try {
            URLDecoder.decode(raw.trim(), "UTF-8")
        } catch (e: Exception) {
            raw.trim()
        }.replace('-', '+').replace('_', '/')
        val padded = cleaned + "=".repeat((4 - cleaned.length % 4) % 4)
        return String(Base64.getDecoder().decode(padded), Charsets.UTF_8)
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
