package com.fourkhdhub

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.maxx.common.DomainTracker
import com.maxx.extractors.HubExtractors
import com.maxx.tmdb.OnDevicePosterServer
import com.maxx.tmdb.PosterRequestSpec
import com.maxx.tmdb.SharedTmdbClient
import org.jsoup.nodes.Document
import java.net.URLEncoder

class FourKHDHubProvider : MainAPI() {
    override var name = "4KHDHub"
    override var mainUrl = "https://4khdhub.one"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override var lang = "hi"
    override val hasMainPage = true
    override val hasQuickSearch = true

    companion object {
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private val DEFAULT_HEADERS = mapOf(
            "User-Agent" to UA,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        )
    }

    override val mainPage = mainPageOf(
        "" to "Latest Releases",
        "/category/2160p-HDR" to "4K HDR",
        "/category/movies" to "Latest Movies",
        "/category/hindi-movies" to "Hindi Movies",
        "/category/english-movies" to "English Movies",
        "/category/series" to "Latest Series",
        "/category/hindi-series" to "Hindi Series",
        "/category/english-series" to "English Series",
        "/category/korean-series" to "Korean Series",
        "/category/netflix" to "Netflix",
        "/category/amazon_prime_video" to "Prime Video",
        "/category/apple_tv" to "Apple TV+",
        "/category/anime" to "Anime"
    )

    private suspend fun activeBaseUrl(): String {
        val resolved = DomainTracker.getDomain("4khdhub", mainUrl)
        mainUrl = resolved
        return resolved
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = activeBaseUrl()
        val path = request.data.trimEnd('/')
        val url = if (page <= 1) "$base$path/" else "$base$path/page/$page/"
        val doc = app.get(url, headers = DEFAULT_HEADERS, referer = base).document
        val items = parseCards(doc, base)
        val hasNext = doc.selectFirst("a[rel=next], .pagination a:contains(Next), a:contains(Next »)") != null ||
            items.size >= 16
        return newHomePageResponse(HomePageList(request.name, items), hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return emptyList()
        val base = activeBaseUrl()
        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        val doc = app.get("$base/?s=$encoded", headers = DEFAULT_HEADERS, referer = base).document
        return parseCards(doc, base)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val base = activeBaseUrl()
        val fullUrl = fixRelativeUrl(url, base)
        val doc = app.get(fullUrl, headers = DEFAULT_HEADERS, referer = base).document
        val main = doc.selectFirst("main") ?: doc.body()

        val rawTitle = main.selectFirst("h1")?.text()?.trim()
            ?: doc.title().substringBefore(" - 4K").trim()
        val cleanTitle = SharedTmdbClient.cleanTitle(
            rawTitle.replace(Regex("""\s*\(\d{4}\)\s*$"""), "").trim()
        )
        val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("""\b(19\d\d|20\d\d)\b""").find(main.text())?.groupValues?.get(1)?.toIntOrNull()
        val imdbId = doc.selectFirst("a[href*='imdb.com/title/tt']")?.attr("href")
            ?.let { Regex("""tt\d+""").find(it)?.value }

        val posterUrl = main.selectFirst("img[src]")?.let { img ->
            img.attr("data-src").ifBlank { img.attr("src") }.trim()
        }?.let { fixRelativeUrl(it, base) }

        val plot = main.select("p").firstOrNull { p ->
            val t = p.text().trim()
            t.length > 50 && !t.contains("4kHDHub", ignoreCase = true)
        }?.text()?.trim()

        val seasonItems = main.select(".season-item")
        val epDownloadItems = main.select(".episode-download-item")
        val isSeries = seasonItems.isNotEmpty() || epDownloadItems.isNotEmpty()

        val tmdb = runCatching {
            SharedTmdbClient.resolveDetailBlocking(cleanTitle, year, "en", isSeries, imdbId = imdbId)
        }.getOrNull()

        val finalTitle = tmdb?.resolvedTitle()?.ifBlank { null } ?: cleanTitle
        val finalPoster = OnDevicePosterServer.buildPosterUrl(
            PosterRequestSpec(
                tmdbId = tmdb?.id,
                isTv = isSeries,
                queryTitle = if (tmdb == null) cleanTitle else null,
                year = tmdb?.resolvedYear() ?: year,
                imdbId = imdbId,
                logoLang = "en",
                displayLang = SharedTmdbClient.detectReleaseLanguages(rawTitle),
                fallbackPosterUrl = tmdb?.directPosterUrl("w500") ?: posterUrl,
                posterPath = tmdb?.posterPath,
                genre = tmdb?.genres?.firstOrNull()?.name,
                rating = tmdb?.voteAverage
            )
        ) ?: tmdb?.directPosterUrl("w500") ?: posterUrl
        val finalBackdrop = tmdb?.backdropUrl() ?: posterUrl
        val finalLogo = tmdb?.logoUrl("en")
        val finalPlot = listOfNotNull(plot, tmdb?.overview?.ifBlank { null }).distinct().joinToString("\n\n").ifBlank { null }
        val finalYear = tmdb?.resolvedYear() ?: year
        val finalTags = tmdb?.genres?.mapNotNull { it.name }.orEmpty()
        val finalActors = tmdb?.let { SharedTmdbClient.toActors(it) }?.ifEmpty { null }
        val finalTrailers = tmdb?.let {
            SharedTmdbClient.toTrailerUrls(it).map { u ->
                TrailerData(extractorUrl = u, referer = "https://www.youtube.com/", raw = false)
            }.toMutableList()
        } ?: mutableListOf()
        val syncMap = mutableMapOf<String, String>().apply {
            if (tmdb?.id != null) {
                put("tmdb", tmdb.id.toString())
                (tmdb.resolvedImdbId() ?: imdbId)?.takeIf { it.isNotBlank() }?.let { put("imdb", it) }
            } else if (!imdbId.isNullOrBlank()) {
                put("imdb", imdbId)
            }
        }

        // TV Series: group all quality editions for each (Season, Episode)
        if (seasonItems.isNotEmpty() || epDownloadItems.isNotEmpty()) {
            val grouped = sortedMapOf<Pair<Int, Int>, MutableList<LinkEntry>>(
                compareBy<Pair<Int, Int>>({ it.first }, { it.second })
            )
            val packLinks = mutableListOf<LinkEntry>()

            if (seasonItems.isNotEmpty()) {
                for (si in seasonItems) {
                    val sText = si.selectFirst(".episode-number")?.text()?.trim().orEmpty()
                    val seasonNum = Regex("""(\d+)""").find(sText)?.groupValues?.get(1)?.toIntOrNull() ?: 1
                    val editionInfo = si.selectFirst(".episode-info")?.text()?.trim().orEmpty()

                    for (epItem in si.select(".episode-download-item")) {
                        val fileTitle = epItem.selectFirst(".episode-file-title")?.text()?.trim().orEmpty()
                        val epBadge = epItem.selectFirst(".badge-psa")?.text()?.trim().orEmpty()
                        val sizeBadge = epItem.selectFirst(".badge-size")?.text()?.trim().orEmpty()
                        val epNum = Regex("""(?i)Episode[\s._-]*0*(\d+)""").find(epBadge)?.groupValues?.get(1)?.toIntOrNull()
                            ?: Regex("""(?i)\bS\d+E0*(\d+)\b""").find(fileTitle)?.groupValues?.get(1)?.toIntOrNull()
                            ?: Regex("""(?i)\bE0*(\d+)\b""").find(epBadge)?.groupValues?.get(1)?.toIntOrNull()
                            ?: continue

                        val qualityTag = extractQualityLabel(fileTitle.ifBlank { editionInfo }, sizeBadge)
                        val bucket = grouped.getOrPut(seasonNum to epNum) { mutableListOf() }
                        for (a in epItem.select("a[href]")) {
                            val href = a.attr("href").trim()
                            if (!href.startsWith("http")) continue
                            val serverTag = a.text().trim().replace("Download ", "")
                            bucket.add(LinkEntry(href, "$qualityTag [$serverTag]"))
                        }
                    }
                }
            } else {
                for (epItem in epDownloadItems) {
                    val fileTitle = epItem.selectFirst(".episode-file-title")?.text()?.trim().orEmpty()
                    val seasonNum = Regex("""(?i)\bS0*(\d+)E""").find(fileTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 1
                    val epNum = Regex("""(?i)\bS\d+E0*(\d+)\b""").find(fileTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 1
                    val sizeBadge = epItem.selectFirst(".badge-size")?.text()?.trim().orEmpty()
                    val qualityTag = extractQualityLabel(fileTitle, sizeBadge)
                    val bucket = grouped.getOrPut(seasonNum to epNum) { mutableListOf() }
                    for (a in epItem.select("a[href]")) {
                        val href = a.attr("href").trim()
                        if (href.startsWith("http")) {
                            bucket.add(LinkEntry(href, "$qualityTag [${a.text().trim().replace("Download ", "")}]"))
                        }
                    }
                }
            }

            // Include full-season pack links on any `.download-item` present on the series page
            for (dl in main.select(".download-item")) {
                val hdr = dl.selectFirst(".download-header")?.text()?.trim().orEmpty()
                for (a in dl.select("a[href]")) {
                    val href = a.attr("href").trim()
                    if (href.startsWith("http")) {
                        packLinks.add(LinkEntry(href, "$hdr [${a.text().trim().replace("Download ", "")}]"))
                    }
                }
            }

            if (grouped.isNotEmpty()) {
                val episodes = grouped.entries.map { (key, links) ->
                    val (sNum, epNum) = key
                    val payload = FourKLinkData(fullUrl, links.distinctBy { it.url }).toJson()
                    newEpisode(payload) {
                        this.name = "Episode $epNum"
                        this.season = sNum
                        this.episode = epNum
                    }
                }
                return newTvSeriesLoadResponse(finalTitle, fullUrl, TvType.TvSeries, episodes) {
                    this.posterUrl = finalPoster
                    this.backgroundPosterUrl = finalBackdrop
                    this.logoUrl = finalLogo
                    this.year = finalYear
                    this.plot = finalPlot
                    this.tags = finalTags
                    this.actors = finalActors
                    this.trailers = finalTrailers
                    if (syncMap.isNotEmpty()) this.syncData = syncMap
                    tmdb?.voteAverage?.takeIf { it > 0.0 }?.let { this.score = Score.from10(it) }
                }
            } else if (packLinks.isNotEmpty()) {
                val payload = FourKLinkData(fullUrl, packLinks.distinctBy { it.url }).toJson()
                return newTvSeriesLoadResponse(finalTitle, fullUrl, TvType.TvSeries, listOf(
                    newEpisode(payload) {
                        this.name = "$finalTitle (Pack)"
                        this.season = 1
                        this.episode = 1
                    }
                )) {
                    this.posterUrl = finalPoster
                    this.backgroundPosterUrl = finalBackdrop
                    this.logoUrl = finalLogo
                    this.year = finalYear
                    this.plot = finalPlot
                    this.tags = finalTags
                    this.actors = finalActors
                    this.trailers = finalTrailers
                    if (syncMap.isNotEmpty()) this.syncData = syncMap
                    tmdb?.voteAverage?.takeIf { it > 0.0 }?.let { this.score = Score.from10(it) }
                }
            }
        }

        // Movie: collect every `.download-item` quality edition & its mirrors
        val movieLinks = mutableListOf<LinkEntry>()
        val seen = HashSet<String>()
        for (dl in main.select(".download-item")) {
            val hdr = dl.selectFirst(".download-header")?.text()?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
            val qLabel = extractQualityLabel(hdr, "")
            for (a in dl.select("a[href]")) {
                val href = a.attr("href").trim()
                if (!href.startsWith("http") || !seen.add(href)) continue
                val serverTag = a.text().trim().replace("Download ", "")
                movieLinks.add(LinkEntry(href, "${qLabel.ifBlank { hdr }} [$serverTag]"))
            }
        }
        // Fallback direct watch/cloud links inside main if `.download-item` absent
        if (movieLinks.isEmpty()) {
            for (a in main.select("a[href]")) {
                val href = a.attr("href").trim()
                if (href.startsWith("http") &&
                    listOf("greenmotors", "gadgetsweb", "hubcloud", "hubdrive", "hubcdn", "hblinks", "hdplay4u").any {
                        href.contains(it, ignoreCase = true)
                    } &&
                    seen.add(href)
                ) {
                    movieLinks.add(LinkEntry(href, a.text().trim().ifBlank { "4KHDHub" }))
                }
            }
        }

        val payload = FourKLinkData(fullUrl, movieLinks).toJson()
        return newMovieLoadResponse(finalTitle, fullUrl, TvType.Movie, payload) {
            this.posterUrl = finalPoster
            this.backgroundPosterUrl = finalBackdrop
            this.logoUrl = finalLogo
            this.year = finalYear
            this.plot = finalPlot
            this.tags = finalTags
            this.actors = finalActors
            this.trailers = finalTrailers
            if (syncMap.isNotEmpty()) this.syncData = syncMap
            tmdb?.resolvedRuntime()?.takeIf { it > 0 }?.let { this.duration = it }
            tmdb?.voteAverage?.takeIf { it > 0.0 }?.let { this.score = Score.from10(it) }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parsed = runCatching { parseJson<FourKLinkData>(data) }.getOrNull() ?: return false
        return HubExtractors.resolveAll(parsed.links.map { it.url to it.label }, parsed.pageUrl, name, callback)
    }

    private fun parseCards(doc: Document, base: String): List<SearchResponse> {
        val seen = HashSet<String>()
        return doc.select("a.movie-card[href]").mapNotNull { card ->
            val href = card.attr("href").trim()
            if (href.isBlank() || !seen.add(href)) return@mapNotNull null
            val fullUrl = fixRelativeUrl(href, base)

            val img = card.selectFirst("img")
            val rawTitle = card.selectFirst(".movie-card-title, h3, h2")?.text()?.trim()
                ?.ifBlank { img?.attr("alt")?.trim().orEmpty() }
                ?.ifBlank { card.attr("aria-label").removeSuffix(" details").trim() }
                .orEmpty()
            if (rawTitle.isBlank()) return@mapNotNull null

            val rawPoster = img?.let { i ->
                i.attr("data-src").ifBlank { i.attr("src") }.trim()
            }?.takeIf { it.isNotBlank() }?.let { fixRelativeUrl(it, base) }

            val clean = SharedTmdbClient.cleanTitle(rawTitle)
            val cardYear = Regex("""\((\d{4})\)|\b(19\d\d|20\d\d)\b""").find(rawTitle)
                ?.let { m -> m.groupValues[1].ifBlank { m.groupValues[2] }.toIntOrNull() }
            val isTv = href.contains("-series-") || card.text().contains("Series", ignoreCase = true)
            val type = if (isTv) TvType.TvSeries else TvType.Movie
            val finalPoster = OnDevicePosterServer.buildFastCardPoster(
                title = clean,
                year = cardYear,
                isTv = isTv,
                logoLang = "en",
                displayLang = SharedTmdbClient.detectReleaseLanguages(rawTitle),
                scrapedPosterUrl = rawPoster
            )
            newMovieSearchResponse(rawTitle, fullUrl, type) {
                this.posterUrl = finalPoster
                this.year = cardYear
            }
        }
    }

    private fun extractQualityLabel(title: String, sizeBadge: String): String {
        val res = when {
            Regex("""(?i)\b(2160p|4k|uhd)\b""").containsMatchIn(title) -> "4K 2160p"
            Regex("""(?i)\b1080p\b""").containsMatchIn(title) -> "1080p"
            Regex("""(?i)\b720p\b""").containsMatchIn(title) -> "720p"
            Regex("""(?i)\b480p\b""").containsMatchIn(title) -> "480p"
            else -> ""
        }
        val codec = buildList {
            if (title.contains("HDR", true) || title.contains("DV", true)) add("HDR/DV")
            if (title.contains("AV1", true)) add("AV1")
            else if (title.contains("HEVC", true) || title.contains("H.265", true) || title.contains("x265", true)) add("HEVC")
        }.joinToString(" ")
        return listOf(res, codec, sizeBadge).filter { it.isNotBlank() }.joinToString(" | ").ifBlank { title.take(45) }
    }

    private fun fixRelativeUrl(raw: String, base: String): String {
        if (raw.startsWith("http")) return raw
        if (raw.startsWith("//")) return "https:$raw"
        return "$base/${raw.trimStart('/')}"
    }

    data class LinkEntry(
        val url: String = "",
        val label: String = ""
    )

    data class FourKLinkData(
        val pageUrl: String = "",
        val links: List<LinkEntry> = emptyList()
    )
}
