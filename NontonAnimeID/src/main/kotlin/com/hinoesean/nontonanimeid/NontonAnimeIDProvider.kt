package com.hinoesean.nontonanimeid

import android.util.Base64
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
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * NontonAnimeID (s13.nontonanimeid.boats) - anime sub Indo, WordPress.
 * The site answers this VM with a Cloudflare challenge, so the markup
 * below follows the structure used by the active public provider for
 * this domain, rewritten here: listing /anime/?sort=..&status=..&type=..
 * with article.animeseries cards, search ?s=, detail h1.entry-title
 * with .episode-list-items a.episode-item episodes, episode page
 * .serverplayer[data-post][data-type][data-nume] resolved through
 * wp-admin/admin-ajax.php action=player_ajax with the nonce from the
 * ajax_video script config, plus .listlink download anchors.
 * Captcha hosts are skipped, never bypassed.
 */
class NontonAnimeIDProvider : MainAPI() {
    override var mainUrl = "https://s13.nontonanimeid" + ".boats"
    override var name = "NontonAnimeID"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    override val mainPage = mainPageOf(
        "$mainUrl/anime/?mode=&sort=series_tahun_newest&status=Currently+Airing&type=" to "Ongoing Anime",
        "$mainUrl/anime/?mode=&sort=series_tahun_newest&status=Finished+Airing&type=" to "Complete Anime",
        "$mainUrl/anime/?mode=&sort=series_popularity&status=&type=" to "Most Popular",
        "$mainUrl/anime/?mode=&sort=series_skor&status=&type=" to "Top Rating",
        "$mainUrl/anime/?mode=&sort=series_tahun_newest&status=&type=Movie" to "Movie",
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
            listOf("data-src", "data-lazy-src", "src")
                .firstNotNullOfOrNull { attr ->
                    img.attr(attr).takeIf { v -> v.startsWith("http") }
                }
                ?: img.attr("srcset").substringBefore(" ")
                    .takeIf { it.startsWith("http") }
        }

    private fun Element.toCard(): SearchResponse? {
        val anchor = if (tagName() == "a") this
            else select("a[href]").firstOrNull() ?: return null
        val href = resolveUrl(anchor.attr("href"))
        if (!href.startsWith("http")) return null
        val title = select("h3.title span, .title span, .as-anime-title, h2, h3")
            .firstOrNull()?.text()?.trim()?.ifBlank { null }
            ?: select("img").firstOrNull()?.attr("alt")?.trim()?.ifBlank { null }
            ?: anchor.attr("title").trim()
        if (title.length < 2) return null
        return newAnimeSearchResponse(title, href, TvType.Anime) {
            posterUrl = posterOf(this@toCard)
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val pageUrl = if (page == 1) request.data
            else request.data.replaceFirst("?", "page/$page/?")
        val doc = fetch(pageUrl)
        val cards = doc.select("article.animeseries, .animeseries, a.as-anime-card")
            .mapNotNull { it.toCard() }.distinctBy { it.url }
        return newHomePageResponse(
            if (cards.isEmpty()) emptyList()
            else listOf(HomePageList(request.name, cards)),
            hasNext = cards.isNotEmpty(),
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val doc = fetch("$mainUrl/?s=${URLEncoder.encode(q, "UTF-8")}")
        return doc.select("article.animeseries, .animeseries, .result > ul > li")
            .mapNotNull { it.toCard() }.distinctBy { it.url }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val seriesUrl = if (url.contains("/anime/")) url else {
            fetch(url).select("div.nvs.nvsc a").firstOrNull()
                ?.attr("href")?.let { resolveUrl(it) } ?: url
        }
        val doc = fetch(seriesUrl)
        val title = doc.select("h1.entry-title").firstOrNull()?.text()
            ?.replace(Regex("(?i)^Nonton\\s+"), "")
            ?.replace(Regex("(?i)\\s+Sub\\s+Indo$"), "")
            ?.trim()?.ifBlank { null }
            ?: doc.select("meta[property=og:title]").firstOrNull()
                ?.attr("content")?.trim()?.ifBlank { null }
            ?: return null
        val poster = doc.select(".anime-card__sidebar img, .poster > img, .thumb > img")
            .firstOrNull()?.let { posterOf(it.parent() ?: it) }
            ?: doc.select("meta[property=og:image]").firstOrNull()
                ?.attr("content")?.takeIf { it.startsWith("http") }
        val plot = doc.select(".synopsis-prose > p, .entry-content.seriesdesc > p, .desc > p")
            .map { it.text().trim() }.filter { it.isNotEmpty() }
            .joinToString("\n\n").takeIf { it.isNotBlank() }
        val tags = doc.select(".anime-card__genres .genre-tag, .tagline > a, .genxed a")
            .map { it.text().trim() }.filter { it.isNotEmpty() }.distinct()
        val statusText = doc.select(
            ".info-item.status-finish, .info-item.status-airing, span.statusseries, .status"
        ).firstOrNull()?.text().orEmpty()
        val typeText = doc.select("span.typeseries, .details-list, .bottomtitle")
            .text()
        val type = when {
            typeText.contains("Movie", true) || title.contains("Movie", true) ->
                TvType.AnimeMovie
            typeText.contains("OVA", true) -> TvType.OVA
            else -> TvType.Anime
        }

        var episodes = doc.select(".episode-list-items a.episode-item").mapNotNull { a ->
            val href = resolveUrl(
                a.attr("href").ifBlank { a.attr("data-episode-url") }
            )
            if (!href.startsWith("http")) return@mapNotNull null
            val label = a.select(".ep-title, .episode-title, span")
                .firstOrNull()?.text()?.trim().orEmpty()
            val epNum = Regex("(?i)episode\\s*0*(\\d+)").find(label)
                ?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("(?i)episode-0*(\\d+)").find(href)
                    ?.groupValues?.get(1)?.toIntOrNull()
            newEpisode(href) {
                episode = epNum
                name = label.ifBlank { epNum?.let { "Episode $it" } }
            }
        }
        if (episodes.isEmpty()) {
            episodes = doc.select(
                "ul.misha_posts_wrap2 > li, .lstepi > li, .episodelist > ul > li"
            ).mapNotNull { li ->
                val anchor = li.select("a[href]").firstOrNull() ?: return@mapNotNull null
                val href = resolveUrl(anchor.attr("href"))
                if (!href.startsWith("http")) return@mapNotNull null
                val epNum = Regex("(?i)episode\\s*0*(\\d+)").find(anchor.text())
                    ?.groupValues?.get(1)?.toIntOrNull()
                    ?: Regex("(?i)episode-0*(\\d+)").find(href)
                        ?.groupValues?.get(1)?.toIntOrNull()
                newEpisode(href) {
                    episode = epNum
                    name = epNum?.let { "Episode $it" }
                }
            }
        }
        val finalEpisodes = episodes.distinctBy { it.data }
            .sortedBy { it.episode ?: Int.MAX_VALUE }
            .ifEmpty { listOf(newEpisode(seriesUrl) { name = title }) }

        return newTvSeriesLoadResponse(title, seriesUrl, type, finalEpisodes) {
            posterUrl = poster
            this.plot = plot
            this.tags = tags
            showStatus = when {
                statusText.contains("Currently", true) ||
                    statusText.contains("Ongoing", true) -> ShowStatus.Ongoing
                statusText.contains("Finished", true) ||
                    statusText.contains("Complete", true) -> ShowStatus.Completed
                else -> null
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val doc = fetch(data)
        var found = false
        val seen = mutableSetOf<String>()
        val embeds = linkedSetOf<String>()

        fun collectIframes(scope: Document) {
            for (iframe in scope.select("iframe")) {
                val src = resolveUrl(
                    iframe.attr("data-src").ifEmpty { iframe.attr("src") }
                )
                if (src.startsWith("http") && !src.startsWith(mainUrl)) embeds.add(src)
            }
        }
        collectIframes(doc)

        // Server list resolved through admin-ajax player_ajax.
        val configEncoded = doc.select("script#ajax_video-js-extra").firstOrNull()
            ?.attr("src")?.substringAfter("base64,", "")?.ifBlank { null }
        val config = configEncoded?.let { encoded ->
            runCatching {
                String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull()
        }.orEmpty()
        val ajaxUrl = Regex(""""url"\s*:\s*"([^"]+)"""").find(config)
            ?.groupValues?.get(1)?.replace("\\/", "/")?.let { resolveUrl(it) }
            ?: "$mainUrl/wp-admin/admin-ajax.php"
        val nonce = Regex(""""nonce"\s*:\s*"([^"]+)"""").find(config)
            ?.groupValues?.get(1)

        if (!nonce.isNullOrBlank()) {
            val servers = doc.select(
                ".serverplayer[data-post][data-type][data-nume], " +
                    ".container1 > ul > li[data-post][data-type][data-nume]"
            )
            for (server in servers) {
                val post = server.attr("data-post")
                val nume = server.attr("data-nume")
                val serverName = server.attr("data-type").lowercase()
                if (post.isBlank() || nume.isBlank() || serverName.isBlank()) continue
                val response = runCatching {
                    app.post(
                        ajaxUrl,
                        data = mapOf(
                            "action" to "player_ajax",
                            "nonce" to nonce,
                            "serverName" to serverName,
                            "nume" to nume,
                            "post" to post,
                        ),
                        headers = mapOf(
                            "User-Agent" to ua,
                            "Referer" to data,
                            "X-Requested-With" to "XMLHttpRequest",
                            "Origin" to mainUrl,
                        ),
                    ).text
                }.getOrNull() ?: continue
                collectIframes(Jsoup.parse(response, data))
            }
        }

        for (embed in embeds) {
            if (!seen.add(embed)) continue
            var target = embed
            if (embed.contains("/video-frame/") || embed.contains("/video-embed/")) {
                val nested = runCatching { fetch(embed) }.getOrNull()
                    ?.select("iframe")?.firstOrNull()
                    ?.let { resolveUrl(it.attr("data-src").ifEmpty { it.attr("src") }) }
                if (!nested.isNullOrBlank() && nested.startsWith("http")) target = nested
            }
            found = emitLink(target, data, Qualities.Unknown.value, subtitleCallback, callback) || found
        }

        // Download anchors (often shortlinks that redirect to the host).
        for (anchor in doc.select(".listlink a[href]")) {
            val href = resolveUrl(anchor.attr("href"))
            if (!href.startsWith("http") || href.contains("javascript", true)) continue
            if (captchaHosts.any { href.contains(it, true) }) continue
            if (!seen.add(href)) continue
            val realUrl = runCatching {
                app.get(href, headers = mapOf("User-Agent" to ua)).url
            }.getOrNull()
            val target = if (!realUrl.isNullOrBlank() && realUrl != href) realUrl else href
            if (target.startsWith(mainUrl)) continue
            found = emitLink(target, data, Qualities.Unknown.value, subtitleCallback, callback) || found
        }
        return found
    }

    private suspend fun emitLink(
        url: String,
        referer: String,
        quality: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (captchaHosts.any { url.contains(it, true) }) return false
        Regex("pixeldrain" + "\\.com/(?:u|api/file)/([A-Za-z0-9]+)").find(url)?.let { match ->
            callback(
                newExtractorLink(
                    source = name,
                    name = "PixelDrain",
                    url = "https://pixeldrain" + ".com/api/file/${match.groupValues[1]}?download",
                    type = ExtractorLinkType.VIDEO,
                ) {
                    this.quality = quality
                    headers = mapOf("User-Agent" to ua)
                }
            )
            return true
        }
        if (url.contains(".mp4", true) || url.contains(".mkv", true) ||
            url.contains(".m3u8", true)
        ) {
            callback(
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
            return true
        }
        val collected = mutableListOf<ExtractorLink>()
        loadExtractor(url, referer, subtitleCallback) { link -> collected.add(link) }
        for (link in collected) {
            callback(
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
            )
        }
        return collected.isNotEmpty()
    }
}
