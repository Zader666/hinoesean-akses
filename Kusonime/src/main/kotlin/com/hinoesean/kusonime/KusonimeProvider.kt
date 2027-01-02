package com.hinoesean.kusonime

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
 * Kusonime (kusonime.cc) — Next.js anime streaming, Indonesian subtitles.
 * No adult filter (user decision).
 *
 * Probed live from the VM 2027-01-02 (HTTP 200, no Cloudflare challenge):
 *  - Home: h2 sections "Rekomendasi Anime" (.astryx-card poster cards,
 *    overlay anchor aria-label=title href=/series/<slug>, img alt=title)
 *    and "Updatan Terbaru" (li.astryx-item with poster img + /watch/ anchor,
 *    normalised to /series/<slug>). "Sedang Populer" is a text-only list
 *    (no posters) and is skipped. Only h2 switches section, so headings
 *    inside cards never reset it.
 *  - Listing /anime?page=N and /popular?page=N: .astryx-card cards.
 *  - Search: JSON API /api/search?q=&page=1 -> data[] {title, slug, poster,
 *    type, status} (same backend shape as Kuronime).
 *  - Detail /series/<slug>: h1, /genre/ links, episode anchors
 *    /watch/<slug>-episode-<n>-subtitle-indonesia (anchor text = number).
 *  - Episode /watch/<...>: streaming servers in the RSC payload as
 *    [{"label":"hd-1","url":"https://www.blogger.com/video.g?token=..."},
 *     {"label":"hd-3","url":"https://vkspeed.com/embed-....html"}],
 *    JSON-LD embedUrl, plus a download grid (PixelDrain / GoFile / AceFile /
 *    Buzzheavier / Mirrored, quality in anchor text "480p — buzz").
 *    PixelDrain direct, GoFile guest API, embeds/downloads via CloudStream
 *    extractors; all candidates parallel + liveness-validated, loadLinks
 *    returns shortly after the first live link. Safelinks skipped.
 */
class KusonimeProvider : MainAPI() {
    override var mainUrl = "https://kusonime.cc"
    override var name = "Kusonime"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    override val mainPage = mainPageOf(
        "home" to "Beranda",
        "$mainUrl/anime?page=" to "Anime",
        "$mainUrl/popular?page=" to "Populer",
    )

    /** /watch/<slug>-episode-<n>-subtitle-indonesia -> /series/<slug>. */
    private fun seriesUrl(href: String): String {
        if (href.contains("/series/")) return href
        var slug = href.substringAfter("/watch/").trim('/')
        slug = slug
            .replace(Regex("(?i)-episode-\\d+.*$"), "")
            .replace(Regex("(?i)-subtitle-indonesia$"), "")
            .replace(Regex("(?i)-sub-indo$"), "")
        return if (slug.isEmpty() || slug.contains('/')) href else "$mainUrl/series/$slug"
    }

    private fun cardFrom(container: Element): SearchResponse? {
        val anchor = container.select("a[href^=/series/], a[href^=/watch/]")
            .firstOrNull() ?: return null
        val poster = posterOf(container) ?: return null
        // Updatan cards link /watch/<episode-slug>, whose slug can be
        // LONGER than the series slug (Majutsu...-ikeru-densetsu-to-naru
        // episode 1 vs series ...-ikeru; stripping "-episode-1" 404s,
        // verified live 2027-01-02, 1 of 10 Updatan cards). The site's
        // own poster file is named by series slug
        // (/posters/<series-slug>.jpg, 142/142 listing cards checked),
        // so prefer it for watch links; external posters fall back to
        // stripping the episode suffix.
        val rawHref = resolveUrl(anchor.attr("href"))
        val posterSlug = Regex("/posters/([a-z0-9][a-z0-9-]*)\\.(?:jpg|jpeg|png|webp)")
            .find(poster)?.groupValues?.get(1)
        val href = if (rawHref.contains("/watch/") && posterSlug != null) {
            "$mainUrl/series/$posterSlug"
        } else {
            seriesUrl(rawHref)
        }
        if (!href.startsWith("$mainUrl/series/")) return null
        val imgAlt = container.select("img").firstOrNull()?.attr("alt")?.trim().orEmpty()
        val title = cleanTitle(
            anchor.attr("aria-label").trim()
                .ifBlank { imgAlt }
                .ifBlank { anchor.text().trim() }
                .replace(Regex("(?i)\\s*Episode\\s*\\d+.*$"), "")
        )
        if (title.length < 2) return null
        // Card badge "Ep 12ONA<Title>" / "Episode 1MovieAdmin" carries
        // the real type; title-only detection missed movies without
        // "Movie" in the name (BanG Dream! Ave Mujica: Prima Aurora).
        val badge = Regex("(?i)(?:Ep|Episode)\\s*\\d+(?:\\.\\d+)?(Movie|Special|OVA|ONA|TV)")
            .find(container.text())?.groupValues?.get(1)
        val type = when {
            badge.equals("Movie", true) || title.contains(" Movie", true) ->
                TvType.AnimeMovie
            badge.equals("OVA", true) || badge.equals("ONA", true) ||
                badge.equals("Special", true) -> TvType.OVA
            else -> TvType.Anime
        }
        return newAnimeSearchResponse(title, href, type) {
            posterUrl = poster
        }
    }

    private fun cardsIn(root: Element): List<SearchResponse> {
        val seen = mutableSetOf<String>()
        return root.select(".astryx-card, li.astryx-item")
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
        val known = listOf("Rekomendasi Anime", "Updatan Terbaru")
        val bySection = linkedMapOf<String, MutableList<SearchResponse>>()
        var current: String? = null
        // Only h2 headings switch section; headings inside cards must not.
        for (element in doc.select("h2, .astryx-card, li.astryx-item")) {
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
                typeText.contains("OVA", true) || typeText.contains("ONA", true) ||
                    typeText.contains("Special", true) -> TvType.OVA
                else -> TvType.Anime
            }
            results.add(
                newAnimeSearchResponse(title, href, type) {
                    posterUrl = posterUrl(item.optString("poster").takeIf { it.isNotBlank() })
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
        // Banner bug fix (v3): the old scan took the first /posters/ image
        // reachable from any img parent, which could be a recommendation
        // card, so the same banner showed on different titles. The site
        // itself serves a correct per-title poster (alt="<title>" /
        // alt="Latar <title>", file /posters/<slug>.jpg, verified live
        // 2027-01-02) and a per-slug og-image; match both to this slug
        // and reject anything else instead of showing a wrong banner.
        val slug = url.substringAfter("/series/").trim('/').substringBefore("?")
        val ogImage = posterUrl(
            doc.select("meta[property=og:image]").firstOrNull()?.attr("content")
        )?.takeIf { slug.isEmpty() || it.contains("slug=$slug") }
        fun altPoster(requireSlugFile: Boolean): String? =
            doc.select("img").firstNotNullOfOrNull { img ->
                val alt = img.attr("alt").trim()
                if (alt != title && alt != "Latar $title") {
                    null
                } else {
                    listOf("src", "data-src", "data-lazy-src")
                        .firstNotNullOfOrNull { attr -> posterUrl(img.attr(attr)) }
                        ?.takeIf {
                            !requireSlugFile ||
                                (it.contains("/posters/") &&
                                    (slug.isEmpty() || it.contains("/posters/$slug.")))
                        }
                }
            }
        // Pass 1 slug-named poster file; pass 2 alt-exact poster on an
        // external host (Bleach Kashin-tan / One Piece: Heroines use
        // i*.wp.com posters; alt is exactly this title, ad banners and
        // recommendation cards cannot match). Og-image stays last.
        val poster = altPoster(requireSlugFile = true)
            ?: altPoster(requireSlugFile = false)
            ?: doc.select("img").firstNotNullOfOrNull { img ->
                listOf("src", "data-src", "data-lazy-src")
                    .firstNotNullOfOrNull { attr -> posterUrl(img.attr(attr)) }
                    ?.takeIf { slug.isNotEmpty() && it.contains("/posters/$slug.") }
            } ?: ogImage
        val background = ogImage ?: poster
        val plot = doc.select("meta[property=og:description]").firstOrNull()
            ?.attr("content")?.trim()?.takeIf { it.isNotBlank() }
        val tags = doc.select("a[href^=/genre/]").map { it.text().trim() }
            .filter { it.isNotEmpty() }.distinct()
        val bodyText = doc.body().text()
        // Detail badge renders as "<Status><Type><Title>" in body text
        // (e.g. "CompletedMovieKobayashi-san...", "OngoingTVTougen...",
        // verified 10/10 titles 2027-01-02). The old "Anime Movie"
        // check never matched, so movies without "Movie" in the title
        // showed as 1-episode series.
        val badge = Regex("(Ongoing|Completed)(Movie|TV|OVA|ONA|Special|Music)")
            .find(bodyText)
        val status = if (badge?.groupValues?.get(1) == "Ongoing" ||
            (badge == null && bodyText.contains("Ongoing"))
        ) {
            ShowStatus.Ongoing
        } else {
            ShowStatus.Completed
        }
        val isMovie = badge?.groupValues?.get(2) == "Movie" ||
            title.contains(" Movie", true)

        // Anchor text carries fractional numbers ("7.5" recap episode,
        // slug ...-episode-7-5-...); the slug regex alone collapsed it
        // to a duplicate "Episode 7" (Solo Leveling, verified live).
        val episodeMap = linkedMapOf<String, Float?>()
        for (anchor in doc.select("a[href^=/watch/]")) {
            val href = resolveUrl(anchor.attr("href"))
            val epNum = anchor.text().trim().toFloatOrNull()
                ?: Regex("(?i)(?:episode|ep)[-\\s]?(\\d+)(?:-(\\d+))?")
                    .find(href.substringAfter("/watch/"))
                    ?.let { match ->
                        val whole = match.groupValues[1]
                        val frac = match.groupValues[2]
                        if (frac.isEmpty()) whole.toFloatOrNull()
                        else "$whole.$frac".toFloatOrNull()
                    }
            if (href !in episodeMap || episodeMap[href] == null) {
                episodeMap[href] = epNum
            }
        }
        val episodes = episodeMap.entries
            .sortedBy { it.value ?: Float.MAX_VALUE }
            .map { (href, epNum) ->
                newEpisode(href) {
                    name = when {
                        epNum == null -> "Episode"
                        epNum % 1f == 0f -> "Episode ${epNum.toInt()}"
                        else -> "Episode $epNum"
                    }
                    episode = epNum?.toInt()
                }
            }
        // A dead/unknown slug serves the generic 404 page (title
        // "Kusonime — Nonton Anime", no poster, no episodes); never
        // present it as a real series.
        if (episodes.isEmpty() && poster == null) return null

        return if (isMovie && episodes.size <= 1) {
            newMovieLoadResponse(
                title, url, TvType.AnimeMovie,
                episodes.firstOrNull()?.data ?: url,
            ) {
                posterUrl = poster
                backgroundPosterUrl = background
                this.plot = plot
                this.tags = tags
            }
        } else {
            newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
                posterUrl = poster
                backgroundPosterUrl = background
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
        val unescaped = text.replace("\\\"", "\"").replace("\\/", "/")

        // Streaming servers: [{"label":"hd-1","url":"https://..."}, ...]
        Regex(
            "\"label\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"url\"\\s*:\\s*\"(https?://[^\"]+)\""
        ).findAll(unescaped).forEach { match ->
            mirrors.add(
                Mirror(match.groupValues[2], match.groupValues[1], Qualities.Unknown.value)
            )
        }
        // Kuronime-style streamingLinks object, if the backend emits it here.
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
        Regex("\"embedUrl\"\\s*:\\s*\"(https?://[^\"]+)\"")
            .findAll(unescaped).forEach { match ->
                mirrors.add(Mirror(match.groupValues[1], name, Qualities.Unknown.value))
            }

        Regex("https" + "?://[^\\s\"'<>\\\\]+").findAll(unescaped).forEach { match ->
            val url = match.value.trimEnd('"', ',', ']', ')')
            if (listOf(
                    "blogger.com/video.g", "vkspeed.com", "xtwap", "pixeldrain.com",
                    "gofile.io/d/", "acefile.co", "buzzheavier.com", "mirrored.to",
                    "mediafire.com", "krakenfiles.com", "filemoon", "streamwish",
                    "vidhide", "dood", "mp4upload", "yourupload", "streamtape",
                    "mixdrop", "voe.sx", "filelions", "uqload", "streamruby",
                    "luluvdo", "playhide", "embedwish", "filedon.co",
                    "abyssplayer.com", "hlswish", "swishsrv", "obeywish",
                    "upbolt.to", "kotaksb", "bioskop.si", "streamapi",
                ).any { url.contains(it, true) } ||
                listOf(".mp4", ".mkv", ".m3u8").any {
                    url.substringBefore("?").endsWith(it, true)
                }
            ) {
                mirrors.add(Mirror(url, name, Qualities.Unknown.value))
            }
        }
        val doc = Jsoup.parse(text, data)
        // Download grid + direct server anchors.
        for (anchor in doc.select("a[href]")) {
            val href = resolveUrl(anchor.attr("href"))
            if (!href.startsWith("http") || href.startsWith(mainUrl)) continue
            val host = listOf(
                "pixeldrain.com", "gofile.io", "acefile.co",
                "buzzheavier.com", "mirrored.to", "mediafire.com",
                "blogger.com", "vkspeed.com", "xtwap", "krakenfiles.com",
                "filemoon", "streamwish", "vidhide", "dood", "mp4upload",
                "yourupload", "streamtape", "mixdrop", "voe.sx", "filelions",
                "uqload", "streamruby", "luluvdo", "playhide", "embedwish",
                "filedon.co", "abyssplayer.com", "hlswish", "swishsrv",
                "obeywish", "upbolt.to", "kotaksb", "bioskop.si", "streamapi",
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

    /** Next.js image proxy /_next/image?url=<encoded original> -> original. */
    private fun posterUrl(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val decoded = if (raw.contains("/_next/image")) {
            val param = raw.substringAfter("url=", "").substringBefore("&")
            try {
                URLDecoder.decode(param, "UTF-8")
            } catch (e: Exception) {
                param
            }
        } else {
            raw
        }
        val resolved = resolveUrl(decoded)
        return resolved.takeIf { it.startsWith("http") }
    }

    private fun posterOf(scope: Element): String? =
        scope.select("img").firstNotNullOfOrNull { img ->
            listOf("src", "data-src", "data-lazy-src")
                .firstNotNullOfOrNull { attr -> posterUrl(img.attr(attr)) }
        }

    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("(?i)\\s*Subtitle Indonesia.*$"), "")
        .replace(Regex("(?i)\\s*Sub Indo.*$"), "")
        .replace(Regex("(?i)\\s*[—-]\\s*Kusonime.*$"), "")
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

    private enum class Liveness { ALIVE, DEAD, UNKNOWN }

    /**
     * Light liveness check: range-GET of the first kilobyte. Only
     * 200/206 with a non-HTML body (HLS must be a real playlist) is
     * ALIVE. 404/410 is definitively DEAD and must never be emitted,
     * not even as a fallback (Kimetsu movie: Filedon 404 + PixelDrain
     * 404, v3 still emitted the dead PixelDrain link). Anything else
     * (403, 5xx, timeout, network) is UNKNOWN: the player may still
     * succeed from the phone, so it stays a fallback candidate.
     */
    private suspend fun checkAlive(
        url: String,
        headers: Map<String, String>,
        referer: String?,
        isM3u8: Boolean,
    ): Liveness {
        if (!url.startsWith("http")) return Liveness.DEAD
        return try {
            withTimeoutOrNull(6_000) {
                val merged = LinkedHashMap(headers)
                if (merged.keys.none { it.equals("User-Agent", true) }) {
                    merged["User-Agent"] = ua
                }
                merged["Range"] = "bytes=0-1023"
                val res = app.get(url, headers = merged, referer = referer, timeout = 6L)
                when {
                    res.code == 404 || res.code == 410 -> Liveness.DEAD
                    res.code != 200 && res.code != 206 -> Liveness.UNKNOWN
                    else -> {
                        val contentType = (res.headers["Content-Type"]
                            ?: res.headers["content-type"]).orEmpty().lowercase()
                        when {
                            contentType.contains("text/html") -> Liveness.DEAD
                            isM3u8 && !res.text.contains("#EXTM3U") ->
                                Liveness.DEAD
                            else -> Liveness.ALIVE
                        }
                    }
                }
            } ?: Liveness.UNKNOWN
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Liveness.UNKNOWN
        }
    }

    private suspend fun emitValidated(
        link: ExtractorLink,
        state: EmitState,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (state.closed.get()) return false
        return when (
            checkAlive(
                link.url,
                link.headers,
                link.referer,
                link.type == ExtractorLinkType.M3U8 ||
                    link.url.contains(".m3u8", true),
            )
        ) {
            Liveness.ALIVE -> state.tryEmit(link, callback)
            Liveness.UNKNOWN -> {
                state.addFallback(link)
                false
            }
            Liveness.DEAD -> false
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
            val deadline = startedAt + 35_000
            while (jobs.any { it.isActive } && System.currentTimeMillis() < deadline) {
                val now = System.currentTimeMillis()
                val first = state.firstAt.get()
                if (first > 0L && now - first > 4_000) break
                if (first == 0L && now - startedAt > 12_000 &&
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
                    // Player pages (xtwap etc.): scrape stream URLs first;
                    // the built-in extractor can burn its whole timeout on
                    // a 403 player page before scraping ever runs (v3).
                    val scraped = extractPageStreams(
                        iframe, pageUrl, server, quality, state, callback,
                        subtitleCallback, depth,
                    )
                    scraped || loadExtractorSafe(
                        iframe, pageUrl, server, quality, state, subtitleCallback, callback,
                    )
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
        // JSON form is "url":"https://..." (quote before the colon);
        // without the optional quote the Filedon signed URL was missed
        // and only a signature-truncated copy matched the mp4 scan
        // below (greedy up to the filename repeated in the query),
        // which the CDN rejects with 400. Verified live 2027-01-02 on
        // Kobayashi Movie: fixed extraction range-GETs 206.
        Regex("""(?:file|src|url)"?\s*[:=]\s*["']([^"']+)["']""")
            .findAll(unescaped).forEach { candidates.add(it.groupValues[1]) }
        Regex("""https?://[^\s"'<>\\]+?\.(?:mp4|mkv|m3u8)(?:\?[^\s"'<>\\]*)?""")
            .findAll(unescaped)
            .forEach { candidates.add(it.value) }
        Regex("https" + "?://[^\\s\"'<>\\\\]*googlevideo\\.com/videoplayback[^\\s\"'<>\\\\]*")
            .findAll(unescaped).forEach { candidates.add(it.value.trimEnd('"', ',', ']')) }
        Jsoup.parse(unescaped, url).select("a[href]").forEach { anchor ->
            val href = anchor.absUrl("href").ifBlank { resolveUrl(anchor.attr("href")) }
            if (href.startsWith("http") && !href.contains("mirrored.to") &&
                listOf(
                    "pixeldrain.com", "gofile.io", "mediafire.com", "acefile.co",
                    "buzzheavier.com", "krakenfiles.com", "filedon.co",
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
                            "filedon.co", "abyssplayer.com",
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
            val files = mutableListOf<Pair<String, String>>()
            for (key in children.keys()) {
                val file = children.optJSONObject(key) ?: continue
                if (file.optString("type") != "file") continue
                val fileName = file.optString("name")
                val link = file.optString("link")
                if (!link.startsWith("http")) continue
                if (listOf(".mp4", ".mkv", ".webm", ".m3u8")
                        .none { fileName.contains(it, true) }
                ) continue
                files.add(fileName to link)
            }
            var emitted = false
            for ((fileName, link) in files
                .sortedByDescending { getQualityFromName(it.first) }.take(4)
            ) {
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
        var token: String? = null
        repeat(2) {
            if (token == null) {
                try {
                    val text = app.post(
                        "https://api.gofile.io/accounts",
                        headers = mapOf("User-Agent" to ua, "X-BL" to "en-US"),
                        requestBody = ByteArray(0).toRequestBody(null),
                        timeout = 15L,
                    ).text
                    token = JSONObject(text).optJSONObject("data")
                        ?.optString("token")?.takeIf { it.isNotBlank() }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                }
            }
        }
        val finalToken = token ?: return null
        synchronized(goFileTokenLock) {
            goFileToken = finalToken
            goFileTokenAt = System.currentTimeMillis()
        }
        return finalToken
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
