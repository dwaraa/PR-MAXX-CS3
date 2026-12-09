package com.hdhub4u

import com.fasterxml.jackson.databind.ObjectMapper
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
import org.jsoup.nodes.Element
import java.net.URLEncoder

class HDHub4uProvider : MainAPI() {
    override var name = "HDHub4u"
    override var mainUrl = "https://new17.hdhub4u.cl"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override var lang = "hi"
    override val hasMainPage = true
    override val hasQuickSearch = true

    private val mapper = ObjectMapper()

    companion object {
        private const val SEARCH_API_URL = "https://search.pingora.fyi/collections/post/documents/search"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private val DEFAULT_HEADERS = mapOf(
            "User-Agent" to UA,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        )

        private val LINK_HOST_KEYWORDS = listOf(
            "greenmotors", "gadgetsweb", "taazablog", "hubdrive", "hubcloud",
            "hubcdn", "hblinks", "hdplay4u", "hdstream4u", "gdflix", "vcloud", "hbplay"
        )
    }

    override val mainPage = mainPageOf(
        "" to "Latest Releases",
        "/category/bollywood-movies" to "Bollywood Movies",
        "/category/hollywood-movies" to "Hollywood Movies",
        "/category/south-hindi-movies" to "South Hindi Movies",
        "/category/category/web-series" to "Web Series",
        "/category/unofficial-south-hindi-dubs" to "HQ South Dubs",
        "/category/netflix" to "Netflix",
        "/category/amazon-prime-video" to "Prime Video",
        "/category/crunchyroll" to "Crunchyroll",
        "/category/action-movies" to "Action",
        "/category/thriller" to "Thriller",
        "/category/sci-fi" to "Sci-Fi"
    )

    private suspend fun activeBaseUrl(): String {
        val resolved = DomainTracker.getDomain("HDHUB4u", mainUrl)
        mainUrl = resolved
        return resolved
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = activeBaseUrl()
        val path = request.data.trimEnd('/')
        val url = if (page <= 1) "$base$path/" else "$base$path/page/$page/"
        val doc = app.get(url, headers = DEFAULT_HEADERS, referer = base).document
        val items = parseCards(doc, base)
        val hasNext = doc.selectFirst(".pagination a.next, a.next.page-numbers, .nav-links a.next") != null ||
            items.size >= 20
        return newHomePageResponse(HomePageList(request.name, items), hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return emptyList()
        val base = activeBaseUrl()

        // Primary: Typesense search API used by HDHub4u's /search.html
        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        val apiUrl = "$SEARCH_API_URL?q=$encoded&query_by=post_title,category,stars&per_page=20"
        val jsonText = runCatching {
            app.get(apiUrl, headers = DEFAULT_HEADERS, referer = "$base/").text
        }.getOrNull()

        if (!jsonText.isNullOrBlank() && jsonText.trimStart().startsWith("{")) {
            val hits = runCatching { mapper.readTree(jsonText).path("hits") }.getOrNull()
            if (hits != null && hits.isArray && hits.size() > 0) {
                val results = hits.mapNotNull { hit ->
                    val d = hit.path("document")
                    val title = d.path("post_title").asText("").trim()
                    val permalink = d.path("permalink").asText("").trim()
                    val thumb = d.path("post_thumbnail").asText("").trim()
                    if (title.isBlank() || permalink.isBlank()) return@mapNotNull null
                    val fullUrl = fixRelativeUrl(permalink, base)
                    val cleanTitle = cleanDisplayTitle(title)
                    val year = Regex("""\((\d{4})\)""").find(title)?.groupValues?.get(1)?.toIntOrNull()
                    val isTv = isSeriesText(title, permalink)
                    val type = if (isTv) TvType.TvSeries else TvType.Movie
                    val rawThumb = thumb.takeIf { it.startsWith("http") }
                    val posterUrl = OnDevicePosterServer.buildFastCardPoster(
                        title = cleanTitle,
                        year = year,
                        isTv = isTv,
                        logoLang = "en",
                        displayLang = SharedTmdbClient.detectReleaseLanguages(title),
                        scrapedPosterUrl = rawThumb
                    )
                    newMovieSearchResponse(cleanTitle, fullUrl, type) {
                        this.posterUrl = posterUrl
                        this.year = year
                    }
                }
                if (results.isNotEmpty()) return results
            }
        }

        // Fallback: direct WordPress query
        val doc = app.get("$base/?s=$encoded", headers = DEFAULT_HEADERS, referer = base).document
        return parseCards(doc, base)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val base = activeBaseUrl()
        val fullUrl = fixRelativeUrl(url, base)
        val doc = app.get(fullUrl, headers = DEFAULT_HEADERS, referer = base).document

        val rawTitle = doc.selectFirst("h1.page-title, h1.entry-title, h1")?.text()?.trim()
            ?: doc.title().substringBefore(" – HDHub4u").substringBefore(" | Full Movie").trim()
        val cleanTitle = cleanDisplayTitle(rawTitle)
        val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()

        // Clone content container without related/recent card blocks so links are isolated to the current post
        val bodyContainer = (doc.selectFirst("div.page-body, div.entry-content, main") ?: doc.body()).clone()
        bodyContainer.select("ul.recent-movies, .related-posts, .yarpp-related, footer, aside").remove()

        val posterUrl = bodyContainer.select("img[src]")
            .map { it.attr("src").trim() }
            .firstOrNull { src ->
                src.startsWith("http") &&
                    !src.endsWith(".gif", ignoreCase = true) &&
                    !src.contains("favicon", ignoreCase = true) &&
                    !src.contains("logo", ignoreCase = true) &&
                    (src.contains("tmdb.org") || src.contains("catimages") || src.contains("wp-content/uploads") || src.endsWith(".jpg") || src.endsWith(".webp"))
            }

        val imdbUrl = doc.selectFirst("a[href*='imdb.com/title/tt']")?.attr("href")?.trim()
        val imdbId = imdbUrl?.let { Regex("""tt\d+""").find(it)?.value }
        val plot = bodyContainer.select("p").firstOrNull { p ->
            val t = p.text().trim()
            t.length > 60 && !t.contains("HDHub4u", ignoreCase = true) && !t.contains("Download", ignoreCase = true)
        }?.text()?.trim()

        val seasonNum = Regex("""(?i)\bSeason[\s._-]*(\d+)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val isSeries = isSeriesText(rawTitle, fullUrl) ||
            bodyContainer.select("a[href*='hdplay4u.tv/series/']").isNotEmpty() ||
            bodyContainer.select("h3, h4, p").any { Regex("""(?i)\bEPi?SODE\s*0*\d+\b""").containsMatchIn(it.text()) }

        val tmdb = runCatching {
            SharedTmdbClient.resolveDetailBlocking(cleanTitle, year, "hi", isSeries, imdbId = imdbId)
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

        if (isSeries) {
            val episodeMap = extractSeriesEpisodes(bodyContainer, seasonNum)
            if (episodeMap.isNotEmpty()) {
                val episodes = episodeMap.entries.sortedBy { it.key }.map { (epNum, epLinks) ->
                    val dataJson = HDHub4uLinkData(
                        pageUrl = fullUrl,
                        links = epLinks.distinctBy { it.url }
                    ).toJson()
                    newEpisode(dataJson) {
                        this.name = "Episode $epNum"
                        this.season = seasonNum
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
            }
        }

        // Movie (or series page offering quality/pack links without episode split)
        val movieLinks = collectValidLinks(bodyContainer)
        val dataJson = HDHub4uLinkData(pageUrl = fullUrl, links = movieLinks).toJson()
        return newMovieLoadResponse(finalTitle, fullUrl, TvType.Movie, dataJson) {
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
        val parsed = runCatching { parseJson<HDHub4uLinkData>(data) }.getOrNull() ?: return false
        val pairs = parsed.links.map { it.url to it.label }
        return HubExtractors.resolveAll(pairs, parsed.pageUrl, name, callback)
    }

    private fun extractSeriesEpisodes(container: Element, defaultSeason: Int): Map<Int, MutableList<LinkEntry>> {
        val map = sortedMapOf<Int, MutableList<LinkEntry>>()
        var currentEp: Int? = null
        val packLinks = mutableListOf<LinkEntry>()

        // Walk blocks sequentially so links underneath an "EPiSODE N" header attach to episode N
        for (block in container.select("h2, h3, h4, p, div.download-links")) {
            // Skip nested blocks whose parent was already visited if they contain no direct markers
            if (block.tagName() == "div" && block.select("p").isNotEmpty()) continue

            val text = block.text().trim()
            val epHeader = Regex("""(?i)\bEPi?SODE[\s._:-]*0*(\d+)\b""").find(text)
            if (epHeader != null && block.select("a[href*='hdplay4u.tv/series/']").size <= 1) {
                currentEp = epHeader.groupValues[1].toIntOrNull()
            }

            for (a in block.select("a[href]")) {
                val href = a.attr("href").trim()
                val label = a.text().trim()
                if (!isSupportedLink(href)) continue

                val urlEp = Regex("""(?i)/ep-0*(\d+)\b""").find(href)?.groupValues?.get(1)?.toIntOrNull()
                val textEp = Regex("""(?i)\bEPi?SODE[\s._:-]*0*(\d+)\b""").find(label)?.groupValues?.get(1)?.toIntOrNull()
                val targetEp = urlEp ?: textEp ?: currentEp

                val entry = LinkEntry(url = href, label = label.ifBlank { "Episode ${targetEp ?: defaultSeason}" })
                if (targetEp != null) {
                    map.getOrPut(targetEp) { mutableListOf() }.add(entry)
                } else if (href.contains("/packs/", true) || label.contains("PACK", true) || label.contains("p ")) {
                    packLinks.add(entry)
                }
            }
        }

        // Attach pack links to ep 1 as fallback if there are packs and also keep individual episodes intact
        if (map.isEmpty() && packLinks.isNotEmpty()) {
            map[1] = packLinks
        }
        return map
    }

    private fun collectValidLinks(container: Element): List<LinkEntry> {
        val seen = HashSet<String>()
        val results = mutableListOf<LinkEntry>()
        for (a in container.select("a[href]")) {
            val href = a.attr("href").trim()
            val text = a.text().trim()
            if (!isSupportedLink(href) || !seen.add(href)) continue
            results.add(LinkEntry(url = href, label = text.ifBlank { "HDHub4u" }))
        }
        return results
    }

    private fun isSupportedLink(href: String): Boolean {
        if (!href.startsWith("http")) return false
        if (href.contains("hdhub4u", ignoreCase = true) || href.contains("4khdhub", ignoreCase = true)) return false
        return LINK_HOST_KEYWORDS.any { href.contains(it, ignoreCase = true) } || href.contains("?id=")
    }

    private fun parseCards(doc: Document, base: String): List<SearchResponse> {
        val seen = HashSet<String>()
        return doc.select("ul.recent-movies > li.thumb, li.thumb").mapNotNull { li ->
            val a = li.selectFirst("a[href]") ?: return@mapNotNull null
            val href = a.attr("href").trim()
            if (href.isBlank() || !seen.add(href)) return@mapNotNull null
            val fullUrl = fixRelativeUrl(href, base)

            val rawTitle = li.selectFirst("figcaption p, figcaption a, p")?.text()?.trim()
                ?.ifBlank { a.attr("title").trim() }
                ?.ifBlank { li.selectFirst("img")?.attr("alt")?.trim().orEmpty() }
                .orEmpty()
            if (rawTitle.isBlank()) return@mapNotNull null

            val rawPoster = li.selectFirst("img")?.let { img ->
                img.attr("data-src").ifBlank { img.attr("src") }.trim()
            }?.takeIf { it.isNotBlank() }?.let { fixRelativeUrl(it, base) }

            val clean = cleanDisplayTitle(rawTitle)
            val cardYear = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
            val isTv = isSeriesText(rawTitle, href)
            val type = if (isTv) TvType.TvSeries else TvType.Movie
            val finalPoster = OnDevicePosterServer.buildFastCardPoster(
                title = clean,
                year = cardYear,
                isTv = isTv,
                logoLang = "en",
                displayLang = SharedTmdbClient.detectReleaseLanguages(rawTitle),
                scrapedPosterUrl = rawPoster
            )
            newMovieSearchResponse(clean, fullUrl, type) {
                this.posterUrl = finalPoster
                this.year = cardYear
            }
        }
    }

    private fun isSeriesText(title: String, url: String): Boolean =
        Regex("""(?i)\b(Season\s*\d+|All\s+Episodes|Web[\s-]?Series)\b""").containsMatchIn("$title $url")

    private fun cleanDisplayTitle(raw: String): String =
        raw.replace(Regex("""\s*\|\s*(Full Movie|All Episodes|HDHub4u).*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+(WEB-DL|WEBRip|BluRay|DS4K|HQ-HDTC|HDTC|PreDVD|DVDRip|HDRip)\b.*$""", RegexOption.IGNORE_CASE), "")
            .trim()
            .ifBlank { raw.trim() }

    private fun fixRelativeUrl(raw: String, base: String): String {
        if (raw.startsWith("http")) return raw
        if (raw.startsWith("//")) return "https:$raw"
        return "$base/${raw.trimStart('/')}"
    }

    data class LinkEntry(
        val url: String = "",
        val label: String = ""
    )

    data class HDHub4uLinkData(
        val pageUrl: String = "",
        val links: List<LinkEntry> = emptyList()
    )
}
