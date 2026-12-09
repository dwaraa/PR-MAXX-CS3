package com.maxx.tmdb

import android.content.Context
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Shared high-speed TMDB metadata & artwork lookup engine across all movie/series plugins.
 * Uses a two-tier RAM + atomic disk cache so entries resolved by one plugin are instantly reused
 * across all plugins and sessions without duplicate network round trips.
 */
object SharedTmdbClient {
    const val TMDB_API_KEY = "e6333b32409e02a4a6eba6fb7ff866bb"
    private const val TMDB_BASE_URL = "https://api.themoviedb.org/3"
    private const val META_TTL_MS = 24L * 60L * 60L * 1000L
    private const val TREND_TTL_MS = 30L * 60L * 1000L

    val mapper: ObjectMapper = ObjectMapper().registerKotlinModule()

    private val quickCache = ConcurrentHashMap<String, TmdbQuickMeta?>()
    private val detailCache = ConcurrentHashMap<String, TmdbDetail?>()
    private val imagesCache = ConcurrentHashMap<String, TmdbImages?>()
    private val trendingCache = ConcurrentHashMap<String, Pair<Long, List<Int>>>()

    @Volatile
    private var cacheDir: File? = null

    val httpClient: OkHttpClient by lazy {
        val base = runCatching { app.baseClient }.getOrNull() ?: OkHttpClient()
        base.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    private val MOVIE_GENRES = mapOf(
        28 to "Action", 12 to "Adventure", 16 to "Animation", 35 to "Comedy", 80 to "Crime",
        99 to "Documentary", 18 to "Drama", 10751 to "Family", 14 to "Fantasy", 36 to "History",
        27 to "Horror", 10402 to "Music", 9648 to "Mystery", 10749 to "Romance", 878 to "Sci-Fi",
        10770 to "TV Movie", 53 to "Thriller", 10752 to "War", 37 to "Western"
    )

    private val TV_GENRES = mapOf(
        10759 to "Action & Adventure", 16 to "Animation", 35 to "Comedy", 80 to "Crime",
        99 to "Documentary", 18 to "Drama", 10751 to "Family", 10762 to "Kids", 9648 to "Mystery",
        10763 to "News", 10764 to "Reality", 10765 to "Sci-Fi & Fantasy", 10766 to "Soap",
        10767 to "Talk", 10768 to "War & Politics", 37 to "Western"
    )

    private val LANG_MAP = mapOf(
        "english" to "en", "eng" to "en", "tamil" to "ta", "tam" to "ta", "telugu" to "te", "tel" to "te",
        "hindi" to "hi", "hin" to "hi", "malayalam" to "ml", "mal" to "ml", "kannada" to "kn", "kan" to "kn",
        "bengali" to "bn", "ben" to "bn", "marathi" to "mr", "mar" to "mr", "punjabi" to "pa", "pun" to "pa",
        "gujarati" to "gu", "urdu" to "ur", "korean" to "ko", "kor" to "ko", "japanese" to "ja", "jap" to "ja",
        "chinese" to "zh", "mandarin" to "zh", "cantonese" to "cn", "spanish" to "es", "french" to "fr",
        "german" to "de", "italian" to "it", "portuguese" to "pt", "russian" to "ru", "arabic" to "ar",
        "thai" to "th", "turkish" to "tr", "indonesian" to "id", "vietnamese" to "vi"
    )

    fun init(context: Context) {
        if (cacheDir == null) {
            cacheDir = File(context.applicationContext.cacheDir, "maxx_tmdb_cache").apply { mkdirs() }
        }
    }

    fun toIso6391(language: String?): String {
        if (language.isNullOrBlank()) return "en"
        val first = language.split("+", ",", "/", "|").firstOrNull()?.trim()?.lowercase(Locale.US).orEmpty()
        if (first.length == 2 && first.all { it in 'a'..'z' }) return first
        return LANG_MAP[first] ?: "en"
    }

    fun toDisplayLanguage(codeOrName: String?): String {
        if (codeOrName.isNullOrBlank()) return "English"
        val trimmed = codeOrName.trim()
        val lower = trimmed.lowercase(Locale.US)
        if (lower == "cn") return "Cantonese"
        if (lower == "xx") return ""
        val iso = if (lower.length == 2 && lower.all { it in 'a'..'z' }) lower else LANG_MAP[lower]
        if (iso != null) {
            val name = Locale(iso).getDisplayLanguage(Locale.ENGLISH)
            if (name.isNotBlank() && !name.equals(iso, ignoreCase = true)) {
                return name.replaceFirstChar { it.uppercase() }
            }
        }
        return trimmed.replaceFirstChar { it.uppercase() }
    }

    private val SHORT_LANG_CODES = mapOf(
        "ta" to "TAM", "te" to "TEL", "hi" to "HIN", "ml" to "MAL", "kn" to "KAN",
        "en" to "ENG", "bn" to "BEN", "mr" to "MAR", "pa" to "PAN", "gu" to "GUJ",
        "ur" to "URD", "ja" to "JPN", "ko" to "KOR", "zh" to "ZHO", "cn" to "YUE",
        "es" to "SPA", "fr" to "FRA", "de" to "DEU", "it" to "ITA", "pt" to "POR",
        "ru" to "RUS", "ar" to "ARA", "th" to "THA", "tr" to "TUR", "id" to "IND",
        "vi" to "VIE"
    )

    private val RELEASE_LANG_RULES = listOf(
        Regex("""(?i)\b(tamil|tam)\b""") to "Tamil",
        Regex("""(?i)\b(telugu|tel)\b""") to "Telugu",
        Regex("""(?i)\b(hindi|hin)\b""") to "Hindi",
        Regex("""(?i)\b(malayalam|mal)\b""") to "Malayalam",
        Regex("""(?i)\b(kannada|kan)\b""") to "Kannada",
        Regex("""(?i)\b(english|eng)\b""") to "English",
        Regex("""(?i)\b(bengali|ben)\b""") to "Bengali",
        Regex("""(?i)\b(marathi|mar)\b""") to "Marathi",
        Regex("""(?i)\b(punjabi|pan)\b""") to "Punjabi",
        Regex("""(?i)\b(korean|kor)\b""") to "Korean",
        Regex("""(?i)\b(japanese|jap|jpn)\b""") to "Japanese"
    )

    /** Extract declared audio languages from a release title, or `"auto"` for TMDB native language. */
    fun detectReleaseLanguages(rawTitle: String?): String {
        if (rawTitle.isNullOrBlank()) return "auto"
        val found = LinkedHashSet<String>()
        for ((rx, label) in RELEASE_LANG_RULES) {
            if (rx.containsMatchIn(rawTitle)) found.add(label)
        }
        return if (found.isEmpty()) "auto" else found.joinToString(" + ")
    }

    /**
     * Format language(s) for the poster Top Badge:
     * - 1 language  -> full name (`English`, `Tamil`, `Hindi`)
     * - 2+ languages -> 3-letter uppercase codes joined with ` + ` (`TAM + ENG`, `HIN + TAM + TEL`)
     */
    fun formatLanguageBadge(rawOrIso: String?): String {
        if (rawOrIso.isNullOrBlank()) return ""
        val trimmed = rawOrIso.trim()
        if (trimmed.equals("xx", true) || trimmed.equals("auto", true) ||
            trimmed.lowercase(Locale.US) in setOf("0", "off", "false", "no", "none", "hide")
        ) return ""

        val tokens = trimmed.split(Regex("""\s*(?:\+|,|/|&|\|)\s*"""))
            .map { it.trim() }
            .filter { it.isNotBlank() }

        val entries = LinkedHashMap<String, String>()
        for (tok in tokens) {
            val lower = tok.lowercase(Locale.US)
            if (lower == "multi audio" || lower == "dual audio" || lower == "multi") continue
            val iso = when {
                lower == "cn" -> "cn"
                lower.length == 2 && lower.all { it in 'a'..'z' } -> lower
                else -> LANG_MAP[lower]
            }
            val fullName = if (iso != null) {
                toDisplayLanguage(iso).also { if (it.isBlank()) null }.takeIf { it.isNotBlank() }
                    ?: ""
            } else {
                tok.replaceFirstChar { it.uppercase() }
            }
            if (fullName.isBlank()) continue
            val shortCode = if (iso != null) {
                SHORT_LANG_CODES[iso] ?: runCatching {
                    Locale(iso).isO3Language.uppercase(Locale.US).takeIf { it.isNotBlank() }
                }.getOrNull() ?: fullName.take(3).uppercase(Locale.US)
            } else {
                fullName.take(3).uppercase(Locale.US)
            }
            entries.putIfAbsent(fullName, shortCode)
        }

        return when (entries.size) {
            0 -> if (trimmed.contains("multi", true)) "Multi Audio" else ""
            1 -> entries.keys.first()
            else -> entries.values.joinToString(" + ")
        }
    }

    fun cleanTitle(raw: String): String {
        return raw
            .replace(Regex("""^\[[^\]]+\]\s*"""), "")
            .replace(Regex("""\((?:19\d{2}|20\d{2})\)"""), " ")
            .replace(Regex("""\b(?:19\d{2}|20\d{2})\b"""), " ")
            .replace(Regex("""(?i)\bS\d{1,3}(?:\s*E(?:P)?\s*\(?[\d\-]+\)?)?\b"""), " ")
            .replace(Regex("""(?i)\bSeason\s*\d+\b.*"""), " ")
            .replace(Regex("""(?i)\bEP\s*\(?[\d\-]+\)?\b"""), " ")
            .replace(Regex("""(?i)\bDAY\s*\d+\b"""), " ")
            .replace(Regex("""(?i)\b(?:All\s*Episodes|Full\s*Movie|Full\s*Series|Watch\s*Online)\b.*"""), " ")
            .replace(Regex("""(?i)\b(?:Tamil|Telugu|Hindi|Malayalam|Kannada|English|Bengali|Marathi|Punjabi|Dual\s*Audio|Multi\s*Audio|Eng)\b"""), " ")
            .replace(Regex("""(?i)\b(?:TRUE|DS4K|WEB-?DL|WEBRip|HDRip|PreDVD|DVDScr|CAM|HQ-?HDTC|HDTC|TC|BluRay|HDTV|SDTV|HQ|Clean\s*Audio|UNTOUCHED|UNCUT|RELOADED|Rips?)\b.*"""), " ")
            .replace(Regex("""(?i)\b(?:4K|2160p|1080p|720p|480p|320p|10Bit|AVC|HEVC|x264|x265|H\.?264|H\.?265|AV1|SDR|HDR|DV|DDP?\s*5\.1|DD\+?5\.1|DD\+?2\.0|AAC\s*2\.0|AAC|ESub|Studio-?Dub)\b"""), " ")
            .replace(Regex("""(?i)\b\d+(?:\.\d+)?\s*(?:GB|MB)\b"""), " ")
            .replace(Regex("""[\[\]\(\)]"""), " ")
            .replace(Regex("""[\-_|:–—+]+"""), " ")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
            .ifBlank { raw.trim() }
    }

    /** Seed quick card metadata directly from an already fetched TMDB result (0 extra network calls). */
    fun seedFromSearchResult(item: TmdbSearchResult, isTv: Boolean): TmdbQuickMeta? {
        val id = item.id ?: return null
        val title = item.resolvedTitle().ifBlank { return null }
        val gMap = if (isTv) TV_GENRES else MOVIE_GENRES
        val firstGenre = item.genreIds?.firstOrNull()?.let { gMap[it] }
        val meta = TmdbQuickMeta(
            id = id,
            isTv = isTv,
            title = title,
            year = item.resolvedYear(),
            posterPath = item.posterPath,
            backdropPath = item.backdropPath,
            originalLanguage = item.originalLanguage,
            genreName = firstGenre,
            voteAverage = item.voteAverage,
            voteCount = item.voteCount ?: 0,
            releaseDate = item.resolvedDate()
        )
        quickCache["id_${if (isTv) "tv" else "movie"}_$id"] = meta
        return meta
    }

    fun getCachedQuickById(tmdbId: Int, isTv: Boolean): TmdbQuickMeta? {
        quickCache["id_${if (isTv) "tv" else "movie"}_$tmdbId"]?.let { return it }
        val d = detailCache["${if (isTv) "tv" else "movie"}_$tmdbId"] ?: return null
        return detailToQuickMeta(d, isTv)
    }

    /**
     * Fast single-call card lookup. Checks memory + disk cache before making at most one network call.
     */
    fun matchCardBlocking(
        title: String,
        year: Int? = null,
        langIso: String = "ta",
        isTv: Boolean = false,
        imdbId: String? = null
    ): TmdbQuickMeta? {
        val clean = cleanTitle(title)
        if (clean.isBlank() && imdbId.isNullOrBlank()) return null

        val imdbKey = imdbId?.trim()?.takeIf { it.startsWith("tt") }?.let { "imdb_${if (isTv) "tv" else "movie"}_$it" }
        if (imdbKey != null && quickCache.containsKey(imdbKey)) {
            return quickCache[imdbKey]
        }

        val typeStr = if (isTv) "tv" else "movie"
        val cacheKey = "q_${typeStr}_${clean.lowercase(Locale.US)}_${year ?: 0}_$langIso"
        if (quickCache.containsKey(cacheKey)) {
            return quickCache[cacheKey]
        }

        // Exact IMDb find lookup if IMDb id is known
        if (imdbId != null && imdbId.startsWith("tt")) {
            val findJson = getJsonWithDiskCache("find_$imdbId", "$TMDB_BASE_URL/find/$imdbId?external_source=imdb_id&api_key=$TMDB_API_KEY", META_TTL_MS)
            val findObj = findJson?.let { runCatching { mapper.readValue<TmdbFindResponse>(it) }.getOrNull() }
            val hit = if (isTv) findObj?.tvResults?.firstOrNull() else findObj?.movieResults?.firstOrNull()
                ?: findObj?.tvResults?.firstOrNull()
                ?: findObj?.movieResults?.firstOrNull()
            if (hit != null) {
                val meta = seedFromSearchResult(hit, isTv)
                if (imdbKey != null) quickCache[imdbKey] = meta
                quickCache[cacheKey] = meta
                return meta
            }
        }

        val encoded = URLEncoder.encode(clean, "UTF-8")
        val searchUrl = "$TMDB_BASE_URL/search/$typeStr?query=$encoded&api_key=$TMDB_API_KEY"
        val diskKey = "s_${typeStr}_${sha1Hex("${clean.lowercase(Locale.US)}_${year ?: 0}_$langIso")}"
        val raw = getJsonWithDiskCache(diskKey, searchUrl, META_TTL_MS)
        val parsed = raw?.let { runCatching { mapper.readValue<TmdbSearchResponse>(it) }.getOrNull() }
        val results = parsed?.results.orEmpty()
        if (results.isEmpty()) {
            quickCache[cacheKey] = null
            return null
        }

        val best = pickBestMatch(clean, results, year, langIso) ?: results.firstOrNull() ?: return null
        val meta = seedFromSearchResult(best, isTv)
        quickCache[cacheKey] = meta
        return meta
    }

    /** Retrieve full TMDB detail (`images`, `credits`, `videos`, `recommendations`, `external_ids`) in one cached call. */
    fun getFullDetailBlocking(
        tmdbId: Int,
        isTv: Boolean,
        @Suppress("UNUSED_PARAMETER") preferredLangs: String = "en"
    ): TmdbDetail? {
        val typeStr = if (isTv) "tv" else "movie"
        val key = "${typeStr}_$tmdbId"
        if (detailCache.containsKey(key)) return detailCache[key]

        val append = if (isTv) "images,credits,videos,recommendations,external_ids" else "images,credits,videos,recommendations"
        val url = "$TMDB_BASE_URL/$typeStr/$tmdbId?append_to_response=$append&api_key=$TMDB_API_KEY"
        val json = getJsonWithDiskCache("det_${typeStr}_$tmdbId", url, META_TTL_MS) ?: return null
        val detail = runCatching { mapper.readValue<TmdbDetail>(json) }.getOrNull() ?: return null
        detailCache[key] = detail
        detail.images?.let { imagesCache[key] = it }
        quickCache["id_$key"] = detailToQuickMeta(detail, isTv)
        return detail
    }

    /** Slimmer detail + images call (~10KB vs ~140KB) used during lazy poster rendering on card grids. */
    fun getPosterMetaBlocking(tmdbId: Int, isTv: Boolean): TmdbDetail? {
        val typeStr = if (isTv) "tv" else "movie"
        val key = "${typeStr}_$tmdbId"
        detailCache[key]?.let { return it }
        val url = "$TMDB_BASE_URL/$typeStr/$tmdbId?append_to_response=images&api_key=$TMDB_API_KEY"
        val json = getJsonWithDiskCache("pmeta_${typeStr}_$tmdbId", url, META_TTL_MS) ?: return null
        val detail = runCatching { mapper.readValue<TmdbDetail>(json) }.getOrNull() ?: return null
        detail.images?.let { imagesCache[key] = it }
        quickCache["id_$key"] = detailToQuickMeta(detail, isTv)
        return detail
    }

    /** Lightweight `/images` endpoint cached on disk/memory for lazy on-device poster composition. */
    fun getImagesBlocking(tmdbId: Int, isTv: Boolean, @Suppress("UNUSED_PARAMETER") preferredLangs: String = "en"): TmdbImages? {
        val typeStr = if (isTv) "tv" else "movie"
        val key = "${typeStr}_$tmdbId"
        imagesCache[key]?.let { return it }
        detailCache[key]?.images?.let {
            imagesCache[key] = it
            return it
        }
        val url = "$TMDB_BASE_URL/$typeStr/$tmdbId/images?api_key=$TMDB_API_KEY"
        val json = getJsonWithDiskCache("img_${typeStr}_$tmdbId", url, META_TTL_MS) ?: return null
        val images = runCatching { mapper.readValue<TmdbImages>(json) }.getOrNull() ?: return null
        imagesCache[key] = images
        return images
    }

    /** Convenience helper for provider `load(url)` pages to fetch rich metadata in one shot. */
    fun resolveDetailBlocking(
        title: String,
        year: Int? = null,
        langIso: String = "ta",
        isTv: Boolean = false,
        imdbId: String? = null
    ): TmdbDetail? {
        val quick = matchCardBlocking(title, year, langIso, isTv, imdbId) ?: return null
        return getFullDetailBlocking(quick.id, isTv, langIso)
    }

    fun getTrendingRankBlocking(tmdbId: Int, isTv: Boolean): Int {
        val typeStr = if (isTv) "tv" else "movie"
        val now = System.currentTimeMillis()
        val cached = trendingCache[typeStr]
        val ids = if (cached != null && now - cached.first < TREND_TTL_MS) {
            cached.second
        } else {
            val url = "$TMDB_BASE_URL/trending/$typeStr/day?page=1&api_key=$TMDB_API_KEY"
            val json = getJsonWithDiskCache("trend_$typeStr", url, TREND_TTL_MS)
            val list = json?.let { runCatching { mapper.readValue<TmdbSearchResponse>(it).results }.getOrNull() }
                ?.mapNotNull { it.id } ?: emptyList()
            if (list.isNotEmpty()) trendingCache[typeStr] = now to list
            list
        }
        val idx = ids.indexOf(tmdbId)
        return if (idx in 0 until 20) idx + 1 else 0
    }

    fun toActors(detail: TmdbDetail): List<ActorData> {
        return detail.credits?.cast?.take(15)?.mapNotNull { member ->
            val name = member.name?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val photo = member.profilePath?.let { "https://image.tmdb.org/t/p/w185$it" }
            ActorData(Actor(name, photo), roleString = member.character?.trim())
        } ?: emptyList()
    }

    fun toTrailerUrls(detail: TmdbDetail): List<String> {
        return detail.videos?.results.orEmpty()
            .filter { it.site.equals("YouTube", true) && !it.key.isNullOrBlank() }
            .sortedByDescending { it.type.equals("Trailer", true) }
            .take(2)
            .map { "https://www.youtube.com/watch?v=${it.key}" }
    }

    fun toRecommendations(
        detail: TmdbDetail,
        api: MainAPI,
        isTv: Boolean,
        buildUrl: (TmdbSearchResult) -> String
    ): List<SearchResponse> {
        val recs = detail.recommendations?.results ?: return emptyList()
        return recs.take(12).mapNotNull { r ->
            val id = r.id ?: return@mapNotNull null
            val title = r.resolvedTitle().takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val seed = seedFromSearchResult(r, isTv)
            val poster = OnDevicePosterServer.buildPosterUrl(
                PosterRequestSpec(
                    tmdbId = id,
                    isTv = isTv,
                    logoLang = r.originalLanguage ?: "en",
                    displayLang = "auto",
                    fallbackPosterUrl = seed?.directPosterUrl("w342"),
                    posterPath = r.posterPath,
                    genre = seed?.genreName,
                    rating = r.voteAverage
                )
            )
            if (isTv) {
                api.newTvSeriesSearchResponse(title, buildUrl(r), TvType.TvSeries) {
                    this.posterUrl = poster
                    this.year = r.resolvedYear()
                }
            } else {
                api.newMovieSearchResponse(title, buildUrl(r), TvType.Movie) {
                    this.posterUrl = poster
                    this.year = r.resolvedYear()
                }
            }
        }
    }

    private fun detailToQuickMeta(d: TmdbDetail, isTv: Boolean): TmdbQuickMeta {
        return TmdbQuickMeta(
            id = d.id ?: 0,
            isTv = isTv,
            title = d.resolvedTitle(),
            year = d.resolvedYear(),
            posterPath = d.posterPath,
            backdropPath = d.backdropPath,
            originalLanguage = d.originalLanguage,
            genreName = d.genres?.firstOrNull()?.name,
            voteAverage = d.voteAverage,
            voteCount = d.voteCount ?: 0,
            releaseDate = d.resolvedDate(),
            lastAirDate = d.lastAirDate,
            status = d.status,
            showType = d.showType
        )
    }

    private fun pickBestMatch(
        cleanTitle: String,
        results: List<TmdbSearchResult>,
        year: Int?,
        langIso: String
    ): TmdbSearchResult? {
        val qNorm = cleanTitle.lowercase(Locale.US).replace(Regex("""[^a-z0-9]"""), "")
        val qTokens = cleanTitle.lowercase(Locale.US).split(Regex("""[^a-z0-9]+""")).filter { it.isNotBlank() }.toSet()
        var bestScore = -1
        var best: TmdbSearchResult? = null

        for (item in results) {
            var score = 0
            val cands = listOfNotNull(item.title, item.originalTitle, item.name, item.originalName)
            var titlePts = 0
            for (c in cands) {
                val norm = c.lowercase(Locale.US).replace(Regex("""[^a-z0-9]"""), "")
                val toks = c.lowercase(Locale.US).split(Regex("""[^a-z0-9]+""")).filter { it.isNotBlank() }.toSet()
                val pts = when {
                    norm == qNorm -> 100
                    norm.startsWith(qNorm) || qNorm.startsWith(norm) -> 70
                    else -> {
                        val shared = qTokens.intersect(toks).size
                        if (shared > 0 && qTokens.isNotEmpty()) (shared * 55) / qTokens.size else 0
                    }
                }
                if (pts > titlePts) titlePts = pts
            }
            score += titlePts

            val itemYear = item.resolvedYear()
            if (year != null && itemYear != null) {
                score += when {
                    itemYear == year -> 45
                    abs(itemYear - year) == 1 -> 20
                    else -> -20
                }
            }
            if (item.originalLanguage.equals(langIso, ignoreCase = true)) score += 30
            if (!item.posterPath.isNullOrBlank()) score += 5

            if (score > bestScore) {
                bestScore = score
                best = item
            }
        }
        return if (bestScore >= 30) best else null
    }

    private fun getJsonWithDiskCache(cacheKey: String, url: String, ttlMs: Long): String? {
        val file = cacheDir?.let { File(it, "$cacheKey.json") }
        if (file != null && file.exists()) {
            val age = System.currentTimeMillis() - file.lastModified()
            if (age in 0 until ttlMs) {
                val cached = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
                if (!cached.isNullOrBlank()) return cached
            }
        }
        val req = Request.Builder().url(url).header("Accept", "application/json").build()
        val body = runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body.string() else null
            }
        }.getOrNull()
        if (!body.isNullOrBlank() && file != null) {
            runCatching {
                val tmp = File(file.parentFile, "${cacheKey}.tmp")
                tmp.writeText(body, Charsets.UTF_8)
                tmp.renameTo(file)
            }
        }
        return body
    }

    fun sha1Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(24)
    }
}
