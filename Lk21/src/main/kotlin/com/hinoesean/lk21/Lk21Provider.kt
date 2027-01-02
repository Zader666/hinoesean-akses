package com.hinoesean.lk21

import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import java.util.Collections

/**
 * LK21 (tv14.lk21official.cc) — film & series sub Indo.
 *
 * Listing pages render cards as `article` items in a gallery grid
 * (`h3.poster-title`, poster img, `span.year`, `span.episode` for series).
 * Search uses the site's JSON endpoint. Detail pages carry the synopsis,
 * a `script#season-data` JSON for series episodes, and the player list
 * (`#player-list a[data-url]`) whose entries point at a videonode iframe
 * gateway; resolving it yields the real embed. P2P resolves to playcdn
 * HLS; HYDRAX resolves to an Abyss embed, which the built-in extractors
 * do not handle, so [AbyssPlayer] extracts it (all qualities, decrypted
 * through a loopback proxy). Other embeds go through the built-in
 * extractors. Links are emitted most-reliable first (P2P, then HYDRAX,
 * then the rest), deduped by URL. Captcha-gated servers (cast/byse) are
 * skipped, never bypassed.
 */
class Lk21Provider : MainAPI() {
    override var mainUrl = "https://tv14.lk21official.cc"
    override var name = "LK21"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.AsianDrama)

    override val mainPage = mainPageOf(
        "latest" to "Film Terbaru",
        "latest-series" to "Series Terbaru",
        "genre/animation" to "Animasi",
        "country/south-korea" to "Korea",
        "country/china" to "China",
        "country/japan" to "Jepang",
        "country/usa" to "Barat",
        "country/thailand" to "Thailand",
    )

    private val ua =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private companion object {
        const val SERVER_TIMEOUT_MS = 25_000L
    }

    private val imageHeaders get() = mapOf("Referer" to "$mainUrl/")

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

    private fun Element.toCard(): SearchResponse? {
        val link = selectFirst("figure a[href], a[href]") ?: return null
        val href = resolveUrl(link.attr("href"))
        if (!href.startsWith(mainUrl)) return null
        val path = href.removePrefix(mainUrl).trim('/')
        if (path.isEmpty() || path.contains('/')) return null
        val title = selectFirst("h3.poster-title")?.text()?.trim()?.ifBlank { null }
            ?: link.attr("title").trim().ifBlank { return null }
        val img = selectFirst("img")
        val poster = (img?.attr("data-src")?.takeIf { it.startsWith("http") }
            ?: img?.attr("src"))
            ?.let { resolveUrl(it) }?.takeIf { it.startsWith("http") }
        val year = selectFirst("span.year")?.text()?.trim()?.toIntOrNull()
        val score = selectFirst("span[itemprop=ratingValue]")?.text()?.trim()
            ?.toDoubleOrNull()?.let { Score.from(it, 10) }
        val isSeries = selectFirst("span.episode") != null
        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                posterUrl = poster
                posterHeaders = imageHeaders
                this.year = year
                this.score = score
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                posterUrl = poster
                posterHeaders = imageHeaders
                this.year = year
                this.score = score
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = if (page <= 1) request.data else "${request.data}/page/$page"
        val doc = fetch("$mainUrl/$path")
        val items = doc.select("div.gallery-grid article, ul.gallery-grid article, main article, article")
            .mapNotNull { it.toCard() }
            .distinctBy { it.url }
        val hasNext = doc.select("ul.pagination a[href], a[rel=next]")
            .any {
                it.attr("rel") == "next" ||
                    it.attr("href").contains("/page/${page + 1}")
            }
        return newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        if (q.isEmpty()) return emptyList()
        val text = app.get(
            "https://gudangvape.com/search.php?s=$q&page=1",
            headers = mapOf(
                "User-Agent" to ua,
                "Referer" to "$mainUrl/",
                "Origin" to mainUrl,
            ),
            timeout = 15L,
        ).text
        val data = JSONObject(text).optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).mapNotNull { i ->
            val item = data.optJSONObject(i) ?: return@mapNotNull null
            val slug = item.optString("slug").trim('/').ifBlank { return@mapNotNull null }
            val title = item.optString("title")
                .replace(Regex("""\s*-\s*Series$"""), "")
                .replace(Regex("""\s*\(\d{4}\)\s*$"""), "")
                .trim()
            if (title.isEmpty()) return@mapNotNull null
            val poster = item.optString("poster").ifBlank { null }
                ?.let {
                    if (it.startsWith("http")) it
                    else "https://poster.assetsy.de/wp-content/uploads/${it.trimStart('/')}"
                }
            val year = item.optInt("year").takeIf { it > 0 }
            val score = item.optDouble("rating")
                .takeIf { !it.isNaN() && it > 0 }?.let { Score.from(it, 10) }
            val url = "$mainUrl/$slug"
            if (item.optString("type") == "series") {
                newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                    posterUrl = poster
                    posterHeaders = imageHeaders
                    this.year = year
                    this.score = score
                }
            } else {
                newMovieSearchResponse(title, url, TvType.Movie) {
                    posterUrl = poster
                    posterHeaders = imageHeaders
                    this.year = year
                    this.score = score
                }
            }
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        var doc = fetch(url)
        // Episode pages carry the player but no season data; hop to the
        // series info page when the info link is present.
        if (doc.selectFirst("script#season-data") == null &&
            doc.selectFirst("#player-list") != null
        ) {
            doc.selectFirst("a:has(i.fa-info-circled)")?.attr("href")
                ?.takeIf { it.isNotBlank() }
                ?.let { resolveUrl(it) }
                ?.takeIf {
                    it.startsWith(mainUrl) &&
                        it.trimEnd('/') != url.trimEnd('/')
                }
                ?.let { doc = fetch(it) }
        }
        val pageUrl = doc.selectFirst("meta[property=og:url]")?.attr("content")
            ?.takeIf { it.startsWith("http") } ?: url
        val heading = doc.selectFirst("div.movie-info h1, h1")?.text()?.trim()
            ?: return null
        val year = Regex("""\((\d{4})\)\s*$""").find(heading)
            ?.groupValues?.get(1)?.toIntOrNull()
        val title = heading.replace(Regex("""\s*\(\d{4}\)\s*$"""), "").trim()
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.startsWith("http") }
        val plot = doc.selectFirst("div.synopsis")?.text()?.trim()?.ifBlank { null }
        val tags = doc.select("div.tag-list a[href*=/genre/]").map { it.text().trim() }
            .filter { it.isNotEmpty() }
        val rating = doc.selectFirst(".rating-number")?.attr("data-base-rating")
            ?.toDoubleOrNull()
            ?: doc.selectFirst(".rating-number")?.text()?.trim()?.toDoubleOrNull()

        val seasonJson = doc.selectFirst("script#season-data")?.data()
        if (seasonJson.isNullOrBlank()) {
            return newMovieLoadResponse(title, pageUrl, TvType.Movie, pageUrl) {
                posterUrl = poster
                posterHeaders = imageHeaders
                this.year = year
                this.plot = plot
                this.tags = tags
                score = rating?.let { Score.from(it, 10) }
            }
        }

        val seasons = JSONObject(seasonJson)
        val episodes = seasons.keys().asSequence().flatMap { key ->
            val list = seasons.optJSONArray(key) ?: return@flatMap emptySequence()
            (0 until list.length()).asSequence()
                .mapNotNull { list.optJSONObject(it) }
        }.mapNotNull { ep ->
            val slug = ep.optString("slug").ifBlank { return@mapNotNull null }
            newEpisode("$mainUrl/$slug") {
                season = ep.optInt("s").takeIf { it > 0 }
                episode = ep.optInt("episode_no").takeIf { it > 0 }
                name = episode?.let { "Episode $it" }
                posterUrl = poster
            }
        }.distinctBy { it.data }
            .sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 })).toList()

        return newTvSeriesLoadResponse(title, pageUrl, TvType.TvSeries, episodes) {
            posterUrl = poster
            posterHeaders = imageHeaders
            this.year = year
            this.plot = plot
            this.tags = tags
            score = rating?.let { Score.from(it, 10) }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val doc = fetch(data)
        val players = doc.select(
            "#player-list a[data-url], .player-list a[data-url], " +
                "a[data-server][data-url], #player-list li[data-url]"
        ).map { a ->
            val label = a.attr("data-server").trim().ifBlank { a.text().trim() }
                .ifBlank { "Server" }
            label to a.attr("data-url")
        }.ifEmpty {
            doc.select("iframe#main-player[src], iframe[src*=videonode]")
                .map { "Player" to it.attr("src") }
        }.map { (label, url) -> label to resolveUrl(url) }
            .filter { it.second.startsWith("http") }
            .distinctBy { it.second }
            .filterNot { (label, url) -> isCaptchaServer(label, url) }
            .sortedBy { (label, _) -> serverRank(label) }

        // Resolve servers in parallel (each capped), collect first, then
        // emit deduped in reliability order, so a fast-but-flaky server
        // cannot jump ahead of P2P/HYDRAX, one slow server cannot stall
        // the rest, and the same file never appears twice under two
        // server names. Abyss proxy URLs are random per registration, so
        // those dedupe by name+quality instead of URL. Subtitles are
        // collected and deduped too (two HYDRAX entries emit the same set).
        val collected = Collections.synchronizedList(
            mutableListOf<Pair<Int, ExtractorLink>>()
        )
        val collectedSubs = Collections.synchronizedList(
            mutableListOf<SubtitleFile>()
        )
        coroutineScope {
            players.map { (label, url) ->
                async(Dispatchers.IO) {
                    withTimeoutOrNull(SERVER_TIMEOUT_MS) {
                        try {
                            extractPlayer(
                                label,
                                url,
                                isCasting,
                                { sub -> collectedSubs.add(sub) },
                            ) { link ->
                                collected.add(serverRank(label) to link)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // One dead server must not kill the others.
                        }
                    }
                }
            }.awaitAll()
        }
        collectedSubs.distinctBy { it.url }.forEach(subtitleCallback)
        val seen = mutableSetOf<String>()
        var found = false
        collected
            .sortedWith(compareBy({ it.first }, { -it.second.quality }))
            .forEach { (_, link) ->
                val key = if (link.url.startsWith("http://127.0.0.1")) {
                    "proxy|${link.name}|${link.quality}"
                } else {
                    link.url
                }
                if (seen.add(key)) {
                    callback(link)
                    found = true
                }
            }
        return found
    }

    /** P2P (playcdn HLS) first, HYDRAX (Abyss) second, anything else last. */
    private fun serverRank(label: String): Int = when {
        label.contains("p2p", true) || label.contains("playcdn", true) -> 0
        label.contains("hydrax", true) || label.contains("abyss", true) -> 1
        else -> 2
    }

    private fun isCaptchaServer(label: String, url: String): Boolean {
        val captcha = setOf("cast", "byse")
        if (label.trim().lowercase() in captcha) return true
        if (Regex("""(?i)\b(cast|byse)\b""").containsMatchIn(label)) return true
        val server = Regex("""/iframe\d*/([^/]+)/""").find(url)
            ?.groupValues?.get(1)?.lowercase()
        return server in captcha
    }

    private suspend fun extractPlayer(
        label: String,
        url: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        emit: (ExtractorLink) -> Unit,
    ): Boolean {
        val host = runCatching { URI(url).host }.getOrNull().orEmpty().lowercase()
        val embed = if (host.contains("videonode")) {
            resolveVideonode(url) ?: return false
        } else {
            url
        }
        val embedHost = runCatching { URI(embed).host }.getOrNull().orEmpty().lowercase()
        return when {
            // HYDRAX: Abyss embed, not covered by the built-in extractors.
            // A throwing extract (bad datas blob) must still fall back to
            // loadExtractor; loopback proxy links are useless when casting
            // (127.0.0.1 is the TV), so casting goes straight to it.
            AbyssPlayer.isAbyssHost(embedHost) -> {
                val extracted = if (isCasting) {
                    false
                } else {
                    runCatching {
                        AbyssPlayer.extract(
                            label, embed, "https://videonode.de/",
                            subtitleCallback, emit,
                        )
                    }.getOrDefault(false)
                }
                extracted ||
                    runCatching {
                        loadExtractor(embed, "https://videonode.de/", subtitleCallback, emit)
                    }.getOrDefault(false)
            }
            embedHost.contains("playcdn") ->
                runCatching { playcdn(label, embed, emit) }.getOrDefault(false) ||
                    scrapeEmbedPage(label, embed, emit)
            embed.contains(".m3u8", true) -> {
                emit(
                    newExtractorLink(name, "$name $label", embed, ExtractorLinkType.M3U8) {
                        referer = "$mainUrl/"
                    }
                )
                true
            }
            embed.contains(".mp4", true) -> {
                emit(
                    newExtractorLink(name, "$name $label", embed, ExtractorLinkType.VIDEO) {
                        referer = "$mainUrl/"
                    }
                )
                true
            }
            else -> runCatching {
                loadExtractor(embed, "https://videonode.de/", subtitleCallback, emit)
            }.getOrDefault(false) || scrapeEmbedPage(label, embed, emit)
        }
    }

    /** Last resort for unknown embeds: a direct file URL in the page. */
    private suspend fun scrapeEmbedPage(
        label: String,
        embed: String,
        emit: (ExtractorLink) -> Unit,
    ): Boolean {
        val html = runCatching {
            app.get(
                embed,
                referer = "https://videonode.de/",
                headers = mapOf("User-Agent" to ua),
                timeout = 15L,
            ).text
        }.getOrNull() ?: return false
        val file = Regex(
            """(?:file|src|source)\s*[:=]\s*["']([^"']+\.(?:m3u8|mp4)[^"']*)["']"""
        ).find(html)?.groupValues?.get(1)
            ?.replace("\\/", "/")?.replace("&amp;", "&") ?: return false
        // Relative file URLs belong to the embed host, not to LK21.
        val fileUrl = runCatching { URI(embed).resolve(file).toString() }
            .getOrNull()?.takeIf { it.startsWith("http") } ?: resolveUrl(file)
        if (!fileUrl.startsWith("http")) return false
        emit(
            newExtractorLink(
                name,
                "$name $label",
                fileUrl,
                if (fileUrl.contains(".m3u8", true)) {
                    ExtractorLinkType.M3U8
                } else {
                    ExtractorLinkType.VIDEO
                },
            ) {
                referer = embed
            }
        )
        return true
    }

    private suspend fun resolveVideonode(url: String): String? {
        val match = Regex("""/iframe\d*/([^/]+)/([^/?#]+)""").find(url) ?: return null
        val (server, id) = match.destructured
        val origin = URI(url).let { "${it.scheme}://${it.host}" }
        val json = app.post(
            "$origin/api.php",
            data = mapOf("host" to server, "id" to id),
            referer = url,
            headers = mapOf(
                "User-Agent" to ua,
                "Origin" to origin,
                "X-Requested-With" to "XMLHttpRequest",
            ),
            timeout = 15L,
        ).text
        // The gateway usually answers JSON, but a non-JSON body must not
        // kill the regex fallback (JSONObject would throw before it).
        val embed = runCatching {
            JSONObject(json).optString("embedUrl").ifBlank { null }
        }.getOrNull()
            ?: Regex("""https?://[^"\s<>]+""").find(json)?.value
        return embed?.replace("\\/", "/")?.let { resolveUrl(it) }
    }

    private suspend fun playcdn(
        label: String,
        url: String,
        emit: (ExtractorLink) -> Unit,
    ): Boolean {
        val uri = URI(url)
        val slug = uri.path.trimEnd('/').substringAfterLast('/').ifBlank { return false }
        val origin = "${uri.scheme}://${uri.host}"
        val json = JSONObject(
            app.get(
                "$origin/verify/$slug",
                referer = url,
                headers = mapOf("User-Agent" to ua),
                timeout = 15L,
            ).text
        )
        if (json.optString("status") != "success") return false
        val file = json.optString("fileUrl").ifBlank { return false }
        val quality = Regex("""/(\d{3,4})\.m3u8""").find(file)
            ?.groupValues?.get(1)?.toIntOrNull()
            ?.takeIf { it >= 144 } ?: Qualities.Unknown.value
        emit(
            newExtractorLink(name, "$name $label", file, ExtractorLinkType.M3U8) {
                referer = "$origin/"
                this.quality = quality
            }
        )
        return true
    }
}
