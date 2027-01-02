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
import com.lagradost.cloudstream3.amap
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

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

    private suspend fun fetch(url: String, timeout: Long = 15L): Document {
        val res = app.get(
            url,
            headers = mapOf("User-Agent" to ua, "Referer" to "$mainUrl/"),
            timeout = timeout,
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

    /** Validation tier for a candidate stream URL. */
    private enum class Tier { GOOD, UNKNOWN, DEAD }

    /**
     * Collects candidate links instead of emitting on sight: the
     * player gets them best-first in one flush when loadLinks
     * returns, and links that merely timed out during validation
     * (UNKNOWN) are only emitted when nothing validated GOOD.
     * Clearly dead links (403/404/HTML challenge) never emit.
     */
    private class Collector(private val callback: (ExtractorLink) -> Unit) {
        val seen: MutableSet<String> =
            Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        private val good =
            Collections.synchronizedList(mutableListOf<Pair<Int, ExtractorLink>>())
        private val fallback =
            Collections.synchronizedList(mutableListOf<Pair<Int, ExtractorLink>>())
        @Volatile var closed = false
        val firstGoodAt = AtomicLong(0)

        fun goodCount(): Int = good.size
        fun isEmpty(): Boolean = good.isEmpty() && fallback.isEmpty()

        fun offer(link: ExtractorLink, tier: Tier, score: Int) {
            if (closed || tier == Tier.DEAD) return
            if (!seen.add("link:" + link.url)) return
            if (tier == Tier.GOOD) {
                good.add(score to link)
                firstGoodAt.compareAndSet(0, System.currentTimeMillis())
            } else {
                fallback.add(score to link)
            }
        }

        fun flush(): Int {
            closed = true
            val chosen = synchronized(good) { good.toList() }
                .sortedByDescending { it.first }.map { it.second }
                .ifEmpty {
                    synchronized(fallback) { fallback.toList() }
                        .sortedByDescending { it.first }.take(2).map { it.second }
                }
            var emitted = 0
            for (link in chosen) {
                runCatching { callback(link); emitted++ }
            }
            return emitted
        }
    }

    private fun qualityScore(quality: Int): Int = when (quality) {
        720 -> 100
        480 -> 90
        1080 -> 85
        360 -> 70
        Qualities.Unknown.value -> 60
        else -> 65
    }

    private fun hostScore(text: String): Int {
        val t = text.lowercase()
        return when {
            "desustream" in t || "moedesu" in t || "odvip" in t ||
                "updesu" in t || "desudesu" in t -> 30
            "pixeldrain" in t -> 25
            "acefile" in t -> 20
            "vidhide" in t || "filemoon" in t || "streamwish" in t ||
                "odvidhide" in t -> 15
            "mediafire" in t -> 10
            else -> 5
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val doc = runCatching { fetch(data, timeout = 8L) }.getOrNull() ?: return false
        val collector = Collector(callback)
        val safeSubtitles: (SubtitleFile) -> Unit = { sub ->
            if (!collector.closed) runCatching { subtitleCallback(sub) }
        }
        try {
            // Phase 1 (streaming): default iframe + mirrors in
            // parallel, but return as soon as enough validated links
            // exist. Straggler hosts are cancelled, never awaited:
            // blocking network calls ignore coroutine cancellation,
            // so joining them was what kept the spinner alive.
            val iframeSrcs = doc
                .select("div.responsive-embed-stream iframe[src], iframe[src]")
                .map { resolveUrl(it.attr("src")) }
                .filter { it.isNotBlank() && !it.startsWith(mainUrl) && !isCaptchaHost(it) }
                .distinct()
                .take(3)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val jobs = mutableListOf<Job>()
            if (iframeSrcs.isNotEmpty()) {
                jobs += scope.launch {
                    iframeSrcs.amap { src ->
                        if (collector.seen.add("src:$src")) {
                            guard {
                                emitLink(
                                    src, "$mainUrl/", Qualities.Unknown.value,
                                    safeSubtitles, collector,
                                )
                            }
                        }
                    }
                }
            }
            jobs += scope.launch {
                guard { loadMirrors(doc, data, collector, safeSubtitles) }
            }
            awaitLinks(jobs, collector, capMs = 9_000L, target = 3, graceMs = 2_000L)
            jobs.forEach { it.cancel() }

            // Phase 2 (download hosts) only when streaming produced
            // nothing at all. With any mirror link present the slow
            // shortlink/file-host chain is skipped entirely.
            if (collector.isEmpty()) {
                val anchors = mutableListOf<Pair<String, Int>>()
                for (li in doc.select("div.download li")) {
                    val quality = Regex("(\\d{3,4})[pP]")
                        .find(li.select("strong").text())
                        ?.groupValues?.get(1)?.toIntOrNull()
                        ?: Qualities.Unknown.value
                    for (anchor in li.select("a[href]")) {
                        val href = resolveUrl(anchor.attr("href"))
                        if (!href.startsWith("http") ||
                            href.contains("javascript", true)
                        ) continue
                        anchors.add(href to quality)
                    }
                }
                val tasks = anchors.distinctBy { it.first }
                    .sortedByDescending {
                        hostScore(it.first) * 10 + qualityScore(it.second)
                    }
                    .take(10)
                if (tasks.isNotEmpty()) {
                    val gate = Semaphore(6)
                    val downloadJob = scope.launch {
                        tasks.amap { (href, quality) ->
                            gate.withPermit {
                                guard {
                                    resolveDownload(
                                        href, quality, collector, safeSubtitles,
                                    )
                                }
                            }
                        }
                    }
                    awaitLinks(
                        listOf(downloadJob), collector,
                        capMs = 8_000L, target = 2, graceMs = 800L,
                    )
                    downloadJob.cancel()
                }
            }
        } catch (e: CancellationException) {
            collector.flush()
            throw e
        } catch (e: Exception) {
            // Fall through and emit whatever was collected.
        }
        return collector.flush() > 0
    }

    /**
     * Wait only until enough GOOD links exist (plus a short grace
     * window for a better one), the cap expires, or every job ends.
     */
    private suspend fun awaitLinks(
        jobs: List<Job>,
        collector: Collector,
        capMs: Long,
        target: Int,
        graceMs: Long,
    ) {
        val start = System.currentTimeMillis()
        while (true) {
            val now = System.currentTimeMillis()
            val good = collector.goodCount()
            if (good >= target) break
            val first = collector.firstGoodAt.get()
            if (good >= 1 && first > 0 && now - first >= graceMs) break
            if (now - start >= capMs) break
            if (jobs.all { it.isCompleted }) break
            delay(100)
        }
    }

    /** Run one host task; a dead host must never crash loadLinks. */
    private suspend fun guard(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Host failed; other parallel hosts still emit.
        }
    }

    private suspend fun resolveDownload(
        href: String,
        quality: Int,
        collector: Collector,
        subtitleCallback: (SubtitleFile) -> Unit,
    ) {
        // Download anchors are often shortlinks; resolve the redirect
        // first, then apply the captcha-host check. Captcha/safelink
        // hosts are skipped, never bypassed.
        var target = runCatching {
            app.get(
                href,
                headers = mapOf("User-Agent" to ua, "Referer" to "$mainUrl/"),
                timeout = 4L,
            ).url
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: href
        if (target.startsWith(mainUrl) || isCaptchaHost(target)) return
        if (!collector.seen.add("src:$target")) return
        if (target.contains("acefile" + ".co")) {
            Regex("(?:/f/|/file/)(\\w+)").find(target)?.let {
                target = "https://acefile" + ".co/player/${it.groupValues[1]}"
            }
        }
        emitLink(target, "$mainUrl/", quality, subtitleCallback, collector)
    }

    private suspend fun loadMirrors(
        doc: Document,
        pageUrl: String,
        collector: Collector,
        subtitleCallback: (SubtitleFile) -> Unit,
    ) {
        val mirrors = doc.select(
            "div.mirrorstream > ul > li a[data-content], div.mirrorstream a[data-content]"
        ).distinctBy { it.attr("data-content") }
        if (mirrors.isEmpty()) return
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
        if (nonceAction == null || embedAction == null) return

        val ajaxUrl = "$mainUrl/wp-admin/admin-ajax.php"
        val headers = mapOf(
            "User-Agent" to ua,
            "Referer" to pageUrl,
            "X-Requested-With" to "XMLHttpRequest",
        )
        val nonceText = runCatching {
            app.post(
                ajaxUrl,
                data = mapOf("action" to nonceAction),
                headers = headers,
                timeout = 5L,
            ).text
        }.getOrNull() ?: return
        val nonce = Regex(""""data"\s*:\s*"([^"]+)"""").find(nonceText)
            ?.groupValues?.get(1)
            ?: nonceText.trim().takeIf { it.length in 8..64 && !it.contains("<") }
            ?: return

        data class MirrorTask(
            val id: String, val i: String, val q: String,
            val quality: Int, val label: String,
        )

        // Fast/reliable hosts first, 720p preferred over 1080p (heavy
        // and more often dead); only the best few mirrors are tried.
        val tasks = mirrors.mapNotNull { anchor ->
            val label = anchor.text().trim()
            if (label.contains("mega", true) || isCaptchaHost(label)) {
                return@mapNotNull null
            }
            val decoded = runCatching {
                String(Base64.decode(anchor.attr("data-content"), Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull() ?: return@mapNotNull null
            val id = Regex(""""id"\s*:\s*"?(\d+)"?""").find(decoded)?.groupValues?.get(1)
                ?: return@mapNotNull null
            val i = Regex(""""i"\s*:\s*"?(\d+)"?""").find(decoded)?.groupValues?.get(1)
                ?: return@mapNotNull null
            val q = Regex(""""q"\s*:\s*"?([^",}]+)"?""").find(decoded)
                ?.groupValues?.get(1)?.trim() ?: return@mapNotNull null
            val quality = Regex("(\\d{3,4})").find(q)?.groupValues?.get(1)?.toIntOrNull()
                ?: Qualities.Unknown.value
            MirrorTask(id, i, q, quality, label)
        }.sortedByDescending {
            hostScore(it.label) * 10 + qualityScore(it.quality)
        }.take(10)

        // All chosen mirrors resolve concurrently; awaitLinks stops
        // waiting once enough validated links exist.
        val gate = Semaphore(10)
        tasks.amap { task ->
            gate.withPermit {
                guard {
                    if (collector.closed) return@guard
                    val embedText = runCatching {
                        app.post(
                            ajaxUrl,
                            data = mapOf(
                                "id" to task.id, "i" to task.i, "q" to task.q,
                                "nonce" to nonce, "action" to embedAction,
                            ),
                            headers = headers,
                            timeout = 5L,
                        ).text
                    }.getOrNull() ?: return@guard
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
                        ?: return@guard
                    if (src.isBlank() || src.startsWith(mainUrl) ||
                        isCaptchaHost(src) || !collector.seen.add("src:$src")
                    ) return@guard
                    emitLink(src, "$mainUrl/", task.quality, subtitleCallback, collector)
                }
            }
        }
    }

    /**
     * Strict liveness check with the exact headers the player will
     * send: a small range GET (never a full download), status and
     * body sniffed. 200/206 with a real playlist/video signature is
     * GOOD; error statuses and HTML/JSON challenge pages are DEAD;
     * timeouts/5xx are UNKNOWN and only used as last-resort fallback.
     * The old HEAD check kept timeout/405/5xx links, which then
     * failed in the player as ERROR_CODE_IO_BAD_HTTP_STATUS.
     */
    private fun validate(url: String, headers: Map<String, String>): Tier {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 3_000
                readTimeout = 3_000
                instanceFollowRedirects = true
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=0-2047")
                for ((key, value) in headers) {
                    if (!key.equals("host", true) &&
                        !key.equals("content-length", true) &&
                        !key.equals("range", true)
                    ) {
                        setRequestProperty(key, value)
                    }
                }
                if (headers.keys.none { it.equals("user-agent", true) }) {
                    setRequestProperty("User-Agent", ua)
                }
            }
            when (val code = conn.responseCode) {
                200, 206 -> {
                    val type = conn.contentType?.lowercase().orEmpty()
                    val buffer = ByteArray(2048)
                    var read = 0
                    conn.inputStream.use { stream ->
                        while (read < buffer.size) {
                            val n = stream.read(buffer, read, buffer.size - read)
                            if (n <= 0) break
                            read += n
                        }
                    }
                    val head = String(buffer, 0, read, Charsets.ISO_8859_1)
                    val isM3u8 = url.contains(".m3u8", true) ||
                        type.contains("mpegurl")
                    when {
                        isM3u8 ->
                            if (head.contains("#EXTM3U")) Tier.GOOD else Tier.DEAD
                        type.contains("text/html") ||
                            head.contains("<html", true) ||
                            head.trimStart().startsWith("<!DOCTYPE", true) ->
                            Tier.DEAD
                        head.length >= 8 && head.substring(4, 8) == "ftyp" ->
                            Tier.GOOD
                        type.startsWith("video/") ||
                            type.contains("octet-stream") -> Tier.GOOD
                        type.contains("application/json") -> Tier.DEAD
                        else -> Tier.UNKNOWN
                    }
                }
                400, 401, 403, 404, 410, 451 -> Tier.DEAD
                else -> Tier.UNKNOWN
            }
        } catch (e: Exception) {
            Tier.UNKNOWN
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /**
     * Build the final link with the same UA/referer the player will
     * send (extractor links often lack a UA, so the player used its
     * own and CDNs answered 403), validate it, and hand it to the
     * collector with its tier and score.
     */
    private suspend fun offerValidated(
        collector: Collector,
        source: String,
        linkName: String,
        url: String,
        type: ExtractorLinkType,
        referer: String,
        quality: Int,
        linkHeaders: Map<String, String>,
        extractorData: String?,
    ) {
        if (collector.closed) return
        val headers = if (linkHeaders.keys.any { it.equals("user-agent", true) }) {
            linkHeaders
        } else {
            linkHeaders + ("User-Agent" to ua)
        }
        val checkHeaders = headers +
            (referer.takeIf { it.isNotBlank() }
                ?.let { mapOf("Referer" to it) } ?: emptyMap())
        val tier = validate(url, checkHeaders)
        val link = newExtractorLink(source, linkName, url, type) {
            this.referer = referer
            this.quality = quality
            this.headers = headers
            this.extractorData = extractorData
        }
        collector.offer(
            link, tier,
            qualityScore(quality) + hostScore("$linkName $url"),
        )
    }

    private suspend fun emitLink(
        url: String,
        referer: String,
        quality: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
        collector: Collector,
    ) {
        if (collector.closed || isCaptchaHost(url)) return
        Regex("pixeldrain" + "\\.com/(?:u|api/file)/([A-Za-z0-9]+)").find(url)?.let { match ->
            val direct = "https://pixeldrain" +
                ".com/api/file/${match.groupValues[1]}?download"
            offerValidated(
                collector, name, "PixelDrain", direct, ExtractorLinkType.VIDEO,
                referer, quality, mapOf("User-Agent" to ua), null,
            )
            return
        }
        if (url.contains(".mp4", true) || url.contains(".mkv", true) ||
            url.contains(".m3u8", true)
        ) {
            offerValidated(
                collector, name, name, url,
                if (url.contains(".m3u8", true)) {
                    ExtractorLinkType.M3U8
                } else {
                    ExtractorLinkType.VIDEO
                },
                referer, quality, mapOf("User-Agent" to ua), null,
            )
            return
        }
        val collected = Collections.synchronizedList(mutableListOf<ExtractorLink>())
        withTimeoutOrNull(5_000L) {
            try {
                loadExtractor(url, referer, subtitleCallback) { link ->
                    collected.add(link)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Extractor failed; fall through with whatever it gave.
            }
        }
        if (collector.closed) return
        collected.toList().distinctBy { it.url }.amap { link ->
            guard {
                offerValidated(
                    collector, link.source, link.name, link.url, link.type,
                    link.referer ?: referer,
                    if (quality != Qualities.Unknown.value) quality else link.quality,
                    link.headers, link.extractorData,
                )
            }
        }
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
