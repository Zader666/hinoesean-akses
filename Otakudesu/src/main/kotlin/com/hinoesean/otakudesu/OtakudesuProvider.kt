package com.hinoesean.otakudesu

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
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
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
 * Otakudesu - anime sub Indo, classic WordPress theme.
 * Cards: div.venz > ul > li (h2.jdlflm title, div.thumbz poster).
 * Search: ?s=..&post_type=anime, ul.chivsrc > li.
 * Detail: div.infozingle rows, div.fotoanime poster, div.sinopc
 * synopsis, episodes in the last div.episodelist.
 * Episode page: div.mirrorstream servers resolved through
 * wp-admin/admin-ajax.php (nonce + embed actions from page script),
 * plus div.download host links. Captcha hosts are skipped.
 */
class OtakudesuProvider : MainAPI() {
    override var mainUrl = "https://otakudesu" + ".host"
    override var name = "Otakudesu"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    override val mainPage = mainPageOf(
        "$mainUrl/ongoing-anime/page/" to "Ongoing Anime",
        "$mainUrl/complete-anime/page/" to "Complete Anime",
    )

    private val ua =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val captchaHosts = listOf("cast", "byse", "mega" + ".nz", "megaup", "otakufiles")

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

    private fun typeOf(text: String): TvType = when {
        text.contains("OVA", true) || text.contains("Special", true) -> TvType.OVA
        text.contains("Movie", true) -> TvType.AnimeMovie
        else -> TvType.Anime
    }

    private fun cardFrom(li: Element): SearchResponse? {
        val anchor = li.select("a[href]").firstOrNull() ?: return null
        val href = resolveUrl(anchor.attr("href"))
        if (!href.contains("/anime/")) return null
        val title = li.select("h2.jdlflm").firstOrNull()?.text()?.trim()
            ?.ifBlank { null } ?: anchor.attr("title").trim()
        if (title.length < 2) return null
        val poster = li.select("div.thumbz img, img").firstOrNull()?.let { img ->
            listOf("src", "data-src", "data-lazy-src")
                .firstNotNullOfOrNull { attr ->
                    img.attr(attr).takeIf { v -> v.startsWith("http") }
                }
        }
        return newAnimeSearchResponse(title, href, TvType.Anime) {
            posterUrl = poster
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = fetch(request.data + page + "/")
        val cards = doc.select("div.venz > ul > li").mapNotNull { cardFrom(it) }
            .distinctBy { it.url }
        return newHomePageResponse(
            if (cards.isEmpty()) emptyList()
            else listOf(HomePageList(request.name, cards)),
            hasNext = cards.isNotEmpty(),
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val doc = fetch("$mainUrl/?s=${URLEncoder.encode(q, "UTF-8")}&post_type=anime")
        return doc.select("ul.chivsrc > li").mapNotNull { li ->
            val anchor = li.select("h2 > a[href]").firstOrNull()
                ?: li.select("a[href]").firstOrNull() ?: return@mapNotNull null
            val href = resolveUrl(anchor.attr("href"))
            if (!href.contains("/anime/")) return@mapNotNull null
            val title = anchor.text().trim()
            if (title.length < 2) return@mapNotNull null
            val poster = li.select("img").firstOrNull()?.attr("src")
                ?.takeIf { it.startsWith("http") }
            newAnimeSearchResponse(title, href, TvType.Anime) { posterUrl = poster }
        }.distinctBy { it.url }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val doc = fetch(url)
        val info = linkedMapOf<String, Element>()
        for (row in doc.select("div.infozingle p")) {
            val label = row.select("b").firstOrNull()?.text()?.trim()?.trimEnd(':')
                ?: row.ownText().substringBefore(':').trim()
            if (label.isNotEmpty()) info[label.lowercase()] = row
        }
        fun infoText(vararg keys: String): String? {
            for (key in keys) {
                val row = info[key] ?: continue
                val value = row.select("span").firstOrNull()?.ownText()?.trim()
                    ?.ifBlank { null }
                    ?: row.text().substringAfter(':', "").trim()
                if (value.isNotEmpty()) return value
            }
            return null
        }
        val title = infoText("judul", "title")
            ?: doc.select("h1").firstOrNull()?.text()?.trim()
            ?: return null
        val poster = doc.select("div.fotoanime img").firstOrNull()?.attr("src")
            ?.takeIf { it.startsWith("http") }
            ?: doc.select("meta[property=og:image]").firstOrNull()?.attr("content")
        val plot = doc.select("div.sinopc p").map { it.text().trim() }
            .filter { it.isNotEmpty() }.joinToString("\n\n")
            .takeIf { it.isNotBlank() }
        val tags = doc.select("div.infozingle p a[href*=/genres/], div.infozingle p a[href*=/genre/]")
            .map { it.text().trim() }.filter { it.isNotEmpty() }.distinct()
        val year = infoText("rilis", "released", "tanggal rilis")
            ?.let { Regex("(\\d{4})").find(it)?.groupValues?.get(1)?.toIntOrNull() }
        val statusText = infoText("status").orEmpty()
        val typeText = infoText("tipe", "type").orEmpty()
        val type = typeOf(typeText.ifBlank { title })

        val episodeList = doc.select("div.episodelist").lastOrNull()
        val episodes = episodeList?.select("ul > li a[href]")?.mapNotNull { anchor ->
            val href = resolveUrl(anchor.attr("href"))
            if (!href.startsWith("http")) return@mapNotNull null
            val label = anchor.text().trim()
            if (label.contains("batch", true)) return@mapNotNull null
            val epNum = Regex("(?i)episode\\s*0*(\\d+)").find(label)
                ?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("(?i)episode-0*(\\d+)").find(href)
                    ?.groupValues?.get(1)?.toIntOrNull()
            newEpisode(href) {
                episode = epNum
                name = label.ifBlank { epNum?.let { "Episode $it" } }
            }
        }?.distinctBy { it.data }?.reversed().orEmpty()

        return newTvSeriesLoadResponse(title, url, type, episodes) {
            posterUrl = poster
            this.plot = plot
            this.year = year
            this.tags = tags
            showStatus = when {
                statusText.contains("ongoing", true) -> ShowStatus.Ongoing
                statusText.contains("complete", true) -> ShowStatus.Completed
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

        for (iframe in doc.select("div.responsive-embed-stream iframe[src], iframe[src]")) {
            val src = resolveUrl(iframe.attr("src"))
            if (src.isBlank() || src.startsWith(mainUrl)) continue
            if (!seen.add(src)) continue
            found = emitLink(src, data, Qualities.Unknown.value, subtitleCallback, callback) || found
        }

        found = loadMirrors(doc, data, seen, subtitleCallback, callback) || found

        for (li in doc.select("div.download li")) {
            val quality = Regex("(\\d{3,4})[pP]").find(li.select("strong").text())
                ?.groupValues?.get(1)?.toIntOrNull() ?: Qualities.Unknown.value
            for (anchor in li.select("a[href]")) {
                var href = resolveUrl(anchor.attr("href"))
                if (!href.startsWith("http") || href.startsWith(mainUrl)) continue
                if (captchaHosts.any { href.contains(it, true) }) continue
                if (!seen.add(href)) continue
                if (href.contains("acefile" + ".co")) {
                    Regex("(?:/f/|/file/)(\\w+)").find(href)?.let {
                        href = "https://acefile" + ".co/player/${it.groupValues[1]}"
                    }
                }
                found = emitLink(href, data, quality, subtitleCallback, callback) || found
            }
        }
        return found
    }

    private suspend fun loadMirrors(
        doc: Document,
        pageUrl: String,
        seen: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val mirrors = doc.select("div.mirrorstream > ul > li a[data-content]")
        if (mirrors.isEmpty()) return false
        val script = doc.select("script").map { it.data() }
            .firstOrNull { it.contains("__x__nonce") || it.contains("admin-ajax") }
            ?: return false
        val nonceAction = Regex("""data:\{action:"([^"]+)"""").find(script)
            ?.groupValues?.get(1)
            ?: Regex("""action:\s*"([a-f0-9]{32})"""").find(script)?.groupValues?.get(1)
            ?: return false
        val embedAction = Regex("""nonce:[^,]+,action:"([^"]+)"""").find(script)
            ?.groupValues?.get(1)
            ?: Regex("""nonce[^,]*,\s*action:\s*"([a-f0-9]{32})"""").find(script)
                ?.groupValues?.get(1)
            ?: return false

        val ajaxUrl = "$mainUrl/wp-admin/admin-ajax.php"
        val headers = mapOf(
            "User-Agent" to ua,
            "Referer" to pageUrl,
            "X-Requested-With" to "XMLHttpRequest",
        )
        val nonceText = runCatching {
            app.post(ajaxUrl, data = mapOf("action" to nonceAction), headers = headers).text
        }.getOrNull() ?: return false
        val nonce = Regex(""""data"\s*:\s*"([^"]+)"""").find(nonceText)?.groupValues?.get(1)
            ?: return false

        var found = false
        for (anchor in mirrors) {
            val label = anchor.text().trim()
            if (captchaHosts.any { label.contains(it, true) }) continue
            val decoded = runCatching {
                String(Base64.decode(anchor.attr("data-content"), Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull() ?: continue
            val id = Regex(""""id"\s*:\s*"?(\d+)"?""").find(decoded)?.groupValues?.get(1)
                ?: continue
            val i = Regex(""""i"\s*:\s*"?(\d+)"?""").find(decoded)?.groupValues?.get(1)
                ?: continue
            val q = Regex(""""q"\s*:\s*"([^"]+)"""").find(decoded)?.groupValues?.get(1)
                ?: continue
            val quality = Regex("(\\d{3,4})").find(q)?.groupValues?.get(1)?.toIntOrNull()
                ?: Qualities.Unknown.value
            val embedText = runCatching {
                app.post(
                    ajaxUrl,
                    data = mapOf(
                        "id" to id, "i" to i, "q" to q,
                        "nonce" to nonce, "action" to embedAction,
                    ),
                    headers = headers,
                ).text
            }.getOrNull() ?: continue
            val encoded = Regex(""""data"\s*:\s*"([^"]+)"""").find(embedText)
                ?.groupValues?.get(1) ?: continue
            val embedHtml = runCatching {
                String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull() ?: continue
            val src = Jsoup.parse(embedHtml).select("iframe[src]").firstOrNull()
                ?.attr("src")?.let { resolveUrl(it) } ?: continue
            if (src.isBlank() || !seen.add(src)) continue
            found = emitLink(src, pageUrl, quality, subtitleCallback, callback) || found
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
        val emitted = collected.isNotEmpty()
        return emitted
    }
}
