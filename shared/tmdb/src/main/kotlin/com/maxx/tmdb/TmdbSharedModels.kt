package com.maxx.tmdb

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import java.net.URLEncoder

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbSearchResponse(
    @JsonProperty("results") val results: List<TmdbSearchResult>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbSearchResult(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("media_type") val mediaType: String? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("original_title") val originalTitle: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("original_name") val originalName: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
    @JsonProperty("first_air_date") val firstAirDate: String? = null,
    @JsonProperty("poster_path") val posterPath: String? = null,
    @JsonProperty("backdrop_path") val backdropPath: String? = null,
    @JsonProperty("overview") val overview: String? = null,
    @JsonProperty("original_language") val originalLanguage: String? = null,
    @JsonProperty("vote_average") val voteAverage: Double? = null,
    @JsonProperty("vote_count") val voteCount: Int? = null,
    @JsonProperty("popularity") val popularity: Double? = null,
    @JsonProperty("genre_ids") val genreIds: List<Int>? = null
) {
    fun resolvedTitle(): String = title ?: name ?: originalTitle ?: originalName ?: ""
    fun resolvedDate(): String? = releaseDate?.ifBlank { null } ?: firstAirDate?.ifBlank { null }
    fun resolvedYear(): Int? = resolvedDate()?.take(4)?.toIntOrNull()
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbFindResponse(
    @JsonProperty("movie_results") val movieResults: List<TmdbSearchResult>? = null,
    @JsonProperty("tv_results") val tvResults: List<TmdbSearchResult>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbGenre(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("name") val name: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbImageFile(
    @JsonProperty("file_path") val filePath: String? = null,
    @JsonProperty("iso_639_1") val iso6391: String? = null,
    @JsonProperty("width") val width: Int? = null,
    @JsonProperty("height") val height: Int? = null,
    @JsonProperty("vote_average") val voteAverage: Double? = null,
    @JsonProperty("vote_count") val voteCount: Int? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbImages(
    @JsonProperty("backdrops") val backdrops: List<TmdbImageFile>? = null,
    @JsonProperty("logos") val logos: List<TmdbImageFile>? = null,
    @JsonProperty("posters") val posters: List<TmdbImageFile>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbCastMember(
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("character") val character: String? = null,
    @JsonProperty("profile_path") val profilePath: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbCredits(
    @JsonProperty("cast") val cast: List<TmdbCastMember>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbVideoItem(
    @JsonProperty("key") val key: String? = null,
    @JsonProperty("site") val site: String? = null,
    @JsonProperty("type") val type: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbVideos(
    @JsonProperty("results") val results: List<TmdbVideoItem>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbRecommendations(
    @JsonProperty("results") val results: List<TmdbSearchResult>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbExternalIds(
    @JsonProperty("imdb_id") val imdbId: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbSeasonSummary(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("season_number") val seasonNumber: Int? = null,
    @JsonProperty("episode_count") val episodeCount: Int? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("poster_path") val posterPath: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbDetail(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("original_title") val originalTitle: String? = null,
    @JsonProperty("original_name") val originalName: String? = null,
    @JsonProperty("overview") val overview: String? = null,
    @JsonProperty("poster_path") val posterPath: String? = null,
    @JsonProperty("backdrop_path") val backdropPath: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
    @JsonProperty("first_air_date") val firstAirDate: String? = null,
    @JsonProperty("last_air_date") val lastAirDate: String? = null,
    @JsonProperty("status") val status: String? = null,
    @JsonProperty("type") val showType: String? = null,
    @JsonProperty("runtime") val runtime: Int? = null,
    @JsonProperty("episode_run_time") val episodeRunTime: List<Int>? = null,
    @JsonProperty("vote_average") val voteAverage: Double? = null,
    @JsonProperty("vote_count") val voteCount: Int? = null,
    @JsonProperty("original_language") val originalLanguage: String? = null,
    @JsonProperty("imdb_id") val imdbId: String? = null,
    @JsonProperty("genres") val genres: List<TmdbGenre>? = null,
    @JsonProperty("seasons") val seasons: List<TmdbSeasonSummary>? = null,
    @JsonProperty("images") val images: TmdbImages? = null,
    @JsonProperty("credits") val credits: TmdbCredits? = null,
    @JsonProperty("videos") val videos: TmdbVideos? = null,
    @JsonProperty("recommendations") val recommendations: TmdbRecommendations? = null,
    @JsonProperty("external_ids") val externalIds: TmdbExternalIds? = null
) {
    fun resolvedTitle(): String = title ?: name ?: originalTitle ?: originalName ?: ""
    fun resolvedDate(): String? = releaseDate?.ifBlank { null } ?: firstAirDate?.ifBlank { null }
    fun resolvedYear(): Int? = resolvedDate()?.take(4)?.toIntOrNull()
    fun resolvedImdbId(): String? = imdbId ?: externalIds?.imdbId
    fun resolvedRuntime(): Int? = runtime?.takeIf { it > 0 } ?: episodeRunTime?.firstOrNull()?.takeIf { it > 0 }

    fun directPosterUrl(size: String = "w500"): String? =
        posterPath?.let { "https://image.tmdb.org/t/p/$size$it" }
            ?: images?.posters?.firstOrNull()?.filePath?.let { "https://image.tmdb.org/t/p/$size$it" }

    fun backdropUrl(size: String = "original"): String? =
        backdropPath?.let { "https://image.tmdb.org/t/p/$size$it" }
            ?: images?.backdrops?.firstOrNull()?.filePath?.let { "https://image.tmdb.org/t/p/$size$it" }

    fun logoUrl(preferredLang: String? = null): String? {
        val logos = images?.logos?.filter { it.filePath?.endsWith(".png", ignoreCase = true) == true }.orEmpty()
        if (logos.isEmpty()) return null
        val chosen = if (!preferredLang.isNullOrBlank()) {
            logos.firstOrNull { it.iso6391.equals(preferredLang, ignoreCase = true) }
                ?: logos.firstOrNull { it.iso6391 == "en" }
                ?: logos.firstOrNull { it.iso6391 == null }
                ?: logos.first()
        } else {
            logos.firstOrNull { it.iso6391 == "en" }
                ?: logos.firstOrNull { it.iso6391 == null }
                ?: logos.first()
        }
        return chosen.filePath?.let { "https://image.tmdb.org/t/p/w500$it" }
    }
}

/** Fast lightweight metadata produced by card search/cache without waiting for heavy detail calls. */
data class TmdbQuickMeta(
    val id: Int,
    val isTv: Boolean,
    val title: String,
    val year: Int? = null,
    val posterPath: String? = null,
    val backdropPath: String? = null,
    val originalLanguage: String? = null,
    val genreName: String? = null,
    val voteAverage: Double? = null,
    val voteCount: Int = 0,
    val releaseDate: String? = null,
    val lastAirDate: String? = null,
    val status: String? = null,
    val showType: String? = null,
    val trendingRank: Int = 0
) {
    fun directPosterUrl(size: String = "w342"): String? =
        posterPath?.let { "https://image.tmdb.org/t/p/$size$it" }
}

/** Input specification converted to a local loopback URL for OnDevicePosterServer. */
data class PosterRequestSpec(
    val tmdbId: Int? = null,
    val isTv: Boolean = false,
    val queryTitle: String? = null,
    val year: Int? = null,
    val imdbId: String? = null,
    val logoLang: String = "en",
    val displayLang: String = "auto",
    val topBadge: String = "auto",
    val fallbackPosterUrl: String? = null,
    val posterPath: String? = null,
    val genre: String? = null,
    val rating: Double? = null,
    val width: Int = 360
) {
    fun toQueryString(): String {
        val params = linkedMapOf<String, String>()
        tmdbId?.takeIf { it > 0 }?.let { params["tmdb"] = it.toString() }
        params["type"] = if (isTv) "tv" else "movie"
        queryTitle?.takeIf { it.isNotBlank() }?.let { params["q"] = it }
        year?.takeIf { it > 1900 }?.let { params["y"] = it.toString() }
        imdbId?.takeIf { it.isNotBlank() }?.let { params["imdb"] = it }
        if (logoLang.isNotBlank()) params["logo"] = logoLang
        if (displayLang.isNotBlank()) params["lang"] = displayLang
        if (topBadge.isNotBlank()) params["top"] = topBadge
        posterPath?.takeIf { it.isNotBlank() }?.let { params["poster"] = it }
        genre?.takeIf { it.isNotBlank() }?.let { params["genre"] = it }
        rating?.takeIf { it > 0.0 }?.let { params["rating"] = String.format(java.util.Locale.US, "%.1f", it) }
        fallbackPosterUrl?.takeIf { it.isNotBlank() }?.let { params["img"] = it }
        params["w"] = width.toString()
        return params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
    }
}
