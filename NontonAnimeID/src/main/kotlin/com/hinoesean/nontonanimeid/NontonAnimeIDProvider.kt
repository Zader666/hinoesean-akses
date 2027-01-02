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
 * with article.animeseries / a.as-anime-card cards (search results use
 * the anchor card, not article), detail h1.entry-title with
 * .episode-list-items a.episode-item episodes (mishafilter ajax and
 * generic -episode- anchors as fallbacks), episode page server tabs
 * li.kotak_player_option / .serverplayer [data-post][data-type]
 * [data-nume] resolved through wp-admin/admin-ajax.php
 * action=player_ajax with the nonce from the kotakajax / ajax_video
 * script config (inline or base64 data script), plus .listlink
 * download anchors.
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

    // Hosts that gate playback behind a captcha; skipped, never bypassed.
    private val captchaHostRegex =
        Regex("""(?i)(^|\.)cast\.|byse|megaup|mega\.nz""")

    private fun isCaptchaHost(url: String): Boolean {
        val host = url.substringAfter("://", url).substringBefore("/").substringBefore(":")
        return captchaHostRegex.containsMatchIn(host)
    }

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
            else select("a[href*=/anime/]").firstOrNull()
                ?: select("a[href]").firstOrNull() ?: return null
        val href = resolveUrl(anchor.attr("href"))
        if (!href.startsWith("http") || !href.contains("/anime/")) return null
        val title = select("h3.as-anime-title, .as-anime-title, h3.title span, .title span, h2, h3")
            .firstOrNull()?.text()?.trim()?.ifBlank { null }
            ?: anchor.attr("data-title-default").trim().ifBlank { null }
            ?: anchor.attr("data-title").trim().ifBlank { null }
            ?: attr("data-title-default").trim().ifBlank { null }
            ?: select("img").firstOrNull()?.attr("alt")?.trim()?.ifBlank { null }
            ?: anchor.attr("title").trim()
        if (title.length < 2) return null
        return newAnimeSearchResponse(title, href, TvType.Anime) {
            posterUrl = posterOf(this@toCard)
        }
    }

    private fun cardsOf(doc: Document): List<SearchResponse> {
        val cards = doc.select(
            "article.animeseries, .animeseries, a.as-anime-card, .result > ul > li"
        ).mapNotNull { it.toCard() }.distinctBy { it.url }
        if (cards.isNotEmpty()) return cards
        // Generic fallback: any series anchor carrying a poster/title.
        return doc.select("a[href*=/anime/]")
            .filter { a ->
                a.select("img, .as-anime-title").isNotEmpty() ||
                    a.hasAttr("data-title-default")
            }
            .mapNotNull { it.toCard() }.distinctBy { it.url }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val pageUrl = if (page == 1) request.data
            else request.data.replaceFirst("?", "page/$page/?")
        val doc = fetch(pageUrl)
        val cards = cardsOf(doc)
        return newHomePageResponse(
            if (cards.isEmpty()) emptyList()
            else listOf(HomePageList(request.name, cards)),
            hasNext = cards.isNotEmpty(),
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(q, "UTF-8").replace("+", "%20")
        // Plain ?s= is the site search; the post_type variants only run
        // when it yields no cards (series post type filtering).
        val urls = listOf(
            "$mainUrl/?s=$encoded",
            "$mainUrl/?s=$encoded&post_type=animeseries",
            "$mainUrl/?s=$encoded&post_type=anime",
        )
        for (url in urls) {
            val cards = runCatching { cardsOf(fetch(url)) }.getOrNull().orEmpty()
            if (cards.isNotEmpty()) return cards
        }
        return emptyList()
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
                name = epNum?.let { "Episode $it" } ?: label.ifBlank { null }
            }
        }
        if (episodes.isEmpty() && doc.select("button.buttfilter").isNotEmpty()) {
            episodes = mishafilterEpisodes(doc)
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
        if (episodes.isEmpty()) {
            episodes = doc.select("a[href*=-episode-]").mapNotNull { anchor ->
                val href = resolveUrl(anchor.attr("href"))
                if (!href.startsWith("http")) return@mapNotNull null
                val epNum = Regex("(?i)-episode-0*(\\d+)").find(href)
                    ?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
                newEpisode(href) {
                    episode = epNum
                    name = "Episode $epNum"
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

    /** Older theme loads the episode list through admin-ajax mishafilter. */
    private suspend fun mishafilterEpisodes(doc: Document): List<com.lagradost.cloudstream3.Episode> {
        val seriesId = doc.select("input[name=series_id]").firstOrNull()
            ?.attr("value")?.takeIf { it.isNotBlank() } ?: return emptyList()
        val count = doc.select(".latestepisode > a").firstOrNull()?.text()
            ?.replace(Regex("\\D"), "")?.takeIf { it.isNotBlank() } ?: "1000"
        val response = runCatching {
            app.post(
                "$mainUrl/wp-admin/admin-ajax.php",
                data = mapOf(
                    "misha_number_of_results" to count,
                    "misha_order_by" to "date-DESC",
                    "action" to "mishafilter",
                    "series_id" to seriesId,
                ),
                headers = mapOf(
                    "User-Agent" to ua,
                    "Referer" to "$mainUrl/",
                    "X-Requested-With" to "XMLHttpRequest",
                ),
            ).text
        }.getOrNull() ?: return emptyList()
        val content = Regex(""""content"\s*:\s*"((?:\\.|[^"\\])*)"""")
            .find(response)?.groupValues?.get(1)
            ?.replace("\\/", "/")?.replace("\\\"", "\"")
            ?.replace("\\n", "\n")?.replace("\\t", " ")
            ?: response
        return Jsoup.parse(content).select("li a[href], a[href*=-episode-]")
            .mapNotNull { anchor ->
                val href = resolveUrl(anchor.attr("href"))
                if (!href.startsWith("http")) return@mapNotNull null
                val epNum = Regex("(?i)episode\\s*0*(\\d+)").find(anchor.text())
                    ?.groupValues?.get(1)?.toIntOrNull()
                    ?: Regex("(?i)-episode-0*(\\d+)").find(href)
                        ?.groupValues?.get(1)?.toIntOrNull()
                newEpisode(href) {
                    episode = epNum
                    name = epNum?.let { "Episode $it" }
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

        fun addEmbed(raw: String) {
            val src = resolveUrl(raw.trim().replace("\\/", "/").replace("&amp;", "&"))
            if (src.startsWith("http") && !src.startsWith(mainUrl) &&
                !src.startsWith("about:")
            ) embeds.add(src)
        }
        fun collectIframes(scope: Document) {
            for (iframe in scope.select("iframe")) {
                addEmbed(iframe.attr("data-src").ifEmpty { iframe.attr("src") })
            }
        }
        fun collectFromText(text: String) {
            collectIframes(Jsoup.parse(text, data))
            // player_ajax may answer JSON instead of iframe HTML.
            for (match in Regex(
                """(?i)"(?:embed_url|embed|url|src|file)"\s*:\s*"([^"]+)""""
            ).findAll(text)) {
                val value = match.groupValues[1]
                if (value.contains("://") || value.startsWith("//")) addEmbed(value)
            }
        }
        collectIframes(doc)

        // Ajax config (url + nonce) lives in a kotakajax / ajax_video
        // script: inline, or base64 in a data:text/javascript src.
        val scriptTexts = mutableListOf<String>()
        for (script in doc.select("script")) {
            val inline = script.data()
            if (inline.contains("kotakajax") || inline.contains("ajax_video") ||
                inline.contains("player_ajax")
            ) scriptTexts.add(inline)
            val src = script.attr("src")
            val encoded = src.substringAfter("base64,", "")
            if (encoded.isNotBlank() && encoded != src) {
                runCatching {
                    String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
                }.getOrNull()?.let { decoded ->
                    if (decoded.contains("kotakajax") ||
                        decoded.contains("ajax_video") || decoded.contains("nonce")
                    ) scriptTexts.add(decoded)
                }
            }
        }
        scriptTexts.sortByDescending {
            (if (it.contains("kotakajax")) 2 else 0) +
                (if (it.contains("nonce")) 1 else 0)
        }
        var ajaxUrl = "$mainUrl/wp-admin/admin-ajax.php"
        var nonce: String? = null
        for (config in scriptTexts) {
            if (nonce == null) {
                nonce = Regex("""["']nonce["']\s*:\s*["']([^"']+)["']""")
                    .find(config)?.groupValues?.get(1)
            }
            Regex("""["']url["']\s*:\s*["']([^"']*admin-ajax[^"']*)["']""")
                .find(config)?.groupValues?.get(1)
                ?.replace("\\/", "/")?.let { ajaxUrl = resolveUrl(it) }
            if (nonce != null) break
        }

        val servers = doc.select(
            "li.kotak_player_option[data-post][data-type][data-nume], " +
                ".serverplayer[data-post][data-type][data-nume], " +
                ".container1 > ul > li[data-post][data-type][data-nume], " +
                "[data-post][data-type][data-nume]"
        ).distinctBy {
            Triple(it.attr("data-post"), it.attr("data-type"), it.attr("data-nume"))
        }
        for (server in servers) {
            val post = server.attr("data-post")
            val nume = server.attr("data-nume")
            val rawName = server.attr("data-type")
            if (post.isBlank() || nume.isBlank() || rawName.isBlank()) continue
            // Site expects the lowercased server name; retry as-is only
            // when that yields no embed at all.
            for (serverName in listOf(rawName.lowercase(), rawName).distinct()) {
                val before = embeds.size
                val form = mutableMapOf(
                    "action" to "player_ajax",
                    "serverName" to serverName,
                    "nume" to nume,
                    "post" to post,
                )
                nonce?.takeIf { it.isNotBlank() }?.let { form["nonce"] = it }
                val response = runCatching {
                    app.post(
                        ajaxUrl,
                        data = form,
                        headers = mapOf(
                            "User-Agent" to ua,
                            "Referer" to data,
                            "X-Requested-With" to "XMLHttpRequest",
                            "Origin" to mainUrl,
                        ),
                    ).text
                }.getOrNull() ?: continue
                collectFromText(response)
                if (embeds.size > before) break
            }
        }

        for (embed in embeds) {
            if (!seen.add(embed)) continue
            var target = embed
            if (embed.contains("/video-frame/") || embed.contains("/video-embed/")) {
                val nested = runCatching { fetch(embed) }.getOrNull()
                    ?.select("iframe")
                    ?.firstOrNull {
                        val src = it.attr("data-src").ifEmpty { it.attr("src") }
                        src.startsWith("http") && !src.startsWith(mainUrl)
                    }
                    ?.let { resolveUrl(it.attr("data-src").ifEmpty { it.attr("src") }) }
                if (!nested.isNullOrBlank() && nested.startsWith("http")) target = nested
            }
            found = emitLink(target, "$mainUrl/", Qualities.Unknown.value, subtitleCallback, callback) || found
        }

        // Download anchors (often shortlinks that redirect to the host).
        for (anchor in doc.select(".listlink a[href]")) {
            val href = resolveUrl(anchor.attr("href"))
            if (!href.startsWith("http") || href.contains("javascript", true)) continue
            if (isCaptchaHost(href)) continue
            if (!seen.add(href)) continue
            val realUrl = runCatching {
                app.get(href, headers = mapOf("User-Agent" to ua)).url
            }.getOrNull()
            val target = if (!realUrl.isNullOrBlank() && realUrl != href) realUrl else href
            if (target.startsWith(mainUrl)) continue
            found = emitLink(target, "$mainUrl/", Qualities.Unknown.value, subtitleCallback, callback) || found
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
        if (isCaptchaHost(url)) return false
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
