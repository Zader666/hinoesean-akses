package com.hinoesean.oploverz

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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Oploverz (oploverz.xin) — anime/donghua/live-action sub Indo.
 * Catalog/search/detail/episodes come from the site's own open JSON API
 * (backapi.oploverz.ac/api: /series, /series?q=, /series?hot=true,
 * /series/{slug}, /series/{slug}/episodes, /episodes — verified
 * 2027-01-02). The API episode objects carry no stream/download URLs, so
 * loadLinks reads the episode page on oploverz.xin, whose SSR payload
 * lists streamUrl (Filedon embeds) and downloadUrl per format/quality
 * (Filedon / Vikingfile). Filedon embeds are scraped for the signed
 * direct mp4; Vikingfile sits behind a captcha and is skipped, never
 * bypassed. Blogger/GoFile/PixelDrain handled if a title uses them.
 * No adult filter (user choice 2027-01-02).
 */
class OploverzProvider : MainAPI() {
    override var mainUrl = "https://oploverz.xin"
    override var name = "Oploverz"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val hasQuickSearch = true
    override val supportedTypes =
        setOf(TvType.Anime, TvType.AnimeMovie, TvType.TvSeries, TvType.Movie)

    // Home sections mirror the site's "Rilis Terbaru" tabs
    // (ALL / Movie / BD / Donghua / Lainnya, screenshot 2027-01-02).
    // The API filters episodes by ?release=<tab value>; "Lainnya" is the
    // site dropdown holding Live Action/OVA/Special/ONA, merged here.
    // Verified 2027-01-02: Movie 264, BD 132, Donghua 12,
    // Live Action 19, OVA 13, Special 19, ONA 28 episode rows.
    override val mainPage = mainPageOf(
        "all" to "Rilis Terbaru",
        "Movie" to "Movie",
        "BD" to "BD",
        "Donghua" to "Donghua",
        "lainnya" to "Lainnya",
        "hot" to "Sedang Hangat",
    )

    private val api = "https://backapi.oploverz.ac/api"
    private val ua =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private suspend fun fetchText(url: String, referer: String? = null): String =
        app.get(
            url,
            headers = mapOf(
                "User-Agent" to ua,
                "Accept" to "application/json,text/html;q=0.9,*/*;q=0.8",
            ),
            referer = referer,
            timeout = 15L,
        ).text

    private suspend fun fetchJson(url: String): JSONObject? = try {
        withTimeoutOrNull(15_000) { JSONObject(fetchText(url)) }
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        null
    }

    private fun posterOf(series: JSONObject): String? {
        val raw = series.optString("poster").trim()
        if (raw.isBlank() || raw == "null") return null
        return when {
            raw.startsWith("http") -> raw
            raw.startsWith("/") -> "https://backapi.oploverz.ac$raw"
            else -> "https://backapi.oploverz.ac/uploads/$raw"
        }
    }

    /**
     * Movie only when the API type says so (releaseType/releaseTypes)
     * or the title itself says "Movie" — never from episode count:
     * a TV series with one episode released so far is still a series.
     */
    private fun isMovie(series: JSONObject, title: String): Boolean {
        if (series.optString("releaseType").equals("Movie", true)) return true
        val types = series.optJSONArray("releaseTypes")
        if (types != null) {
            for (i in 0 until types.length()) {
                val value = types.opt(i)
                val name = when (value) {
                    is JSONObject -> value.optString("name")
                        .ifBlank { value.optString("type") }
                        .ifBlank { value.optString("slug") }
                    else -> value?.toString().orEmpty()
                }
                if (name.equals("Movie", true)) return true
            }
        }
        return Regex("""(?i)\bmovie\b""").containsMatchIn(title)
    }

    private fun hasType(series: JSONObject, wanted: String): Boolean {
        if (series.optString("releaseType").equals(wanted, true)) return true
        val types = series.optJSONArray("releaseTypes") ?: return false
        for (i in 0 until types.length()) {
            if (types.opt(i)?.toString().equals(wanted, true)) return true
        }
        return false
    }

    private fun cardOf(series: JSONObject): SearchResponse? {
        val slug = series.optString("slug").trim()
        val title = series.optString("title").trim()
        if (slug.isBlank() || title.length < 2) return null
        val url = "$mainUrl/series/$slug"
        val poster = posterOf(series)
        val isMovie = isMovie(series, title)
        val liveAction = hasType(series, "Live Action")
        return if (isMovie) {
            newMovieSearchResponse(
                title, url,
                if (liveAction) TvType.Movie else TvType.AnimeMovie,
            ) { posterUrl = poster }
        } else {
            newAnimeSearchResponse(
                title, url,
                if (liveAction) TvType.TvSeries else TvType.Anime,
            ) { posterUrl = poster }
        }
    }

    /** Fetch [pages] API pages in parallel, cards deduped by series slug. */
    private suspend fun cardsFromApi(urlForPage: (Int) -> String, pages: IntRange): List<SearchResponse> =
        coroutineScope {
            val arrays = pages.map { page ->
                async {
                    fetchJson(urlForPage(page))?.optJSONArray("data") ?: JSONArray()
                }
            }.awaitAll()
            val seen = mutableSetOf<String>()
            val cards = mutableListOf<SearchResponse>()
            for (array in arrays) {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    // /episodes items wrap the series; /series items are it.
                    val series = item.optJSONObject("series") ?: item
                    val card = cardOf(series) ?: continue
                    if (seen.add(card.url)) cards.add(card)
                }
            }
            cards
        }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val start = (page - 1) * 3 + 1
        val pages = start..(start + 2)
        val cards = try {
            when (request.data) {
                "all" -> cardsFromApi({ p -> "$api/episodes?page=$p" }, pages)
                "hot" -> cardsFromApi({ p -> "$api/series?hot=true&page=$p" }, pages)
                "lainnya" -> {
                    // Site dropdown contents, merged + deduped by slug.
                    val merged = mutableListOf<SearchResponse>()
                    val seen = mutableSetOf<String>()
                    for (tab in listOf("Live Action", "OVA", "Special", "ONA")) {
                        val encoded = URLEncoder.encode(tab, "UTF-8")
                        for (card in cardsFromApi(
                            { p -> "$api/episodes?release=$encoded&page=$p" }, pages,
                        )) {
                            if (seen.add(card.url)) merged.add(card)
                        }
                    }
                    merged
                }
                else -> {
                    val encoded = URLEncoder.encode(request.data, "UTF-8")
                    cardsFromApi(
                        { p -> "$api/episodes?release=$encoded&page=$p" }, pages,
                    )
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            emptyList()
        }
        return newHomePageResponse(
            listOf(HomePageList(request.name, cards)),
            hasNext = cards.isNotEmpty(),
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(q, "UTF-8")
        return try {
            cardsFromApi({ p -> "$api/series?q=$encoded&page=$p&pageSize=50" }, 1..1)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            emptyList()
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val slug = url.substringAfter("/series/").substringBefore("/")
            .substringBefore("?").trim()
        if (slug.isBlank()) return null
        val series = fetchJson("$api/series/$slug")?.optJSONObject("data") ?: return null
        val title = series.optString("title").trim().ifBlank { return null }
        val poster = posterOf(series)
        val plot = series.optString("description").trim()
            .takeIf { it.isNotBlank() && it != "null" }
        val tags = series.optJSONArray("genres")?.let { genres ->
            (0 until genres.length()).mapNotNull {
                genres.optJSONObject(it)?.optString("name")?.trim()
                    ?.takeIf { name -> name.isNotBlank() }
            }
        } ?: emptyList()
        val year = Regex("""^(\d{4})""").find(series.optString("releaseDate"))
            ?.groupValues?.get(1)?.toIntOrNull()
        val isMovie = isMovie(series, title)

        // Episodes come newest-first; pageSize=50 is the API cap
        // (verified 2027-01-02), 40 pages cover 2000 episodes
        // (One Piece: 1180 eps / 24 pages; the old 10-per-page cap
        // silently dropped everything below ep 781).
        val first = fetchJson("$api/series/$slug/episodes?page=1&pageSize=50")
        val lastPage = (first?.optJSONObject("meta")?.optInt("lastPage") ?: 1)
            .coerceIn(1, 40)
        val episodeArrays = mutableListOf(first?.optJSONArray("data") ?: JSONArray())
        if (lastPage > 1) {
            coroutineScope {
                val rest = (2..lastPage).map { p ->
                    async {
                        fetchJson("$api/series/$slug/episodes?page=$p&pageSize=50")
                            ?.optJSONArray("data") ?: JSONArray()
                    }
                }.awaitAll()
                episodeArrays.addAll(rest)
            }
        }
        // episodeNumber is a raw string key, not always a number:
        // "0" (movies/OVA), "WEBDL", "Special", and JSON null for
        // 32/264 Movie-tab titles — the site itself routes those as
        // /episode/null, /episode/WEBDL (verified 2027-01-02; /1 and
        // /0 404 there). Keep the key verbatim for loadLinks.
        data class EpEntry(val key: String, val title: String?)
        val entries = episodeArrays.flatMap { array ->
            (0 until array.length()).mapNotNull { i ->
                val item = array.optJSONObject(i) ?: return@mapNotNull null
                val raw = item.opt("episodeNumber")
                val key = when {
                    raw == null || raw == JSONObject.NULL -> "null"
                    else -> raw.toString().trim().ifBlank { "null" }
                }
                val epTitle = item.optString("title").trim()
                    .takeIf { it.isNotBlank() && it != "null" }
                EpEntry(key, epTitle)
            }
        }.distinctBy { "${it.key}|${it.title}" }
            .sortedWith(
                compareBy<EpEntry> { it.key.toIntOrNull() == null }
                    .thenBy { it.key.toIntOrNull() ?: Int.MAX_VALUE }
            )

        val liveAction = hasType(series, "Live Action")
        if (isMovie && entries.size <= 1) {
            val ep = entries.firstOrNull()?.key ?: "null"
            return newMovieLoadResponse(
                title, url,
                if (liveAction) TvType.Movie else TvType.AnimeMovie,
                "$slug|$ep",
            ) {
                posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        }
        val episodes = entries.mapIndexed { index, entry ->
            newEpisode("$slug|${entry.key}") {
                episode = entry.key.toIntOrNull() ?: (index + 1)
                name = entry.title ?: "Episode ${entry.key}"
            }
        }
        return newTvSeriesLoadResponse(
            title, url,
            if (liveAction) TvType.TvSeries else TvType.Anime,
            episodes,
        ) {
            posterUrl = poster
            this.plot = plot
            this.year = year
            this.tags = tags
        }
    }

    // ---- loadLinks: parallel hosts, validated emits, anti-mental ----

    private data class Mirror(val url: String, val server: String, val quality: Int, val stream: Boolean = false)

    /** "Filedon" + 720 -> "Filedon 720p"; never repeats the quality. */
    private fun displayName(base: String, quality: Int): String {
        val clean = base.trim().replace(Regex("\\s+"), " ")
        if (quality == Qualities.Unknown.value || quality <= 0) return clean
        val label = "${quality}p"
        return if (clean.contains(label, true)) clean else "$clean $label"
    }

    private class EmitState {
        val emitted = AtomicInteger(0)
        val firstAt = AtomicLong(0L)
        val closed = AtomicBoolean(false)
        private val seen: MutableSet<String> =
            Collections.synchronizedSet(mutableSetOf<String>())
        private val seenNames: MutableSet<String> =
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
            var count = 0
            for (link in synchronized(fallbacks) { fallbacks.toList() }.take(6)) {
                if (tryEmit(link, callback)) count++
            }
            return count
        }

        fun tryEmit(link: ExtractorLink, callback: (ExtractorLink) -> Unit): Boolean {
            synchronized(lock) {
                if (closed.get()) return false
                if (!seen.add(link.url)) return false
                // Same display name + quality = same file offered twice
                // (e.g. Filedon embed + download view of one id).
                if (!seenNames.add("${link.name.lowercase()}|${link.quality}")) {
                    return false
                }
                callback(link)
                if (emitted.incrementAndGet() == 1) {
                    firstAt.set(System.currentTimeMillis())
                }
                return true
            }
        }
    }

    private suspend fun isAlive(url: String, headers: Map<String, String>): Boolean {
        if (!url.startsWith("http")) return false
        return try {
            withTimeoutOrNull(6_000) {
                val merged = LinkedHashMap(headers)
                if (merged.keys.none { it.equals("User-Agent", true) }) {
                    merged["User-Agent"] = ua
                }
                merged["Range"] = "bytes=0-1023"
                val res = app.get(url, headers = merged, timeout = 6L)
                if (res.code != 200 && res.code != 206) {
                    false
                } else {
                    val contentType = (res.headers["Content-Type"]
                        ?: res.headers["content-type"]).orEmpty().lowercase()
                    !contentType.contains("text/html")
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
        return if (isAlive(link.url, link.headers)) {
            state.tryEmit(link, callback)
        } else {
            state.addFallback(link)
            false
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val slug = data.substringBefore("|").trim()
        val episode = data.substringAfter("|", "1").trim().ifBlank { "1" }
        if (slug.isBlank()) return false
        val pageUrl = "$mainUrl/series/$slug/episode/" + episode.replace(" ", "%20")
        val html = try {
            withTimeoutOrNull(15_000) { fetchText(pageUrl) } ?: return false
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return false
        }
        val mirrors = collectMirrors(html)
        if (mirrors.isEmpty()) return false
        return runMirrors(mirrors, pageUrl, subtitleCallback, callback)
    }

    /** Host URLs from the episode page SSR payload (stream + download). */
    private fun collectMirrors(html: String): List<Mirror> {
        val unescaped = html
            .replace("\\u003d", "=").replace("\\u0026", "&")
            .replace("\\/", "/").replace("&quot;", "\"").replace("&amp;", "&")
        val mirrors = mutableListOf<Mirror>()
        val seen = mutableSetOf<String>()
        fun hostLabel(url: String): String = when {
            url.contains("filedon.co") -> "Filedon"
            url.contains("abyssplayer.com") || url.contains("hydrax") -> "Abyss"
            url.contains("blogger.com") -> "Blogger"
            url.contains("gofile.io") -> "GoFile"
            url.contains("pixeldrain.com") -> "PixelDrain"
            url.contains("acefile.co") -> "AceFile"
            url.contains("upbolt.to") -> "Upbolt"
            url.contains("4meplayer.pro") -> "4MePlayer"
            url.contains("krakenfiles.com") -> "Kraken"
            url.contains("akirabox.com") -> "AkiraBox"
            url.contains("buzzheavier.com") -> "Buzzheavier"
            url.contains("uploadwith.me") -> "UploadWithMe"
            url.contains("mediafire.com") -> "MediaFire"
            url.contains("pixeldra.in") -> "PixelDrain"
            url.contains("fileq.net") -> "FileQ"
            url.contains("gdtot.") -> "GDtot"
            url.contains("zippyshare.com") -> "Zippyshare"
            url.contains("sharepoint.com") -> "OneDrive"
            url.contains("lbx.to") -> "Linkbox"
            url.contains("drive.google.com") -> "GoogleDrive"
            url.contains("mirrored.to") || url.contains("mir.cr") -> "Mirror"
            else -> "Server"
        }
        fun add(url: String, label: String, qualityHint: Int = Qualities.Unknown.value, stream: Boolean = false) {
            val clean = url.trim().trimEnd('"', ',', ']', ')')
            if (!clean.startsWith("http")) return
            // Batch archives (.rar/.zip) cannot stream.
            if (Regex("""\.(?:rar|zip)(?:\?|$)""", RegexOption.IGNORE_CASE)
                    .containsMatchIn(clean)
            ) return
            // Vikingfile download is captcha-gated; safelinks skipped.
            if (listOf(
                    "vikingfile.com", "vik1ngf1le", "sfe.ad", "sfl.gl",
                    "ouo.io", "ouo.press", "shrinkme", "linkvertise",
                ).any { clean.contains(it, true) }
            ) return
            // Filedon embed (stream) and view (download) of one id are
            // the same file; keep only the first (stream) entry.
            val filedonId = Regex("""filedon\.co/(?:embed|view)/([A-Za-z0-9]+)""")
                .find(clean)?.groupValues?.get(1)
            val key = if (filedonId != null) "filedon:$filedonId" else clean
            if (!seen.add(key)) return
            val quality = qualityHint.takeIf { it != Qualities.Unknown.value }
                ?: getQualityFromName(label).takeIf { it != Qualities.Unknown.value }
                ?: getQualityFromName(clean)
            mirrors.add(Mirror(clean, label, quality, stream))
        }
        // streamUrl entries use UNQUOTED keys, e.g.
        // streamUrl:[{source:"Nonton Online 480p",url:"https://filedon.co/embed/..."}]
        // (Zombie ep1, Seitokai ep8 Abyss source:"HD"; verified
        // 2027-01-02). Quality from the source label, display host
        // from the URL itself, so names never double ("Filedon Filedon").
        Regex(""""?source"?\s*:\s*"([^"]+)"\s*,\s*"?url"?\s*:\s*"(https?://[^"]+)"""")
            .findAll(unescaped).forEach { match ->
                val source = match.groupValues[1]
                val url = match.groupValues[2]
                val label = hostLabel(url) + when {
                    source.contains("x265", true) -> " x265"
                    source.contains("mkv", true) -> " MKV"
                    else -> ""
                }
                add(url, label, getQualityFromName(source), stream = true)
            }
        // download_links entries live in
        // downloadUrl:[{format:"mp4"|"mkv"|"x265 mkv | versi hemat"|
        // "4K mp4 x265"|"BATCH HD",resolutions:[{quality:"480p"|"480p "|
        // "4k"|"HD"|"10bit",download_links:[{host:"GD"|"FILEDON"|"FILEQ"|
        // "AKIRA"|...,url:"..."}]}]}]. Track format/quality as state while
        // scanning in payload order: a fixed lookback window mislabels
        // later resolutions (mkv 1080p lost its MKV tag and collided in
        // dedupe with mp4 1080p; "4k" fell back to the previous 1080p and
        // "4K mp4 x265" was tagged MKV — One Piece ep1180 / Conan Movie
        // 29, verified 2027-01-02). Host label comes from the URL, else
        // the host field, so different hosts never share a display name.
        var currentFormat = ""
        var currentQuality = Qualities.Unknown.value
        var currentQualityTag = ""
        Regex(
            """"?format"?\s*:\s*"([^"]+)"|"?quality"?\s*:\s*"([^"]+)"|""" +
                """"?host"?\s*:\s*"([^"]+)"\s*,\s*"?url"?\s*:\s*"(https?://[^"]+)""""
        ).findAll(unescaped).forEach { match ->
            val format = match.groupValues[1]
            val qualityText = match.groupValues[2]
            val host = match.groupValues[3]
            val url = match.groupValues[4]
            when {
                format.isNotEmpty() -> currentFormat = format
                qualityText.isNotEmpty() -> {
                    val q = qualityText.trim()
                    currentQualityTag =
                        if (q.contains("10bit", true)) " 10bit" else ""
                    currentQuality = when {
                        q.equals("4k", true) -> 2160
                        else -> Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE)
                            .find(q)?.groupValues?.get(1)?.toIntOrNull()
                            ?: Qualities.Unknown.value
                    }
                }
                url.isNotEmpty() -> {
                    if (currentFormat.contains("batch", true)) {
                        return@forEach
                    }
                    val base = hostLabel(url).takeIf { it != "Server" }
                        ?: host.substringBefore("(").trim()
                            .replace(Regex("""\s+"""), " ")
                            .ifBlank { "Server" }
                    val label = base + when {
                        currentFormat.contains("x265", true) -> " x265"
                        currentFormat.contains("mkv", true) -> " MKV"
                        else -> ""
                    } + currentQualityTag
                    add(url, label, currentQuality)
                }
            }
        }
        // Any other known host URL on the page (Blogger/GoFile/PixelDrain).
        Regex("""https?://[^\s"'<>\\]+""").findAll(unescaped).forEach { match ->
            val url = match.value
            if (listOf(
                    "blogger.com/video.g", "gofile.io/d/", "pixeldrain.com/",
                    "pixeldra.in/", "filedon.co/", "acefile.co/",
                    "abyssplayer.com/", "upbolt.to/", "4meplayer.pro/",
                    "krakenfiles.com/", "akirabox.com/", "buzzheavier.com/",
                    "uploadwith.me/", "mediafire.com/", "fileq.net/",
                ).any { url.contains(it) }
            ) {
                add(url, hostLabel(url))
            }
        }
        return mirrors
    }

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
            fun priority(url: String): Int = when {
                url.contains("filedon.co") -> 0
                url.contains("abyssplayer.com") -> 1
                url.contains("blogger.com") || url.contains("pixeldra") -> 2
                url.contains("gofile.io") -> 3
                else -> 4
            }
            // Stream mirrors first: series stream MP4 is 480/720p while
            // download entries add 1080p MKV/x265, and the player picks
            // the highest quality — MKV/HEVC bounces on phone (all
            // series mental, movies fine because their stream is 1080p
            // MP4; user report 2027-01-03). Download mirrors only run
            // when no stream link validated.
            val ordered = mirrors.filter { it.stream }
                .sortedBy { priority(it.url) }
                .ifEmpty { mirrors.sortedBy { priority(it.url) } }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val semaphore = Semaphore(8)
            val jobs = ordered.map { mirror ->
                scope.launch {
                    try {
                        semaphore.withPermit {
                            withTimeoutOrNull(25_000) {
                                emitMirror(
                                    mirror, pageUrl, state, safeSubtitles, callback,
                                )
                            }
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                    }
                }
            }
            val startedAt = System.currentTimeMillis()
            val deadline = startedAt + 32_000
            while (jobs.any { it.isActive } && System.currentTimeMillis() < deadline) {
                val now = System.currentTimeMillis()
                val first = state.firstAt.get()
                if (first > 0L && now - first > 4_000) break
                if (first == 0L && now - startedAt > 12_000 &&
                    state.fallbacks.isNotEmpty() && ordered.size == mirrors.size
                ) {
                    state.emitFallbacks(callback)
                    break
                }
                delay(150)
            }
            if (state.emitted.get() == 0 && ordered.size < mirrors.size) {
                val downloadJobs = mirrors.filter { !it.stream }
                    .sortedBy { priority(it.url) }.map { mirror ->
                        scope.launch {
                            try {
                                semaphore.withPermit {
                                    withTimeoutOrNull(25_000) {
                                        emitMirror(
                                            mirror, pageUrl, state,
                                            safeSubtitles, callback,
                                        )
                                    }
                                }
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                            }
                        }
                    }
                val dlDeadline = System.currentTimeMillis() + 20_000
                while (downloadJobs.any { it.isActive } &&
                    System.currentTimeMillis() < dlDeadline
                ) {
                    val first = state.firstAt.get()
                    if (first > 0L &&
                        System.currentTimeMillis() - first > 4_000
                    ) break
                    delay(150)
                }
                downloadJobs.forEach { it.cancel() }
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

    private suspend fun emitMirror(
        mirror: Mirror,
        pageUrl: String,
        state: EmitState,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val url = mirror.url
        return try {
            when {
                url.contains("filedon.co") ->
                    emitFiledon(url, pageUrl, mirror, state, callback) ||
                        loadExtractorSafe(url, pageUrl, mirror, state, subtitleCallback, callback)

                url.contains("abyssplayer.com") || url.contains("hydrax") -> {
                    var found = false
                    AbyssPlayer.extract(
                        mirror.server, url, pageUrl, subtitleCallback,
                    ) { link ->
                        if (state.tryEmit(link, callback)) found = true
                    }
                    found || loadExtractorSafe(
                        url, pageUrl, mirror, state, subtitleCallback, callback,
                    )
                }

                url.contains("blogger.com/video.g") ->
                    emitBlogger(url, pageUrl, mirror, state, callback) ||
                        loadExtractorSafe(url, pageUrl, mirror, state, subtitleCallback, callback)

                url.contains("gofile.io/d/") ->
                    emitGoFile(url, state, callback) ||
                        loadExtractorSafe(url, pageUrl, mirror, state, subtitleCallback, callback)

                Regex("""pixeldra(?:in\.com|\.in)/(?:u|api/file)/([A-Za-z0-9]+)""")
                    .containsMatchIn(url) -> {
                    val match = Regex(
                        """(pixeldra(?:in\.com|\.in))/(?:u|api/file)/([A-Za-z0-9]+)"""
                    ).find(url)!!
                    emitValidated(
                        newExtractorLink(
                            source = name,
                            name = displayName("PixelDrain", mirror.quality),
                            url = "https://${match.groupValues[1]}" +
                                "/api/file/${match.groupValues[2]}?download",
                            type = ExtractorLinkType.VIDEO,
                        ) {
                            quality = mirror.quality
                            headers = mapOf("User-Agent" to ua)
                        },
                        state, callback,
                    )
                }

                url.contains("acefile.co") -> {
                    // Built-in extractor wants /player/<id>, not /f/<id>
                    // (Samehadaku/Anisail pattern); fall back to original.
                    val id = Regex("""acefile\.co/(?:f|file|player)/(\w+)""")
                        .find(url)?.groupValues?.get(1)
                    val targets = listOfNotNull(
                        id?.let { "https://acefile.co/player/$it" }, url,
                    ).distinct()
                    var any = false
                    for (target in targets) {
                        any = loadExtractorSafe(
                            target, pageUrl, mirror, state, subtitleCallback, callback,
                        ) || any
                        if (any) break
                    }
                    any
                }

                else -> loadExtractorSafe(
                    url, pageUrl, mirror, state, subtitleCallback, callback,
                )
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            false
        }
    }

    private suspend fun loadExtractorSafe(
        url: String,
        pageUrl: String,
        mirror: Mirror,
        state: EmitState,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val collected = Collections.synchronizedList(mutableListOf<ExtractorLink>())
        try {
            withTimeoutOrNull(15_000) {
                loadExtractor(url, pageUrl, subtitleCallback) { link ->
                    collected.add(link)
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
        }
        var any = false
        for (link in synchronized(collected) { collected.toList() }
            .distinctBy { it.url }.take(12)) {
            if (state.closed.get()) break
            val quality = if (link.quality != Qualities.Unknown.value) {
                link.quality
            } else {
                mirror.quality
            }
            val linkLabel = link.name.trim()
            val renamed = newExtractorLink(
                source = name,
                name = when {
                    linkLabel.isBlank() ||
                        linkLabel.equals(mirror.server, true) ||
                        mirror.server.contains(linkLabel, true) ->
                        displayName(mirror.server, quality)
                    linkLabel.startsWith(mirror.server, true) ->
                        displayName(linkLabel, quality)
                    else -> displayName("${mirror.server} $linkLabel", quality)
                },
                url = link.url,
                type = link.type,
            ) {
                this.quality = quality
                headers = link.headers
                referer = link.referer
            }
            if (renamed.url.contains(".mkv", true)) {
                state.addFallback(renamed)
            } else if (emitValidated(renamed, state, callback)) any = true
        }
        return any
    }

    /**
     * Filedon embed/view pages embed a signed direct mp4 URL
     * (cloudflarestorage, ~1h expiry) in the page payload — verified
     * 2027-01-02 on Zombie ep1 480p/720p.
     */
    private suspend fun emitFiledon(
        url: String,
        pageUrl: String,
        mirror: Mirror,
        state: EmitState,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val id = Regex("""filedon\.co/(?:embed|view)/([A-Za-z0-9]+)""")
            .find(url)?.groupValues?.get(1) ?: return false
        val text = try {
            withTimeoutOrNull(12_000) {
                fetchText("https://filedon.co/embed/$id", referer = pageUrl)
            } ?: return false
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return false
        }
        val unescaped = text
            .replace("\\u003d", "=").replace("\\u0026", "&")
            .replace("\\/", "/").replace("&quot;", "\"").replace("&amp;", "&")
        // The signed URL lives in the payload "url" field; a greedy
        // generic regex truncates it at the second ".mp4" inside the
        // filename query param, breaking the signature (400 on phone,
        // verified 2027-01-02). Extract the field whole, fall back to
        // a non-greedy match.
        val streams = (
            Regex(""""url"\s*:\s*"(https?://[^"]+\.(?:mp4|mkv|m3u8)(?:\?[^"]*)?)"""")
                .findAll(unescaped).map { it.groupValues[1] } +
                Regex("""https?://[^\s"'<>\\?]+?\.(?:mp4|mkv|m3u8)(?:\?[^\s"'<>\\]*)?""")
                    .findAll(unescaped).map { it.value.trimEnd('"', ',', ']') }
            ).distinct().toList()
        val fileName = Regex(""""name"\s*:\s*"([^"]+\.(?:mp4|mkv))"""")
            .find(unescaped)?.groupValues?.get(1).orEmpty()
        val fileQuality = getQualityFromName(fileName)
            .takeIf { it != Qualities.Unknown.value }
        val baseLabel = if (
            (fileName.contains("mkv", true) || fileName.contains("x265", true)) &&
            !mirror.server.contains("MKV", true)
        ) {
            "${mirror.server} MKV"
        } else {
            mirror.server
        }
        var any = false
        for (streamUrl in streams.take(3)) {
            val quality = getQualityFromName(streamUrl).takeIf {
                it != Qualities.Unknown.value
            } ?: fileQuality ?: mirror.quality
            val link = newExtractorLink(
                    source = name,
                    name = displayName(baseLabel, quality),
                    url = streamUrl,
                    type = if (streamUrl.contains(".m3u8", true)) {
                        ExtractorLinkType.M3U8
                    } else {
                        ExtractorLinkType.VIDEO
                    },
                ) {
                    this.quality = quality
                    headers = mapOf("User-Agent" to ua)
                }
            // MKV (often HEVC) bounces in the phone player; keep it
            // only as a last-resort fallback behind MP4/HLS streams.
            val emitted = if (streamUrl.contains(".mkv", true)) {
                state.addFallback(link)
                false
            } else {
                emitValidated(link, state, callback)
            }
            any = emitted || any
        }
        return any
    }

    /** Own Blogger extractor (googlevideo videoplayback, itag 18/22). */
    private suspend fun emitBlogger(
        url: String,
        pageUrl: String,
        mirror: Mirror,
        state: EmitState,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val text = try {
            withTimeoutOrNull(10_000) { fetchText(url, referer = pageUrl) }
                ?: return false
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return false
        }
        val unescaped = text
            .replace("\\u003d", "=").replace("\\u0026", "&")
            .replace("\\/", "/").replace("&quot;", "\"").replace("&amp;", "&")
        val urls = Regex(
            "https" + """?://[^\s"'<>\\]*googlevideo\.com/videoplayback[^\s"'<>\\]*"""
        ).findAll(unescaped).map { it.value.trimEnd('"', ',', ']') }
            .filter { it.contains("itag=") }
            .distinct()
            .sortedByDescending {
                when (Regex("""itag=(\d+)""").find(it)?.groupValues?.get(1)) {
                    "22", "37", "59" -> 720
                    "18", "34", "43" -> 360
                    else -> 0
                }
            }.toList()
        var any = false
        for (streamUrl in urls.take(4)) {
            val itagQuality = when (
                Regex("""itag=(\d+)""").find(streamUrl)?.groupValues?.get(1)
            ) {
                "22", "37", "59" -> Qualities.P720.value
                "18", "34", "43" -> Qualities.P360.value
                else -> mirror.quality
            }
            val emitted = emitValidated(
                newExtractorLink(
                    source = name,
                    name = displayName("Blogger", itagQuality),
                    url = streamUrl,
                    type = ExtractorLinkType.VIDEO,
                ) {
                    referer = url
                    quality = itagQuality
                    headers = mapOf("User-Agent" to ua)
                },
                state, callback,
            )
            any = emitted || any
        }
        return any
    }

    /** GoFile folder -> direct links via guest token flow (Alqanime pattern). */
    private suspend fun emitGoFile(
        href: String,
        state: EmitState,
        callback: (ExtractorLink) -> Unit,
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
            val children = JSONObject(text).optJSONObject("data")
                ?.optJSONObject("children") ?: return false
            var any = false
            for (key in children.keys()) {
                val file = children.optJSONObject(key) ?: continue
                if (file.optString("type") != "file") continue
                val fileName = file.optString("name")
                val link = file.optString("link")
                if (!link.startsWith("http")) continue
                if (listOf(".mp4", ".mkv", ".webm", ".m3u8")
                        .none { fileName.contains(it, true) }
                ) continue
                val emitted = state.tryEmit(
                    newExtractorLink(
                        source = name,
                        name = displayName("GoFile", getQualityFromName(fileName)),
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
                    callback,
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

    private fun sha256Hex(input: String): String =
        MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private companion object {
        val goFileTokenLock = Any()
        var goFileToken: String? = null
        var goFileTokenAt: Long = 0L
    }
}
