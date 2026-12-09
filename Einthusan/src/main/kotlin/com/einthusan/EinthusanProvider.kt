package com.einthusan

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.maxx.tmdb.OnDevicePosterServer
import com.maxx.tmdb.PosterRequestSpec
import com.maxx.tmdb.SharedTmdbClient
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

class EinthusanProvider : MainAPI() {
    override var name = "Einthusan"
    override var mainUrl = "https://einthusan.tv"
    override val supportedTypes = setOf(TvType.Movie)
    override var lang = "ta"

    override val hasMainPage = true
    override val hasQuickSearch = true

    override val mainPage = mainPageOf(
        // Tamil
        MainPageData(name = "Tamil - Featured & Browse", data = "movie/browse/?lang=tamil"),
        MainPageData(name = "Tamil - Recently Added", data = "movie/results/?find=Recent&lang=tamil"),
        MainPageData(name = "Tamil - Popular (Past 30 Days)", data = "movie/results/?find=Popularity&lang=tamil&ptype=view&tp=l30d"),
        MainPageData(name = "Tamil - Top Rated (All Time)", data = "movie/results/?find=Popularity&lang=tamil&ptype=rating&tp=alltime"),
        MainPageData(name = "Tamil - Most Viewed (All Time)", data = "movie/results/?find=Popularity&lang=tamil&ptype=view&tp=alltime"),
        MainPageData(name = "Tamil - Staff Picks", data = "movie/results/?find=StaffPick&lang=tamil"),
        MainPageData(name = "Tamil - Regional Hits", data = "movie/results/?find=RegionalHit&lang=tamil"),
        MainPageData(name = "Tamil - Year 2025", data = "movie/results/?find=Year&lang=tamil&year=2025"),

        // Telugu
        MainPageData(name = "Telugu - Featured & Browse", data = "movie/browse/?lang=telugu"),
        MainPageData(name = "Telugu - Popular (Past 30 Days)", data = "movie/results/?find=Popularity&lang=telugu&ptype=view&tp=l30d"),
        MainPageData(name = "Telugu - Top Rated (All Time)", data = "movie/results/?find=Popularity&lang=telugu&ptype=rating&tp=alltime"),
        MainPageData(name = "Telugu - Most Viewed (All Time)", data = "movie/results/?find=Popularity&lang=telugu&ptype=view&tp=alltime"),
        MainPageData(name = "Telugu - Staff Picks", data = "movie/results/?find=StaffPick&lang=telugu"),
        MainPageData(name = "Telugu - Regional Hits", data = "movie/results/?find=RegionalHit&lang=telugu"),
        MainPageData(name = "Telugu - Year 2026", data = "movie/results/?find=Year&lang=telugu&year=2026"),

        // Hindi
        MainPageData(name = "Hindi - Featured & Browse", data = "movie/browse/?lang=hindi"),
        MainPageData(name = "Hindi - Recently Added", data = "movie/results/?find=Recent&lang=hindi"),
        MainPageData(name = "Hindi - Popular (Past 30 Days)", data = "movie/results/?find=Popularity&lang=hindi&ptype=view&tp=l30d"),
        MainPageData(name = "Hindi - Top Rated (All Time)", data = "movie/results/?find=Popularity&lang=hindi&ptype=rating&tp=alltime"),
        MainPageData(name = "Hindi - Most Viewed (All Time)", data = "movie/results/?find=Popularity&lang=hindi&ptype=view&tp=alltime"),
        MainPageData(name = "Hindi - Staff Picks", data = "movie/results/?find=StaffPick&lang=hindi"),
        MainPageData(name = "Hindi - Regional Hits", data = "movie/results/?find=RegionalHit&lang=hindi"),
        MainPageData(name = "Hindi - Year 2026", data = "movie/results/?find=Year&lang=hindi&year=2026"),

        // Malayalam
        MainPageData(name = "Malayalam - Featured & Browse", data = "movie/browse/?lang=malayalam"),
        MainPageData(name = "Malayalam - Recently Added", data = "movie/results/?find=Recent&lang=malayalam"),
        MainPageData(name = "Malayalam - Popular (Past 30 Days)", data = "movie/results/?find=Popularity&lang=malayalam&ptype=view&tp=l30d"),
        MainPageData(name = "Malayalam - Top Rated (All Time)", data = "movie/results/?find=Popularity&lang=malayalam&ptype=rating&tp=alltime"),
        MainPageData(name = "Malayalam - Staff Picks", data = "movie/results/?find=StaffPick&lang=malayalam"),
        MainPageData(name = "Malayalam - Regional Hits", data = "movie/results/?find=RegionalHit&lang=malayalam"),

        // Kannada
        MainPageData(name = "Kannada - Featured & Browse", data = "movie/browse/?lang=kannada"),
        MainPageData(name = "Kannada - Recently Added", data = "movie/results/?find=Recent&lang=kannada"),
        MainPageData(name = "Kannada - Popular (Past 30 Days)", data = "movie/results/?find=Popularity&lang=kannada&ptype=view&tp=l30d"),
        MainPageData(name = "Kannada - Top Rated (All Time)", data = "movie/results/?find=Popularity&lang=kannada&ptype=rating&tp=alltime"),
        MainPageData(name = "Kannada - Staff Picks", data = "movie/results/?find=StaffPick&lang=kannada"),
        MainPageData(name = "Kannada - Regional Hits", data = "movie/results/?find=RegionalHit&lang=kannada"),

        // Bengali, Marathi, Punjabi
        MainPageData(name = "Bengali - Recently Added", data = "movie/results/?find=Recent&lang=bengali"),
        MainPageData(name = "Bengali - Popular", data = "movie/results/?find=Popularity&lang=bengali&ptype=view&tp=alltime"),
        MainPageData(name = "Marathi - Recently Added", data = "movie/results/?find=Recent&lang=marathi"),
        MainPageData(name = "Marathi - Popular", data = "movie/results/?find=Popularity&lang=marathi&ptype=view&tp=alltime"),
        MainPageData(name = "Punjabi - Recently Added", data = "movie/results/?find=Recent&lang=punjabi"),
        MainPageData(name = "Punjabi - Popular", data = "movie/results/?find=Popularity&lang=punjabi&ptype=view&tp=alltime")
    )

    companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

        val DEFAULT_HEADERS = mapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9"
        )

        private const val REC_CACHE_TTL_MS = 10L * 60L * 1000L
        private val recDocCache = ConcurrentHashMap<String, Pair<Long, org.jsoup.nodes.Document>>()

        fun fixUrl(url: String): String {
            return when {
                url.startsWith("//") -> "https:$url"
                url.startsWith("/") -> "https://einthusan.tv$url"
                else -> url
            }
        }

        fun decodeObfuscated(encoded: String): String? {
            if (encoded.length < 13) return null
            return try {
                val len = encoded.length
                val rearranged = encoded.substring(0, 10) + encoded.last() + encoded.substring(12, len - 1)
                val padding = (4 - (rearranged.length % 4)) % 4
                val padded = rearranged + "=".repeat(padding)
                val decodedBytes = try {
                    android.util.Base64.decode(padded, android.util.Base64.DEFAULT)
                } catch (_: Throwable) {
                    java.util.Base64.getDecoder().decode(padded)
                }
                String(decodedBytes, Charsets.UTF_8)
            } catch (_: Exception) {
                null
            }
        }

        fun extractLanguage(url: String, textContext: String? = null, fallback: String = "Tamil"): String {
            val urlLang = Regex("""[?&]lang=([a-zA-Z]+)""").find(url)?.groupValues?.get(1)?.trim()
            if (!urlLang.isNullOrBlank()) {
                return urlLang.lowercase().replaceFirstChar { it.uppercase() }
            }
            if (!textContext.isNullOrBlank()) {
                val supported = listOf("Tamil", "Telugu", "Hindi", "Malayalam", "Kannada", "Bengali", "Marathi", "Punjabi")
                for (l in supported) {
                    if (Regex("""\b$l\b""", RegexOption.IGNORE_CASE).containsMatchIn(textContext)) {
                        return l
                    }
                }
            }
            return fallback.lowercase().replaceFirstChar { it.uppercase() }
        }

        suspend fun extractEinthusanLinks(
            moviePageUrl: String,
            callback: (ExtractorLink) -> Unit
        ): Boolean {
            val fixedUrl = fixUrl(moviePageUrl)
            val movieIdMatch = Regex("""/movie/watch/([^/?]+)""").find(fixedUrl)
            val movieId = movieIdMatch?.groupValues?.get(1) ?: return false

            var standardFound = false
            var uhdFound = false

            // 1. Direct CDN MP4 extraction FIRST (concurrent across cdn2/cdn1 UHD + HD)
            val cdnCandidates = listOf("cdn2", "cdn1").flatMap { cdn ->
                listOf(
                    Triple("https://$cdn.einthusan.io/etv/content/B$movieId.mp4", "Einthusan 4K UHD" to "Einthusan - 4K UHD (Direct MP4)", Qualities.P2160.value),
                    Triple("https://$cdn.einthusan.io/etv/content/D$movieId.mp4", "Einthusan HD" to "Einthusan - 1080p Full HD (Direct MP4)", Qualities.P1080.value)
                )
            }
            val foundCdnLinks = cdnCandidates.amap { (cdnUrl, labels, qual) ->
                try {
                    val head = app.head(cdnUrl, headers = DEFAULT_HEADERS, timeout = 4)
                    if (head.code in 200..299) Triple(cdnUrl, labels, qual) else null
                } catch (_: Exception) {
                    null
                }
            }.filterNotNull()

            if (foundCdnLinks.isNotEmpty()) {
                foundCdnLinks.distinctBy { it.third }.sortedByDescending { it.third }.forEach { (cdnUrl, labels, qual) ->
                    callback(
                        newExtractorLink(
                            source = labels.first,
                            name = labels.second,
                            url = cdnUrl,
                            type = ExtractorLinkType.VIDEO
                        ) {
                            this.referer = "https://einthusan.tv/"
                            this.quality = qual
                        }
                    )
                    if (qual == Qualities.P2160.value) uhdFound = true else standardFound = true
                }
                return true
            }

            // 2. Fallback: Fetch movie watch page to acquire CSRF tokens, pingables and AJAX session links
            try {
                val pageResp = app.get(fixedUrl, headers = DEFAULT_HEADERS, timeout = 30)
                val pageDoc = pageResp.document
                val cookies = pageResp.cookies
                val cookieHeader = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }

                var lang = Regex("""[?&]lang=([a-zA-Z]+)""").find(fixedUrl)?.groupValues?.get(1)?.lowercase()
                if (lang.isNullOrBlank()) {
                    lang = extractLanguage(fixedUrl, pageDoc.text()).lowercase()
                }

                val rawPageId = pageDoc.selectFirst("html")?.attr("data-pageid")?.ifBlank { null }
                    ?: Regex("""data-pageid="([^"]+)"""").find(pageResp.text)?.groupValues?.get(1)
                val pageId = rawPageId?.let { org.jsoup.parser.Parser.unescapeEntities(it, true) }

                val rawEjpingables = pageDoc.selectFirst("section#UIVideoPlayer")?.attr("data-ejpingables")?.ifBlank { null }
                    ?: Regex("""data-ejpingables="([^"]+)"""").find(pageResp.text)?.groupValues?.get(1)
                val ejpingables = rawEjpingables?.let { org.jsoup.parser.Parser.unescapeEntities(it, true) }

                if (!pageId.isNullOrBlank() && !ejpingables.isNullOrBlank()) {
                    val ajaxUrl = "https://einthusan.tv/ajax/movie/watch/$movieId/?lang=$lang"
                    val ajaxHeaders = mutableMapOf(
                        "User-Agent" to USER_AGENT,
                        "Accept" to "application/json, text/javascript, */*; q=0.01",
                        "Accept-Language" to "en-US,en;q=0.9",
                        "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8",
                        "X-Requested-With" to "XMLHttpRequest",
                        "Referer" to fixedUrl,
                        "Origin" to "https://einthusan.tv"
                    )
                    if (cookieHeader.isNotBlank()) {
                        ajaxHeaders["Cookie"] = cookieHeader
                    }

                    val payload = mapOf(
                        "xEvent" to "UIVideoPlayer.PingOutcome",
                        "xJson" to """{"EJOutcomes":"$ejpingables","NativeHLS":false}""",
                        "gorilla.csrf.Token" to pageId
                    )

                    val ajaxResp = app.post(
                        ajaxUrl,
                        headers = ajaxHeaders,
                        data = payload,
                        cookies = cookies,
                        timeout = 30
                    )

                    if (ajaxResp.code in 200..299) {
                        val jsonTree = parseJson<Map<String, Any>>(ajaxResp.text)
                        val dataObj = jsonTree["Data"] as? Map<*, *>
                        val ejLinks = dataObj?.get("EJLinks") as? String

                        if (!ejLinks.isNullOrBlank() && ejLinks.length >= 13) {
                            val decodedJson = decodeObfuscated(ejLinks)
                            if (decodedJson != null) {
                                val linksObj = parseJson<Map<String, Any>>(decodedJson)
                                val datacenter = linksObj["Datacenter"] as? String ?: "CDN"

                                // HLS Adaptive Stream
                                val hls = linksObj["HLSLink"] as? String
                                if (!hls.isNullOrBlank()) {
                                    callback(
                                        newExtractorLink(
                                            source = "Einthusan HLS",
                                            name = "Einthusan - Adaptive HLS ($datacenter)",
                                            url = hls,
                                            type = ExtractorLinkType.M3U8
                                        ) {
                                            this.referer = "https://einthusan.tv/"
                                            this.quality = Qualities.Unknown.value
                                        }
                                    )
                                    standardFound = true
                                }

                                // MP4 Full HD 1080p Stream
                                val mp4 = linksObj["MP4Link"] as? String
                                if (!mp4.isNullOrBlank()) {
                                    callback(
                                        newExtractorLink(
                                            source = "Einthusan HD",
                                            name = "Einthusan - 1080p Full HD ($datacenter)",
                                            url = mp4,
                                            type = ExtractorLinkType.VIDEO
                                        ) {
                                            this.referer = "https://einthusan.tv/"
                                            this.quality = Qualities.P1080.value
                                        }
                                    )
                                    standardFound = true
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {}

            // 3. Fallback direct link attempt for any movie ID if still not found
            if (!standardFound && !uhdFound) {
                val fallbackUrl = "https://cdn2.einthusan.io/etv/content/D$movieId.mp4"
                callback(
                    newExtractorLink(
                        source = "Einthusan Fallback",
                        name = "Einthusan - HD Direct (Fallback)",
                        url = fallbackUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = "https://einthusan.tv/"
                        this.quality = Qualities.P1080.value
                    }
                )
                return true
            }

            return uhdFound || standardFound
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val separator = if (request.data.contains("?")) "&" else "?"
        val url = "$mainUrl/${request.data}${separator}page=$page"

        val response = try {
            app.get(url, headers = DEFAULT_HEADERS, timeout = 12)
        } catch (_: Exception) {
            null
        }

        if (response == null || response.code !in 200..299) {
            return newHomePageResponse(emptyList(), hasNext = false)
        }

        val doc = response.document
        val langFromReq = Regex("""lang=([a-zA-Z]+)""").find(request.data)?.groupValues?.get(1)
        val movies = parseMovieList(doc, defaultLanguage = langFromReq)

        if (movies.isEmpty()) {
            return newHomePageResponse(emptyList(), hasNext = false)
        }

        val hasNext = movies.isNotEmpty() && (
            doc.selectFirst("a.next, .pagination a, div.numerical-nav a") != null ||
            movies.size >= 8
        )

        return newHomePageResponse(
            listOf(HomePageList(request.name, movies)),
            hasNext = hasNext
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val languages = listOf("tamil", "telugu", "hindi", "malayalam", "kannada", "bengali", "marathi", "punjabi")

        val results = languages.amap { lang ->
            val searchUrl = "$mainUrl/movie/results/?query=$encoded&lang=$lang"
            val doc = try {
                app.get(searchUrl, headers = DEFAULT_HEADERS, timeout = 10).document
            } catch (_: Exception) {
                null
            } ?: return@amap emptyList()

            parseMovieList(doc, defaultLanguage = lang)
        }.flatten()

        return results.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val fixedUrl = fixUrl(url)
        val doc = app.get(fixedUrl, headers = DEFAULT_HEADERS, timeout = 12).document

        val summary = doc.selectFirst("section#UIMovieSummary")
        val rawTitle = summary?.selectFirst("a.title h2, a.title h3, a.title, h1, h2, h3")?.text()?.trim()
            ?: doc.selectFirst("h1, h2, h3")?.text()?.trim()
            ?: "Einthusan Movie"

        val yearText = summary?.selectFirst(".info p")?.text()
        val scrapedYear = Regex("""\b(19\d{2}|20\d{2})\b""").find(yearText ?: "")?.value?.toIntOrNull()
        val scrapedPlot = summary?.selectFirst("p.synopsis")?.text()?.trim()

        val scrapedCover = summary?.selectFirst("a#movie_cover_link img, .block1 img, img")?.attr("src")?.let { fixUrl(it) }
            ?: doc.selectFirst("img.cover, a#movie_cover_link img, img")?.attr("src")?.let { fixUrl(it) }

        val displayLang = extractLanguage(fixedUrl, yearText ?: doc.text())
        val isoLang = SharedTmdbClient.toIso6391(displayLang)
        val cleanRaw = SharedTmdbClient.cleanTitle(rawTitle)

        val scrapedActors = summary?.select(".professionals .prof")?.mapNotNull { prof ->
            val actorName = prof.selectFirst("p")?.text()?.trim() ?: return@mapNotNull null
            val role = prof.selectFirst("label")?.text()?.trim() ?: "Cast"
            ActorData(Actor(actorName), roleString = role)
        } ?: emptyList()

        val scrapedTags = summary?.select(".info span, .info p")?.map { it.text().trim() }?.filter { it.isNotBlank() }

        // Fetch TMDB detail and language recommendations concurrently
        var tmdb: com.maxx.tmdb.TmdbDetail? = null
        var recDoc: org.jsoup.nodes.Document? = null
        listOf(0, 1).amap { task ->
            if (task == 0) {
                tmdb = try {
                    SharedTmdbClient.resolveDetailBlocking(cleanRaw, scrapedYear, isoLang, isTv = false)
                } catch (_: Exception) {
                    null
                }
            } else {
                val langKey = displayLang.lowercase()
                val now = System.currentTimeMillis()
                val cached = recDocCache[langKey]
                recDoc = if (cached != null && now - cached.first < REC_CACHE_TTL_MS) {
                    cached.second
                } else {
                    try {
                        val recUrl = "$mainUrl/movie/results/?find=Popularity&lang=$langKey&ptype=view&tp=l30d"
                        val d = app.get(recUrl, headers = DEFAULT_HEADERS, timeout = 8).document
                        recDocCache[langKey] = now to d
                        d
                    } catch (_: Exception) {
                        null
                    }
                }
            }
        }

        val resolvedTmdb = tmdb
        val baseTitle = resolvedTmdb?.resolvedTitle()?.ifBlank { null } ?: cleanRaw
        val finalTitle = if (baseTitle.contains(displayLang, ignoreCase = true)) {
            baseTitle
        } else {
            "$baseTitle ($displayLang)"
        }

        val tmdbPoster = resolvedTmdb?.directPosterUrl("w500")
        val finalPoster = OnDevicePosterServer.buildPosterUrl(
            PosterRequestSpec(
                tmdbId = resolvedTmdb?.id,
                isTv = false,
                queryTitle = if (resolvedTmdb == null) cleanRaw else null,
                year = resolvedTmdb?.resolvedYear() ?: scrapedYear,
                logoLang = isoLang,
                displayLang = displayLang,
                fallbackPosterUrl = tmdbPoster ?: scrapedCover,
                posterPath = resolvedTmdb?.posterPath,
                genre = resolvedTmdb?.genres?.firstOrNull()?.name,
                rating = resolvedTmdb?.voteAverage
            )
        ) ?: tmdbPoster ?: scrapedCover
        val finalBackdrop = resolvedTmdb?.backdropUrl() ?: scrapedCover
        val finalLogo = resolvedTmdb?.logoUrl(isoLang)
        val basePlot = resolvedTmdb?.overview?.ifBlank { null } ?: scrapedPlot
        val finalYear = resolvedTmdb?.resolvedYear() ?: scrapedYear
        val finalPlot = buildString {
            append("Language: $displayLang • Year: ${finalYear ?: "N/A"}")
            if (!basePlot.isNullOrBlank()) {
                append("\n\n")
                append(basePlot)
            }
        }
        val finalTags = resolvedTmdb?.genres?.mapNotNull { it.name }?.ifEmpty { null } ?: scrapedTags
        val finalActors = resolvedTmdb?.let { SharedTmdbClient.toActors(it) }?.ifEmpty { null } ?: scrapedActors
        val finalTrailers = resolvedTmdb?.let {
            SharedTmdbClient.toTrailerUrls(it).map { u ->
                TrailerData(extractorUrl = u, referer = "https://www.youtube.com/", raw = false)
            }.toMutableList()
        } ?: mutableListOf()

        val finalRecs = recDoc?.let { d ->
            parseMovieList(d, defaultLanguage = displayLang)
                .filter { it.url != fixedUrl }
                .take(15)
        } ?: emptyList()

        return newMovieLoadResponse(finalTitle, fixedUrl, TvType.Movie, fixedUrl) {
            this.posterUrl = finalPoster
            this.backgroundPosterUrl = finalBackdrop
            this.logoUrl = finalLogo
            this.plot = finalPlot
            this.year = finalYear
            this.tags = finalTags
            this.actors = finalActors
            this.trailers = finalTrailers
            this.recommendations = finalRecs

            if (resolvedTmdb?.id != null) {
                val rt = resolvedTmdb.resolvedRuntime()
                if (rt != null && rt > 0) {
                    this.duration = rt
                }
                if (resolvedTmdb.voteAverage != null && resolvedTmdb.voteAverage > 0.0) {
                    this.score = Score.from10(resolvedTmdb.voteAverage)
                }
                val syncMap = mutableMapOf<String, String>()
                syncMap["tmdb"] = resolvedTmdb.id.toString()
                val imdb = resolvedTmdb.resolvedImdbId()
                if (!imdb.isNullOrBlank()) {
                    syncMap["imdb"] = imdb
                }
                this.syncData = syncMap
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return extractEinthusanLinks(data, callback)
    }

    private fun parseMovieList(
        doc: org.jsoup.nodes.Document,
        defaultLanguage: String? = null
    ): List<SearchResponse> {
        val movieElements = doc.select("section#UIMovieSummary li, div.tabview li").ifEmpty {
            doc.select("li:has(a[href*=/movie/watch/])")
        }

        val items = movieElements.mapNotNull { li ->
            val watchLinkTag = li.selectFirst("a[href*=/movie/watch/]") ?: return@mapNotNull null
            val rawHref = watchLinkTag.attr("href")
            if (rawHref.isBlank()) return@mapNotNull null

            val normalizedHref = if (defaultLanguage != null && (rawHref.endsWith("?lang=") || !rawHref.contains("lang="))) {
                if (rawHref.endsWith("?lang=")) "${rawHref}$defaultLanguage" else "$rawHref?lang=$defaultLanguage"
            } else {
                rawHref
            }
            val movieUrl = fixUrl(normalizedHref)

            val titleTag = li.selectFirst("a.title h2, a.title h3, a.title, h2, h3")
            val title = titleTag?.text()?.trim() ?: return@mapNotNull null
            if (title.isBlank()) return@mapNotNull null

            val cleanTitle = SharedTmdbClient.cleanTitle(title)
            val infoText = li.selectFirst(".info p")?.text()
            val cardYear = Regex("""\b(19\d{2}|20\d{2})\b""").find(infoText ?: "")?.value?.toIntOrNull()

            val cardLang = extractLanguage(movieUrl, infoText, defaultLanguage ?: "Tamil")
            val isoLang = SharedTmdbClient.toIso6391(cardLang)

            val displayTitle = if (cleanTitle.contains(cardLang, ignoreCase = true)) {
                cleanTitle
            } else {
                "$cleanTitle ($cardLang)"
            }

            val scrapedCover = li.selectFirst("a#movie_cover_link img, .block1 img, img")?.attr("src")?.let { fixUrl(it) }

            val finalPosterUrl = OnDevicePosterServer.buildFastCardPoster(
                title = cleanTitle,
                year = cardYear,
                isTv = false,
                logoLang = isoLang,
                displayLang = cardLang,
                scrapedPosterUrl = scrapedCover
            )

            newMovieSearchResponse(displayTitle, movieUrl, TvType.Movie) {
                this.posterUrl = finalPosterUrl
                this.year = cardYear
            }
        }

        return items.distinctBy { it.url }
    }
}
