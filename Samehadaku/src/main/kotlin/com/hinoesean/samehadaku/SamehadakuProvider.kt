package com.hinoesean.samehadaku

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
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Samehadaku (samehadaku.casa) - anime sub Indo, WordPress.
 * Home: Latest Episode (div.post-show li, series link /anime/<slug>/),
 * Top 10 minggu ini (div.topten-animesu a.series), Anime Terbaru
 * (post-show cards). /anime-movie/ itself renders the home widgets
 * (Latest Episode, not movies), so Anime Movie uses the site's own
 * Daftar Anime filter (?type=Movie&order=update, animposx cards).
 * Search: ?s= floods page 1 with episode posts (e.g. "naruto" has no
 * /anime/ card at all), so search uses Daftar Anime ?title= filter,
 * falling back to ?s= cards when that returns nothing.
 * Detail: og: meta, main-card genre links, episode list rows whose
 * number anchor links the episode post (covers Movie/Special posts
 * without "-episode-N" in the slug).
 * Episode page: player servers in div.east_player_option[data-embed]
 * (sametv.online embed whose page carries a sources JSON with HLS
 * master.m3u8), plus download host links per resolution.
 * Captcha hosts are skipped, never bypassed.
 */
class SamehadakuProvider : MainAPI() {
    override var mainUrl = "https://samehadaku" + ".casa"
    override var name = "Samehadaku"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    override val mainPage = mainPageOf(
        "home" to "Beranda",
        "$mainUrl/anime-terbaru/page/" to "Anime Terbaru",
        "movie" to "Anime Movie",
    )

    private val ua =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val captchaHosts = listOf("cast", "byse", "mega" + ".nz", "megaup")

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

    private fun posterOf(scope: Element): String? =
        scope.select("img").firstOrNull()?.let { img ->
            listOf("src", "data-src", "data-lazy-src")
                .firstNotNullOfOrNull { attr ->
                    img.attr(attr).takeIf { v -> v.startsWith("http") }
                }
        }

    private fun postShowCards(doc: Document): List<SearchResponse> =
        doc.select("div.post-show li").mapNotNull { li ->
            val anchor = li.select("h2.entry-title a[href], a[href*=/anime/]")
                .firstOrNull() ?: return@mapNotNull null
            val href = resolveUrl(anchor.attr("href"))
            if (!href.contains("/anime/")) return@mapNotNull null
            val title = anchor.attr("title").trim().ifBlank { anchor.text().trim() }
            if (title.length < 2) return@mapNotNull null
            newAnimeSearchResponse(title, href, TvType.Anime) {
                posterUrl = posterOf(li)
            }
        }.distinctBy { it.url }

    private fun animposxCards(doc: Document, type: TvType): List<SearchResponse> =
        doc.select("article.animposx, div.animposx").mapNotNull { card ->
            val anchor = card.select("a[href]").firstOrNull() ?: return@mapNotNull null
            val href = resolveUrl(anchor.attr("href"))
            if (!href.contains("/anime/")) return@mapNotNull null
            val title = anchor.attr("title").trim()
                .ifBlank { card.select("h2").firstOrNull()?.text()?.trim().orEmpty() }
            if (title.length < 2) return@mapNotNull null
            newAnimeSearchResponse(title, href, type) {
                posterUrl = posterOf(card)
            }
        }.distinctBy { it.url }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data == "movie") {
            val path = if (page > 1) "page/$page/" else ""
            val doc = fetch("$mainUrl/daftar-anime-2/${path}?type=Movie&order=update")
            val cards = animposxCards(doc, TvType.AnimeMovie)
            return newHomePageResponse(
                if (cards.isEmpty()) emptyList()
                else listOf(HomePageList(request.name, cards)),
                hasNext = cards.isNotEmpty(),
            )
        }
        if (request.data == "home") {
            if (page > 1) {
                val doc = fetch("$mainUrl/anime-terbaru/page/$page/")
                val cards = postShowCards(doc)
                return newHomePageResponse(
                    if (cards.isEmpty()) emptyList()
                    else listOf(HomePageList("Anime Terbaru", cards)),
                    hasNext = cards.isNotEmpty(),
                )
            }
            val doc = fetch("$mainUrl/")
            val lists = mutableListOf<HomePageList>()
            val latest = postShowCards(doc)
            if (latest.isNotEmpty()) lists.add(HomePageList("Latest Episode", latest))
            val top10 = doc.select("div.topten-animesu li a.series[href]").mapNotNull { a ->
                val href = resolveUrl(a.attr("href"))
                if (!href.contains("/anime/")) return@mapNotNull null
                val title = a.attr("title").trim()
                if (title.length < 2) return@mapNotNull null
                newAnimeSearchResponse(title, href, TvType.Anime) {
                    posterUrl = posterOf(a)
                }
            }.distinctBy { it.url }
            if (top10.isNotEmpty()) lists.add(HomePageList("Top 10 Minggu Ini", top10))
            return newHomePageResponse(lists, hasNext = true)
        }
        val doc = fetch(request.data + page + "/")
        val cards = postShowCards(doc)
        return newHomePageResponse(
            if (cards.isEmpty()) emptyList()
            else listOf(HomePageList(request.name, cards)),
            hasNext = cards.isNotEmpty(),
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(q, "UTF-8")
        val catalog = animposxCards(
            fetch("$mainUrl/daftar-anime-2/?title=$encoded"), TvType.Anime,
        )
        if (catalog.isNotEmpty()) return catalog
        return animposxCards(fetch("$mainUrl/?s=$encoded"), TvType.Anime)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val doc = fetch(url)
        val title = doc.select("meta[property=og:title]").firstOrNull()
            ?.attr("content")?.replace(Regex("(?i)\\s*subtitle indonesia.*$"), "")
            ?.trim()?.ifBlank { null }
            ?: doc.select("h1").firstOrNull()?.text()?.trim()
            ?: return null
        val poster = doc.select("meta[property=og:image]").firstOrNull()
            ?.attr("content")?.takeIf { it.startsWith("http") }
        val plot = doc.select("meta[property=og:description]").firstOrNull()
            ?.attr("content")?.trim()?.takeIf { it.isNotBlank() }
        // Recommendation/sidebar cards also carry /genre/ links; only the
        // main info card's genres belong to this title.
        val tags = doc.select("a[href*=/genre/]")
            .filter { anchor ->
                anchor.parents().none {
                    it.hasClass("stooltip") || it.hasClass("widgetseries")
                }
            }
            .map { it.text().trim() }.filter { it.isNotEmpty() }.distinct()

        // Episode list rows: a bare-number anchor linking the episode
        // post. This also covers Movie/Special posts whose slug has no
        // "-episode-N" (e.g. chainsaw-man-reze-hen-movie).
        var episodes = doc.select("a[href]").mapNotNull { anchor ->
            val epNum = anchor.text().trim().toIntOrNull() ?: return@mapNotNull null
            val href = resolveUrl(anchor.attr("href"))
            if (!href.startsWith(mainUrl) || href.contains("/anime/") ||
                href.contains("/batch/")
            ) return@mapNotNull null
            newEpisode(href) {
                episode = epNum
                name = "Episode $epNum"
            }
        }.distinctBy { it.data }.sortedBy { it.episode ?: 0 }
        if (episodes.isEmpty()) {
            episodes = doc.select("a[href]").mapNotNull { anchor ->
                val href = resolveUrl(anchor.attr("href"))
                if (!href.startsWith(mainUrl) || href.contains("/anime/") ||
                    href.contains("/batch/")
                ) return@mapNotNull null
                val epNum = Regex("(?i)-episode-0*(\\d+)").find(href)
                    ?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
                newEpisode(href) {
                    episode = epNum
                    name = "Episode $epNum"
                }
            }.distinctBy { it.data }.sortedBy { it.episode ?: 0 }
        }

        val type = if (Regex("(?i)\\bType\\s+Movie\\b").containsMatchIn(doc.text()) ||
            (title.contains("Movie", true) && episodes.size <= 1)
        ) {
            TvType.AnimeMovie
        } else {
            TvType.Anime
        }
        val finalEpisodes = episodes.ifEmpty {
            listOf(newEpisode(url) { name = title })
        }
        return newTvSeriesLoadResponse(title, url, type, finalEpisodes) {
            posterUrl = poster
            this.plot = plot
            this.tags = tags
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val doc = fetch(data)
        val seen = mutableSetOf<String>()
        val embeds = mutableListOf<Pair<String, String>>()
        for (server in doc.select("div.east_player_option[data-embed]")) {
            val src = Regex("""src="([^"]+)"""").find(server.attr("data-embed"))
                ?.groupValues?.get(1)?.let { resolveUrl(it) } ?: continue
            if (src.isBlank() || !seen.add(src)) continue
            val label = server.select("span").firstOrNull()?.text()?.trim().orEmpty()
            embeds.add(src to label)
        }
        for (iframe in doc.select("iframe[src]")) {
            val src = resolveUrl(iframe.attr("src"))
            if (src.isBlank() || src.startsWith(mainUrl) || !seen.add(src)) continue
            embeds.add(src to "")
        }

        // Phase 1: streaming servers only, in parallel. Download links
        // (1080p MKV/x265) must not compete: the player picks the
        // highest quality and bounces on MKV/HEVC (Oploverz lesson).
        val streamLinks = coroutineScope {
            embeds.map { (src, label) ->
                async {
                    withTimeoutOrNull(12_000) {
                        runCatching { collectEmbed(src, data, label, subtitleCallback) }
                            .getOrDefault(emptyList())
                    } ?: emptyList()
                }
            }.flatMap { it.await() }
        }
        val healthy = sortHealthy(streamLinks)
        if (healthy.isNotEmpty()) {
            healthy.forEach(callback)
            return true
        }

        // Phase 2: downloads only when no stream is valid.
        // MP4 before MKV; MKV is last-resort fallback.
        val downloads = mutableListOf<Triple<String, String, Int>>() // url, host, quality
        for (anchor in doc.select("a[href]")) {
            val href = resolveUrl(anchor.attr("href"))
            if (!href.startsWith("http") || href.startsWith(mainUrl)) continue
            val host = listOf(
                "pixeldrain" + ".com", "acefile" + ".co", "mediafire" + ".com",
                "gofile" + ".io", "drive.google" + ".com",
            ).firstOrNull { href.contains(it) } ?: continue
            if (captchaHosts.any { href.contains(it, true) }) continue
            if (href.contains(".rar", true)) continue
            if (!seen.add(href)) continue
            val context = anchor.parents().firstOrNull { it.tagName() == "li" }
                ?.text().orEmpty() + " " + anchor.attr("href")
            val quality = Regex("(360|480|720|1080)p").find(context)
                ?.groupValues?.get(1)?.toIntOrNull() ?: Qualities.Unknown.value
            var target = href
            if (host.startsWith("acefile")) {
                Regex("(?:/f/|/file/)(\\w+)").find(href)?.let {
                    target = "https://acefile" + ".co/player/${it.groupValues[1]}"
                }
            }
            downloads.add(Triple(target, host, quality))
        }
        val collected = coroutineScope {
            downloads.map { (url, _, quality) ->
                async {
                    withTimeoutOrNull(12_000) {
                        runCatching { collectLink(url, data, quality, subtitleCallback) }
                            .getOrDefault(emptyList())
                    } ?: emptyList()
                }
            }.flatMap { it.await() }
        }
        val sorted = sortHealthy(collected)
        // If any MP4/HLS exists, drop MKV entirely so it cannot win.
        val nonMkv = sorted.filterNot { it.url.contains(".mkv", true) }
        val finalLinks = nonMkv.ifEmpty { sorted }
        finalLinks.forEach(callback)
        return finalLinks.isNotEmpty()
    }

    /** HLS/MP4 first, MKV last; dedupe by URL. */
    private fun sortHealthy(links: List<ExtractorLink>): List<ExtractorLink> =
        links.distinctBy { it.url }.sortedWith(
            compareBy<ExtractorLink> {
                when {
                    it.url.contains(".mkv", true) -> 2
                    it.type == ExtractorLinkType.M3U8 -> 0
                    else -> 1
                }
            }.thenByDescending { it.quality }
        )

    private suspend fun collectEmbed(
        src: String,
        referer: String,
        label: String,
        subtitleCallback: (SubtitleFile) -> Unit,
    ): List<ExtractorLink> {
        if (captchaHosts.any { src.contains(it, true) }) return emptyList()
        if (src.contains("sametv")) {
            val html = runCatching {
                app.get(src, headers = mapOf("User-Agent" to ua, "Referer" to referer)).text
            }.getOrNull()
            if (html != null) {
                val origin = Regex("""^(https?://[^/]+)""").find(src)
                    ?.groupValues?.get(1).orEmpty()
                val all = Regex("""\\?/api\\?/v1\\?/media\\?/[^"\\]+(?:master\.m3u8|file\.mp4)""")
                    .findAll(html.replace("\\/", "/"))
                    .map { origin + it.value }.distinct().toList()
                val urls = all.filter { it.endsWith("/cmaf/master.m3u8") }
                    .ifEmpty { all.filter { it.contains("master.m3u8") }.take(1) }
                val out = mutableListOf<ExtractorLink>()
                for (streamUrl in urls) {
                    // sametv CDN only accepts the samehadaku page as
                    // Referer; the embed URL itself gets 403 (verified),
                    // which made the player bounce to MKV downloads.
                    val ok = runCatching {
                        val text = app.get(
                            streamUrl,
                            headers = mapOf(
                                "User-Agent" to ua, "Referer" to referer,
                                "Accept" to "*/*",
                            ),
                        ).text
                        text.contains("#EXTM3U")
                    }.getOrDefault(false)
                    if (!ok) continue
                    out.add(
                        newExtractorLink(
                            source = name,
                            name = if (label.isBlank()) "$name HLS" else "$name $label",
                            url = streamUrl,
                            type = ExtractorLinkType.M3U8,
                        ) {
                            this.referer = referer
                            this.quality = Qualities.P1080.value
                            // CDN 403s without Accept: */* (verified).
                            headers = mapOf("User-Agent" to ua, "Accept" to "*/*")
                        }
                    )
                }
                if (out.isNotEmpty()) return out
            }
        }
        return collectLink(src, referer, Qualities.Unknown.value, subtitleCallback)
    }

    private suspend fun collectLink(
        url: String,
        referer: String,
        quality: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
    ): List<ExtractorLink> {
        if (captchaHosts.any { url.contains(it, true) }) return emptyList()
        Regex("pixeldrain" + "\\.com/(?:u|api/file)/([A-Za-z0-9]+)").find(url)?.let { match ->
            val id = match.groupValues[1]
            // Validate alive + learn real container from info API;
            // dead files must not be emitted.
            val info = runCatching {
                app.get(
                    "https://pixeldrain" + ".com/api/file/$id/info",
                    headers = mapOf("User-Agent" to ua),
                ).text
            }.getOrNull() ?: return emptyList()
            if (!info.contains("\"success\":true")) return emptyList()
            val fileName = Regex("\"name\"\\s*:\\s*\"([^\"]+)\"").find(info)
                ?.groupValues?.get(1).orEmpty()
            val isMkv = fileName.endsWith(".mkv", true)
            val q = Regex("(360|480|720|1080)p").find(fileName)
                ?.groupValues?.get(1)?.toIntOrNull() ?: quality
            return listOf(
                newExtractorLink(
                    source = name,
                    name = if (isMkv) "PixelDrain MKV" else "PixelDrain",
                    // Keep .mkv marker in URL so sorting/filtering works.
                    url = "https://pixeldrain" + ".com/api/file/$id?download" +
                        if (isMkv) "&file=.mkv" else "",
                    type = ExtractorLinkType.VIDEO,
                ) {
                    this.quality = q
                    headers = mapOf("User-Agent" to ua)
                }
            )
        }
        if (url.contains(".mp4", true) || url.contains(".mkv", true) ||
            url.contains(".m3u8", true)
        ) {
            return listOf(
                newExtractorLink(
                    source = name,
                    name = name,
                    url = url,
                    type = if (url.contains(".m3u8", true)) {
                        ExtractorLinkType.M3U8
                    } else {
                        ExtractorLinkType.VIDEO
                    },
                ) {
                    this.referer = referer
                    this.quality = quality
                    headers = mapOf("User-Agent" to ua)
                }
            )
        }
        val collected = mutableListOf<ExtractorLink>()
        loadExtractor(url, referer, subtitleCallback) { link -> collected.add(link) }
        return collected.map { link ->
            newExtractorLink(link.source, link.name, link.url, link.type) {
                this.referer = link.referer
                this.quality = if (quality != Qualities.Unknown.value) {
                    quality
                } else {
                    link.quality
                }
                this.headers = link.headers
                this.extractorData = link.extractorData
            }
        }
    }
}
