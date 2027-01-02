package com.hinoesean.moviebox

import com.fasterxml.jackson.annotation.JsonProperty

data class Envelope<T>(
    @JsonProperty("code") val code: Int? = null,
    @JsonProperty("message") val message: String? = null,
    @JsonProperty("data") val data: T? = null,
)

data class Cover(
    @JsonProperty("url") val url: String? = null,
)

data class VideoAddress(
    @JsonProperty("url") val url: String? = null,
)

data class Trailer(
    @JsonProperty("videoAddress") val videoAddress: VideoAddress? = null,
)

data class Subject(
    @JsonProperty("subjectId") val subjectId: String? = null,
    @JsonProperty("subjectType") val subjectType: Int? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("description") val description: String? = null,
    @JsonProperty("releaseDate") val releaseDate: String? = null,
    @JsonProperty("duration") val duration: Int? = null,
    @JsonProperty("genre") val genre: String? = null,
    @JsonProperty("cover") val cover: Cover? = null,
    @JsonProperty("countryName") val countryName: String? = null,
    @JsonProperty("imdbRatingValue") val imdbRatingValue: String? = null,
    @JsonProperty("detailPath") val detailPath: String? = null,
    @JsonProperty("hasResource") val hasResource: Boolean? = true,
    @JsonProperty("trailer") val trailer: Trailer? = null,
    @JsonProperty("isPornographic") val isPornographic: Boolean? = false,
    @JsonProperty("dubs") val dubs: List<Dub>? = emptyList(),
)

data class Dub(
    @JsonProperty("subjectId") val subjectId: String? = null,
    @JsonProperty("lanName") val lanName: String? = null,
    @JsonProperty("detailPath") val detailPath: String? = null,
)

data class OperatingSection(
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("subjects") val subjects: List<Subject>? = emptyList(),
    @JsonProperty("mixTabs") val mixTabs: List<MixTab>? = emptyList(),
)

data class MixTab(
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("subjects") val subjects: List<Subject>? = emptyList(),
)

data class HomeData(
    @JsonProperty("operatingList") val operatingList: List<OperatingSection>? = emptyList(),
)

data class Pager(
    @JsonProperty("hasMore") val hasMore: Boolean? = false,
)

data class TrendingData(
    @JsonProperty("subjectList") val subjectList: List<Subject>? = emptyList(),
    @JsonProperty("pager") val pager: Pager? = null,
)

data class RecentData(
    @JsonProperty("subjects") val subjects: List<Subject>? = emptyList(),
    @JsonProperty("pager") val pager: Pager? = null,
)

data class SearchData(
    @JsonProperty("items") val items: List<Subject>? = emptyList(),
    @JsonProperty("pager") val pager: Pager? = null,
)

data class Star(
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("character") val character: String? = null,
    @JsonProperty("avatarUrl") val avatarUrl: String? = null,
)

data class Season(
    @JsonProperty("se") val se: Int? = 0,
    @JsonProperty("maxEp") val maxEp: Int? = 0,
)

data class Resource(
    @JsonProperty("seasons") val seasons: List<Season>? = emptyList(),
)

data class DetailData(
    @JsonProperty("subject") val subject: Subject? = null,
    @JsonProperty("stars") val stars: List<Star>? = emptyList(),
    @JsonProperty("resource") val resource: Resource? = null,
    @JsonProperty("isForbid") val isForbid: Boolean? = false,
)

data class StreamItem(
    @JsonProperty("format") val format: String? = null,
    @JsonProperty("id") val id: String? = null,
    @JsonProperty("url") val url: String? = null,
    @JsonProperty("resolutions") val resolutions: String? = null,
    @JsonProperty("size") val size: String? = null,
    @JsonProperty("duration") val duration: Int? = null,
    @JsonProperty("codecName") val codecName: String? = null,
    @JsonProperty("vipLocked") val vipLocked: Boolean? = false,
    @JsonProperty("signCookie") val signCookie: String? = null,
    @JsonProperty("signHeaderKey") val signHeaderKey: String? = null,
)

data class PlayData(
    @JsonProperty("streams") val streams: List<StreamItem>? = emptyList(),
    @JsonProperty("dash") val dash: List<StreamItem>? = emptyList(),
    @JsonProperty("hls") val hls: List<StreamItem>? = emptyList(),
    @JsonProperty("vipLocked") val vipLocked: Boolean? = false,
    @JsonProperty("limited") val limited: Boolean? = false,
)

data class CaptionItem(
    @JsonProperty("lan") val lan: String? = null,
    @JsonProperty("lanName") val lanName: String? = null,
    @JsonProperty("url") val url: String? = null,
)

data class CaptionData(
    @JsonProperty("captions") val captions: List<CaptionItem>? = emptyList(),
)

data class PlayPayload(
    @JsonProperty("subjectId") val subjectId: String,
    @JsonProperty("detailPath") val detailPath: String,
    @JsonProperty("se") val se: Int = 0,
    @JsonProperty("ep") val ep: Int = 0,
)

data class ResourceFile(
    @JsonProperty("resourceLink") val resourceLink: String? = null,
    @JsonProperty("resolution") val resolution: String? = null,
    @JsonProperty("se") val se: Int? = null,
    @JsonProperty("ep") val ep: Int? = null,
)

data class ResourceData(
    @JsonProperty("list") val list: List<ResourceFile>? = emptyList(),
)

data class DetectorEntry(
    @JsonProperty("resourceId") val resourceId: String? = null,
    @JsonProperty("id") val id: String? = null,
    @JsonProperty("resourceLink") val resourceLink: String? = null,
    @JsonProperty("url") val url: String? = null,
    @JsonProperty("resolution") val resolution: String? = null,
    @JsonProperty("size") val size: String? = null,
    @JsonProperty("duration") val duration: Int? = null,
    @JsonProperty("codecName") val codecName: String? = null,
    @JsonProperty("se") val se: Int? = null,
    @JsonProperty("ep") val ep: Int? = null,
)

data class ResourceDetector(
    @JsonProperty("resolutionList") val resolutionList: List<DetectorEntry>? = emptyList(),
)

data class DetectorData(
    @JsonProperty("resourceDetectors") val resourceDetectors: List<ResourceDetector>? = emptyList(),
    @JsonProperty("dubs") val dubs: List<Dub>? = emptyList(),
    @JsonProperty("subject") val subject: Subject? = null,
)
