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
import com.lagradost.cloudstream3.extractors.Filesim
import com.lagradost.cloudstream3.extractors.JWPlayer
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
 * Detail: div.infozingle rows ("<b>Judul</b>: X" inside a span, so
 * span.ownText() starts with ": "), div.fotoanime poster, div.sinopc
 * synopsis. Episodes are classified across every div.episodelist by
 * href: /episode/ satuan wins, /batch/ only when no satuan exists,
 * placeholder rows ("Episode Tidak Ditemukan / Segera hadir") drop.
 * Episode page: div.mirrorstream servers resolved through
 * wp-admin/admin-ajax.php (nonce + embed actions from the
 * __x__nonce script), plus div.download host links (shortlinks are
 * followed before the captcha-host check). Captcha hosts skipped.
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

    // Hosts that gate playback behind a captcha; skipped, never bypassed.
    private val captchaHostRegex =
        Regex("""(?i)(^|\.)cast\.|byse|megaup|mega\.nz""")

    private fun isCaptchaHost(url: String): Boolean {
        val host = url.substringAfter("://", url).substringBefore("/").substringBefore(":")
        return captchaHostRegex.containsMatchIn(host)
    }

    private fun isPlaceholder(text: String): Boolean =
        text.contains("tidak ditemukan", true) || text.contains("segera hadir", true)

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
            ?.trimStart(':', ' ')?.ifBlank { null }
            ?: anchor.attr("title").trim().ifBlank { null }
            ?: li.select("img").firstOrNull()?.attr("alt")?.trim()?.ifBlank { null }
            ?: return null
        if (title.length < 2 || isPlaceholder(title)) return null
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
        var cards = doc.select("div.venz > ul > li").mapNotNull { cardFrom(it) }
            .distinctBy { it.url }
        if (cards.isEmpty()) {
            cards = doc.select("ul.chivsrc > li, div.venz li")
                .mapNotNull { cardFrom(it) }.distinctBy { it.url }
        }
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
            val title = anchor.text().trim().trimStart(':', ' ')
            if (title.length < 2 || isPlaceholder(title)) return@mapNotNull null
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
                // Row markup: <p><span><b>Judul</b>: X</span></p>, so
                // span.ownText() is ": X". Strip label and colon.
                val label = row.select("b").firstOrNull()?.text()?.trim()
                    ?.trimEnd(':').orEmpty()
                val value = row.text().trim()
                    .removePrefix(label).trim().trimStart(':', ' ').trim()
                    .ifBlank {
                        row.select("span").firstOrNull()?.ownText()
                            ?.trim()?.trimStart(':', ' ')?.trim().orEmpty()
                    }
                if (value.isNotEmpty()) return value
            }
            return null
        }
        val title = infoText("judul", "title")?.trimStart(':', ' ')
            ?: doc.select("h1").firstOrNull()?.text()?.trim()
                ?.replace(Regex("(?i)\\s*subtitle indonesia\\s*$"), "")
                ?.trimStart(':', ' ')?.trim()?.ifBlank { null }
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

        // Classify across every div.episodelist: satuan (/episode/)
        // beats batch (/batch/ or an "Episode 1 - 12" range label);
        // batch shows only when there is no satuan list at all.
        val satuan = mutableListOf<com.lagradost.cloudstream3.Episode>()
        val batch = mutableListOf<com.lagradost.cloudstream3.Episode>()
        for (list in doc.select("div.episodelist")) {
            val heading = list.select(".monktit, span").firstOrNull()
                ?.ownText()?.trim().orEmpty()
            for (anchor in list.select("ul > li a[href], a[href]")) {
                val href = resolveUrl(anchor.attr("href"))
                if (!href.startsWith("http")) continue
                val label = anchor.text().trim()
                if (label.isBlank() || isPlaceholder(label)) continue
                val range = Regex(
                    "(?i)episode\\s*0*(\\d+)\\s*[\u2013\\-]\\s*0*(\\d+)"
                ).find(label)
                val isBatch = href.contains("/batch/") ||
                    heading.contains("batch", true) ||
                    label.contains("batch", true) || range != null
                if (isBatch) {
                    val name = when {
                        range != null ->
                            "Batch Episode ${range.groupValues[1]} - ${range.groupValues[2]}" +
                                if (label.contains("(End)", true)) " (End)" else ""
                        label.contains("batch", true) -> label
                            .replace(Regex("(?i)\\s*subtitle indonesia\\s*$"), "")
                            .trim()
                        else -> "Batch"
                    }
                    batch.add(newEpisode(href) { this.name = name })
                } else if (href.contains("/episode/")) {
                    val epNum = Regex("(?i)episode\\s*0*(\\d+)").find(label)
                        ?.groupValues?.get(1)?.toIntOrNull()
                        ?: Regex("(?i)episode-0*(\\d+)").find(href)
                            ?.groupValues?.get(1)?.toIntOrNull()
                    satuan.add(newEpisode(href) {
                        episode = epNum
                        name = epNum?.let { "Episode $it" }
                            ?: label.replace(
                                Regex("(?i)\\s*subtitle indonesia\\s*$"), ""
                            ).trim().ifBlank { null }
                    })
                }
            }
        }
        val episodes = when {
            satuan.isNotEmpty() -> satuan.distinctBy { it.data }
                .sortedBy { it.episode ?: Int.MAX_VALUE }
            batch.isNotEmpty() -> batch.distinctBy { it.data }
            type == TvType.AnimeMovie ->
                listOf(newEpisode(url) { episode = 1; name = title })
            else -> emptyList()
        }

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
            found = emitLink(src, "$mainUrl/", Qualities.Unknown.value, subtitleCallback, callback) || found
        }

        found = loadMirrors(doc, data, seen, subtitleCallback, callback) || found

        for (li in doc.select("div.download li")) {
            val quality = Regex("(\\d{3,4})[pP]").find(li.select("strong").text())
                ?.groupValues?.get(1)?.toIntOrNull() ?: Qualities.Unknown.value
            for (anchor in li.select("a[href]")) {
                val href = resolveUrl(anchor.attr("href"))
                if (!href.startsWith("http") || href.contains("javascript", true)) continue
                if (!seen.add(href)) continue
                // Download anchors are often shortlinks; resolve the
                // redirect first, then apply the captcha-host check.
                var target = runCatching {
                    app.get(href, headers = mapOf(
                        "User-Agent" to ua, "Referer" to "$mainUrl/"
                    )).url
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: href
                if (target.startsWith(mainUrl) || isCaptchaHost(target)) continue
                if (!seen.add(target) && target != href) continue
                if (target.contains("acefile" + ".co")) {
                    Regex("(?:/f/|/file/)(\\w+)").find(target)?.let {
                        target = "https://acefile" + ".co/player/${it.groupValues[1]}"
                    }
                }
                found = emitLink(target, "$mainUrl/", quality, subtitleCallback, callback) || found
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
        val mirrors = doc.select(
            "div.mirrorstream > ul > li a[data-content], div.mirrorstream a[data-content]"
        ).distinctBy { it.attr("data-content") }
        if (mirrors.isEmpty()) return false
        // The nonce/embed actions live in the __x__nonce script; other
        // admin-ajax scripts on the page must not win.
        val scripts = doc.select("script").map { it.data() }.filter { it.isNotBlank() }
        val candidates = scripts.filter { it.contains("__x__nonce") } +
            scripts.filter { it.contains("mirrorstream") && !it.contains("__x__nonce") } +
            scripts.filter { it.contains("admin-ajax") }.reversed()
        var nonceAction: String? = null
        var embedAction: String? = null
        for (script in candidates) {
            nonceAction = Regex("""data:\{action:"([^"]+)"""").find(script)
                ?.groupValues?.get(1)
                ?: Regex("""action:\s*"([a-f0-9]{32})"""").find(script)
                    ?.groupValues?.get(1)
            embedAction = Regex("""nonce:[^,]+,action:"([^"]+)"""").find(script)
                ?.groupValues?.get(1)
                ?: Regex("""nonce[^,]*,\s*action:\s*"([a-f0-9]{32})"""")
                    .find(script)?.groupValues?.get(1)
            if (nonceAction != null && embedAction != null) break
        }
        if (nonceAction == null || embedAction == null) return false

        val ajaxUrl = "$mainUrl/wp-admin/admin-ajax.php"
        val headers = mapOf(
            "User-Agent" to ua,
            "Referer" to pageUrl,
            "X-Requested-With" to "XMLHttpRequest",
        )
        val nonceText = runCatching {
            app.post(ajaxUrl, data = mapOf("action" to nonceAction), headers = headers).text
        }.getOrNull() ?: return false
        val nonce = Regex(""""data"\s*:\s*"([^"]+)"""").find(nonceText)
            ?.groupValues?.get(1)
            ?: nonceText.trim().takeIf { it.length in 8..64 && !it.contains("<") }
            ?: return false

        var found = false
        for (anchor in mirrors) {
            val label = anchor.text().trim()
            if (label.contains("mega", true) || isCaptchaHost(label)) continue
            val decoded = runCatching {
                String(Base64.decode(anchor.attr("data-content"), Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull() ?: continue
            val id = Regex(""""id"\s*:\s*"?(\d+)"?""").find(decoded)?.groupValues?.get(1)
                ?: continue
            val i = Regex(""""i"\s*:\s*"?(\d+)"?""").find(decoded)?.groupValues?.get(1)
                ?: continue
            val q = Regex(""""q"\s*:\s*"?([^",}]+)"?""").find(decoded)
                ?.groupValues?.get(1)?.trim() ?: continue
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
                ?.groupValues?.get(1)
            val embedHtml = encoded?.let {
                runCatching {
                    String(Base64.decode(it, Base64.DEFAULT), Charsets.UTF_8)
                }.getOrNull()
            } ?: embedText
            val src = Jsoup.parse(embedHtml).select("iframe").firstOrNull()
                ?.let { resolveUrl(it.attr("data-src").ifEmpty { it.attr("src") }) }
                ?.takeIf { it.startsWith("http") }
                ?: Regex("""(?i)(?:src|file)["']?\s*[:=]\s*["'](https?://[^"']+)""")
                    .find(embedHtml.replace("\\/", "/"))
                    ?.groupValues?.get(1)?.let { resolveUrl(it) }
                ?: continue
            if (src.isBlank() || src.startsWith(mainUrl) || !seen.add(src)) continue
            found = emitLink(src, "$mainUrl/", quality, subtitleCallback, callback) || found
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
        val emitted = collected.isNotEmpty()
        return emitted
    }
}

/**
 * Mirror hosts the built-in extractor list does not cover (it has
 * desustream.me/odchan, /arcg, /desudrive, /odvip only). Without
 * these, loadExtractor drops every desustream mirror link.
 */
class DesuMoedesu : JWPlayer() {
    override val name = "Moedesu"
    override val mainUrl = "https://desustream.me/moedesu/"
}

class DesuBetaPlayer : JWPlayer() {
    override val name = "DesuBeta"
    override val mainUrl = "https://desustream.me/beta/"
}

class DesuHdPlayer : JWPlayer() {
    override val name = "Desudesuhd"
    override val mainUrl = "https://desustream.me/desudesuhd/"
}

class DesustreamInfoPlayer : JWPlayer() {
    override val name = "DesustreamInfo"
    override val mainUrl = "https://desustream.info"
}

class UpdesuPlayer : JWPlayer() {
    override val name = "Updesu"
    override val mainUrl = "https://desustream.info/dstream/updesu"
}

class OdvidhidePlayer : Filesim() {
    override val name = "Odvidhide"
    override var mainUrl = "https://odvidhide.com"
}
