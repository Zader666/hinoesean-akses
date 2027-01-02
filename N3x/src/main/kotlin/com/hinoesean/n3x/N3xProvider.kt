package com.hinoesean.n3x

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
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
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder

/**
 * N3X (n3x.me) — film, series, anime sub Indo.
 * Catalog/search/detail use the site's own JSON API (/api/posts,
 * /api/posts/search, /api/posts/<id>), verified from the live site.
 * Download links sit behind a Turnstile check on
 * /api/posts/<id>/downloads; loadLinks tries that endpoint plus any
 * streaming_links on the post, without bypassing the check.
 */
class N3xProvider : MainAPI() {
    override var mainUrl = "https://n3x.me"
    override var name = "N3X"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "" to "Latest Releases",
        "movie" to "Movies",
        "series" to "Series",
        "anime" to "Anime",
    )

    private val mapper = jacksonObjectMapper()
    private val ua =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Post(
        val id: Int = 0,
        val title: String? = null,
        val english_title: String? = null,
        val slug: String? = null,
        val type: String? = null,
        val release_year: Int? = null,
        val cover_image_url: String? = null,
        val backdrop_image_url: String? = null,
        val genres: String? = null,
        val description: String? = null,
        val duration: String? = null,
        val streaming_links: String? = null,
        val latest_episode: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class PostList(val posts: List<Post> = emptyList())

    private suspend fun fetchText(url: String): String =
        app.get(url, headers = mapOf("User-Agent" to ua, "Referer" to "$mainUrl/")).text

    private fun posterOf(post: Post): String? {
        val cover = post.cover_image_url ?: return null
        return if (cover.startsWith("http")) cover
        else "https://image.tmdb.org/t/p/w500$cover"
    }

    private fun backdropOf(post: Post): String? {
        val bg = post.backdrop_image_url ?: return null
        return if (bg.startsWith("http")) bg
        else "https://image.tmdb.org/t/p/w1280$bg"
    }

    private fun postUrl(post: Post): String =
        "$mainUrl/${post.type ?: "movie"}/${post.id}-${post.slug.orEmpty()}"

    private fun Post.toCard(): SearchResponse? {
        val title = english_title?.takeIf { it.isNotBlank() } ?: title ?: return null
        val url = postUrl(this)
        val poster = posterOf(this)
        return when (type) {
            "anime" -> newAnimeSearchResponse(title, url, TvType.Anime) {
                posterUrl = poster
                year = release_year
            }
            "series" -> newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                posterUrl = poster
                year = release_year
            }
            else -> newMovieSearchResponse(title, url, TvType.Movie) {
                posterUrl = poster
                year = release_year
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val typeParam = if (request.data.isEmpty()) "" else "&type=${request.data}"
        val text = fetchText("$mainUrl/api/posts?page=$page&limit=24$typeParam")
        val posts = runCatching { mapper.readValue<PostList>(text).posts }
            .getOrDefault(emptyList())
        val cards = posts.mapNotNull { it.toCard() }.distinctBy { it.url }
        return newHomePageResponse(
            if (cards.isEmpty()) emptyList()
            else listOf(HomePageList(request.name, cards)),
            hasNext = cards.isNotEmpty(),
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        if (q.isEmpty()) return emptyList()
        val text = fetchText("$mainUrl/api/posts/search?q=$q")
        val posts = runCatching { mapper.readValue<List<Post>>(text) }
            .getOrDefault(emptyList())
        return posts.mapNotNull { it.toCard() }.distinctBy { it.url }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val id = Regex("""/(\d+)-""").find(url)?.groupValues?.get(1) ?: return null
        val text = fetchText("$mainUrl/api/posts/$id")
        val post = runCatching { mapper.readValue<Post>(text) }.getOrNull() ?: return null
        val title = post.english_title?.takeIf { it.isNotBlank() }
            ?: post.title ?: return null
        val poster = posterOf(post)
        val backdrop = backdropOf(post)
        val tags = post.genres?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
        val episodeCount = post.latest_episode
            ?.let { Regex("""\d+""").find(it)?.value?.toIntOrNull() }

        return when (post.type) {
            "anime" -> newAnimeLoadResponse(title, url, TvType.Anime) {
                posterUrl = poster
                backgroundPosterUrl = backdrop
                plot = post.description
                year = post.release_year
                this.tags = tags
                val count = episodeCount ?: 1
                addEpisodes(
                    com.lagradost.cloudstream3.DubStatus.Subbed,
                    (1..count).map { ep ->
                        newEpisode("$id#ep=$ep") {
                            episode = ep
                            name = "Episode $ep"
                        }
                    },
                )
            }
            "series" -> newTvSeriesLoadResponse(title, url, TvType.TvSeries) {
                posterUrl = poster
                backgroundPosterUrl = backdrop
                plot = post.description
                year = post.release_year
                this.tags = tags
                val count = episodeCount ?: 1
                episodes = (1..count).map { ep ->
                    newEpisode("$id#ep=$ep") {
                        episode = ep
                        name = "Episode $ep"
                    }
                }
            }
            else -> newMovieLoadResponse(title, url, TvType.Movie, id) {
                posterUrl = poster
                backgroundPosterUrl = backdrop
                plot = post.description
                year = post.release_year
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
        val id = data.substringBefore("#")
        var found = false
        val seen = mutableSetOf<String>()

        suspend fun emit(rawUrl: String, label: String) {
            val link = rawUrl.trim().trim('"', '\'', ',', ']')
            if (!link.startsWith("http") || !seen.add(link)) return
            when {
                link.contains(".mp4", true) || link.contains(".m3u8", true) -> {
                    callback(
                        newExtractorLink(
                            source = name,
                            name = "$name $label",
                            url = link,
                            type = if (link.contains(".m3u8", true)) {
                                ExtractorLinkType.M3U8
                            } else {
                                ExtractorLinkType.VIDEO
                            },
                        ) {
                            referer = "$mainUrl/"
                            quality = getQualityFromName(label)
                        }
                    )
                    found = true
                }
                else -> {
                    if (loadExtractor(link, "$mainUrl/", subtitleCallback, callback)) {
                        found = true
                    }
                }
            }
        }

        // streaming_links on the post, when the site provides them.
        runCatching {
            val post = mapper.readValue<Post>(fetchText("$mainUrl/api/posts/$id"))
            post.streaming_links?.let { raw ->
                Regex("""https?://[^\s"'\\]+""").findAll(raw)
                    .forEach { emit(it.value, "Stream") }
            }
        }

        // Download links endpoint. The site gates this behind a Turnstile
        // check; without a token it answers 403 and no links are emitted.
        runCatching {
            val text = fetchText("$mainUrl/api/posts/$id/downloads")
            if (!text.contains("Turnstile")) {
                Regex("""https?://[^\s"'\\]+""").findAll(text)
                    .forEach { match ->
                        val quality = Regex("""(360|480|720|1080)p""")
                            .find(match.value)?.value ?: "Download"
                        emit(match.value, quality)
                    }
            }
        }
        return found
    }
}
