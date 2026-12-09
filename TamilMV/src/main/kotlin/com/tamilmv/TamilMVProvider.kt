package com.tamilmv

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import com.maxx.debrid.DebridManager
import com.maxx.debrid.TorrentSource
import com.maxx.tmdb.OnDevicePosterServer
import com.maxx.tmdb.PosterRequestSpec
import com.maxx.tmdb.SharedTmdbClient
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder

class TamilMVProvider : MainAPI() {
    override var name = "1TamilMV"
    override var mainUrl = "https://www.1tamilmv.fr"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Torrent)
    override var lang = "ta"
    override val hasMainPage = true
    override val hasQuickSearch = true

    companion object {
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

        private val DEFAULT_HEADERS = mapOf(
            "User-Agent" to DEFAULT_USER_AGENT,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9"
        )
    }

    @Volatile
    private var currentDomain: String = mainUrl

    override val mainPage = mainPageOf(
        MainPageData(name = "Latest Releases (Week)", data = ""),
        MainPageData(name = "Tamil WEB-HD / BluRay", data = "forums/forum/11-web-hd-itunes-hd-bluray"),
        MainPageData(name = "Tamil Web Series & TV", data = "forums/forum/19-web-series-tv-shows"),
        MainPageData(name = "Tamil PreDVD / DVDScr", data = "forums/forum/10-predvd-dvdscr-cam-tc"),
        MainPageData(name = "Tamil HD-Rips", data = "forums/forum/12-hd-rips-dvd-rips-br-rips"),
        MainPageData(name = "Telugu WEB-HD / BluRay", data = "forums/forum/24-web-hd-itunes-hd-bluray"),
        MainPageData(name = "Telugu Web Series & TV", data = "forums/forum/33-web-series-tv-shows"),
        MainPageData(name = "Telugu PreDVD / DVDScr", data = "forums/forum/23-predvd-dvdscr-cam-tc"),
        MainPageData(name = "Hindi WEB-HD / BluRay", data = "forums/forum/58-web-hd-itunes-hd-bluray"),
        MainPageData(name = "Hindi Web Series & TV", data = "forums/forum/66-web-series-tv-shows"),
        MainPageData(name = "Hindi PreDVD / DVDScr", data = "forums/forum/57-predvd-dvdscr-cam-tc"),
        MainPageData(name = "Malayalam WEB-HD / BluRay", data = "forums/forum/36-web-hd-itunes-hd-bluray"),
        MainPageData(name = "Malayalam Web Series", data = "forums/forum/44-web-series-tv-shows"),
        MainPageData(name = "Kannada Releases", data = "forums/forum/69-web-hd-itunes-hd-bluray"),
        MainPageData(name = "English Movies", data = "forums/forum/49-web-hd-itunes-hd-bluray"),
        MainPageData(name = "English Web Series", data = "forums/forum/55-web-series-tv-shows")
    )

    private fun updateDomain(newUrl: String?) {
        if (!newUrl.isNullOrBlank()) {
            val trimmed = newUrl.trimEnd('/')
            val match = Regex("""^(https?://[^/]+)""").find(trimmed)
            if (match != null) {
                currentDomain = match.groupValues[1]
            }
        }
    }

    private fun fixUrl(url: String): String {
        return when {
            url.startsWith("//") -> "https:$url"
            url.startsWith("/") -> "$currentDomain$url"
            !url.startsWith("http") -> "$currentDomain/$url"
            else -> url
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val targetUrl = if (request.data.isBlank()) {
            if (page > 1) {
                return newHomePageResponse(
                    listOf(HomePageList(request.name, emptyList(), isHorizontalImages = false)),
                    hasNext = false
                )
            }
            "$currentDomain/"
        } else {
            val sectionPath = request.data.trim('/')
            if (page <= 1) {
                "$currentDomain/index.php?/$sectionPath/"
            } else {
                "$currentDomain/index.php?/$sectionPath/page/$page/"
            }
        }

        val res = try {
            app.get(targetUrl, headers = DEFAULT_HEADERS, timeout = 12)
        } catch (_: Exception) {
            null
        }

        if (res == null || res.code !in 200..299) {
            return newHomePageResponse(
                listOf(HomePageList(request.name, emptyList(), isHorizontalImages = false)),
                hasNext = false
            )
        }

        updateDomain(res.url)
        val doc = res.document

        val topicLinks = mutableListOf<Pair<String, String>>()
        val seenUrls = mutableSetOf<String>()

        if (request.data.isBlank()) {
            // Parse "Week Releases" widget on home page
            val weekWidgets = doc.select("li.ipsWidget:has(h3:contains(Week Releases)), .ipsWidget:has(h2:contains(Week Releases)), [data-blocktitle*='Week Releases']")
            for (widget in weekWidgets) {
                for (a in widget.select("a[href*=/forums/topic/]")) {
                    val title = a.text().trim()
                    val href = fixUrl(a.attr("href").substringBefore("&do=findComment"))
                    if (isValidTopicTitle(title) && seenUrls.add(href)) {
                        topicLinks.add(title to href)
                    }
                }
            }
            // Fallback if widget not matched
            if (topicLinks.isEmpty()) {
                for (a in doc.select("a[href*=/forums/topic/]")) {
                    val title = a.text().trim()
                    val href = fixUrl(a.attr("href").substringBefore("&do=findComment"))
                    if (isValidTopicTitle(title) && seenUrls.add(href)) {
                        topicLinks.add(title to href)
                    }
                }
            }
        } else {
            // Parse topic items in forum listing
            val dataItems = doc.select("li.ipsDataItem")
            for (item in dataItems) {
                val a = item.selectFirst("span.ipsType_break a, h4.ipsDataItem_title a, a[data-ipstooltip]") ?: continue
                val title = a.text().trim()
                val href = fixUrl(a.attr("href").substringBefore("&do=findComment"))
                if (isValidTopicTitle(title) && seenUrls.add(href)) {
                    topicLinks.add(title to href)
                }
            }
        }

        val homeItems = topicLinks.mapNotNull { (title, href) ->
            toSearchResponse(title, href, defaultCategory = request.name)
        }

        val hasNext = if (request.data.isBlank()) {
            false
        } else {
            doc.selectFirst("li.ipsPagination_next:not(.ipsPagination_inactive) a, a[rel=next]") != null
        }

        return newHomePageResponse(
            listOf(HomePageList(request.name, homeItems, isHorizontalImages = false)),
            hasNext = hasNext
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val searchUrl = "$currentDomain/index.php?/search/&q=$encoded&type=forums_topic"

        val res = try {
            app.get(searchUrl, headers = DEFAULT_HEADERS, timeout = 12)
        } catch (_: Exception) {
            return emptyList()
        }

        if (res.code !in 200..299) return emptyList()
        updateDomain(res.url)
        val doc = res.document

        val topicLinks = mutableListOf<Pair<String, String>>()
        val seenUrls = mutableSetOf<String>()

        val streamItems = doc.select("li.ipsStreamItem")
        for (item in streamItems) {
            val a = item.selectFirst("a[href*=/forums/topic/]") ?: continue
            val title = a.text().trim()
            val href = fixUrl(a.attr("href").substringBefore("&do=findComment"))
            if (isValidTopicTitle(title) && seenUrls.add(href)) {
                topicLinks.add(title to href)
            }
        }

        if (topicLinks.isEmpty()) {
            for (a in doc.select("a[href*=/forums/topic/]")) {
                val title = a.text().trim()
                val href = fixUrl(a.attr("href").substringBefore("&do=findComment"))
                if (isValidTopicTitle(title) && seenUrls.add(href)) {
                    topicLinks.add(title to href)
                }
            }
        }

        return topicLinks.mapNotNull { (title, href) ->
            toSearchResponse(title, href)
        }
    }

    private fun isValidTopicTitle(title: String): Boolean {
        if (title.length < 3) return false
        val lower = title.lowercase()
        return !lower.startsWith("languages") &&
                !lower.startsWith("rules") &&
                !lower.startsWith("security alert") &&
                !lower.startsWith("telegram") &&
                !lower.contains("members lounge")
    }

    private fun parseQuality(rawTitle: String): SearchQuality {
        val upper = rawTitle.uppercase()
        return when {
            upper.contains("4K") || upper.contains("2160P") || upper.contains("UHD") -> SearchQuality.FourK
            upper.contains("BLURAY") || upper.contains("BR-RIP") || upper.contains("BRRIP") -> SearchQuality.BlueRay
            upper.contains("HDR") -> SearchQuality.HDR
            upper.contains("1080P") || upper.contains("WEB-DL") || upper.contains("WEBDL") -> SearchQuality.HD
            upper.contains("720P") || upper.contains("HDRIP") -> SearchQuality.HD
            upper.contains("PREDVD") || upper.contains("DVDSCR") || upper.contains("HQ") -> SearchQuality.HQ
            upper.contains("CAM") || upper.contains("TC") -> SearchQuality.Cam
            upper.contains("DVD") -> SearchQuality.DVD
            upper.contains("480P") -> SearchQuality.SD
            else -> SearchQuality.HD
        }
    }

    private fun extractLanguages(rawTitle: String, defaultCategory: String? = null): String {
        val bracketMatch = Regex("""\[\s*([A-Za-z\s\+\,\/]+(?:Tam|Tel|Hin|Mal|Kan|Eng|Tamil|Telugu|Hindi|Malayalam|Kannada|English)[A-Za-z\s\+\,\/]*)\s*\]""", RegexOption.IGNORE_CASE).find(rawTitle)
        if (bracketMatch != null) {
            val group = bracketMatch.groupValues[1]
            val tokens = group.split(Regex("""[\+\,\/]""")).map { it.trim() }.filter { it.isNotBlank() }
            val found = mutableListOf<String>()
            for (token in tokens) {
                val lower = token.lowercase()
                when {
                    lower.contains("tam") -> if (!found.contains("Tamil")) found.add("Tamil")
                    lower.contains("tel") -> if (!found.contains("Telugu")) found.add("Telugu")
                    lower.contains("hin") -> if (!found.contains("Hindi")) found.add("Hindi")
                    lower.contains("mal") -> if (!found.contains("Malayalam")) found.add("Malayalam")
                    lower.contains("kan") -> if (!found.contains("Kannada")) found.add("Kannada")
                    lower.contains("eng") -> if (!found.contains("English")) found.add("English")
                }
            }
            if (found.isNotEmpty()) {
                return formatLanguageList(found)
            }
        }

        val found = mutableListOf<String>()
        val lower = rawTitle.lowercase()
        if (Regex("""\b(tam|tamil)\b""").containsMatchIn(lower)) found.add("Tamil")
        if (Regex("""\b(tel|telugu)\b""").containsMatchIn(lower)) found.add("Telugu")
        if (Regex("""\b(hin|hindi)\b""").containsMatchIn(lower)) found.add("Hindi")
        if (Regex("""\b(mal|malayalam)\b""").containsMatchIn(lower)) found.add("Malayalam")
        if (Regex("""\b(kan|kannada)\b""").containsMatchIn(lower)) found.add("Kannada")
        if (Regex("""\b(eng|english|hollywood)\b""").containsMatchIn(lower)) found.add("English")

        if (found.isNotEmpty()) {
            return formatLanguageList(found)
        }

        val catLower = (defaultCategory ?: "").lowercase()
        return when {
            catLower.contains("telugu") -> "Telugu"
            catLower.contains("hindi") -> "Hindi"
            catLower.contains("malayalam") -> "Malayalam"
            catLower.contains("kannada") -> "Kannada"
            catLower.contains("english") -> "English"
            else -> "Tamil"
        }
    }

    private fun formatLanguageList(langs: List<String>): String {
        if (langs.isEmpty()) return "Tamil"
        if (langs.size == 1) return langs[0]

        val fullJoined = langs.joinToString(" + ")
        if (fullJoined.length <= 25) return fullJoined

        val shortMap = mapOf(
            "Tamil" to "Tam",
            "Telugu" to "Tel",
            "Hindi" to "Hin",
            "Malayalam" to "Mal",
            "Kannada" to "Kan",
            "English" to "Eng"
        )
        val shortJoined = langs.map { shortMap[it] ?: it }.joinToString(" + ")
        return if (shortJoined.length <= 35) shortJoined else "Multi Audio"
    }

    private fun getPrimaryIsoLang(languages: String): String {
        val first = languages.split("+").firstOrNull()?.trim() ?: languages
        return SharedTmdbClient.toIso6391(first)
    }

    private fun parseTitleAndYear(rawTitle: String): Pair<String, Int?> {
        val pattern = Regex("""^(?:\[[^\]]+\]\s*)?(.*?)(?:\s*\((\d{4})\)|\s+(\d{4})\b)""")
        val match = pattern.find(rawTitle)
        val extractedName = match?.groupValues?.get(1)?.trim() ?: rawTitle
        val extractedYear = match?.groupValues?.get(2)?.toIntOrNull() ?: match?.groupValues?.get(3)?.toIntOrNull()

        var clean = extractedName
            .replace(Regex("""(?i)\b(?:Tamil|Telugu|Hindi|Malayalam|Kannada|English|Eng)\b.*"""), "")
            .replace(Regex("""(?i)\b(?:TRUE|WEB-DL|WEBDL|HDRip|PreDVD|DVDScr|CAM|TC|BluRay|HDTV)\b.*"""), "")
            .trimEnd('-', ':', ' ', '|', '[', '(')

        clean = if (clean.isBlank()) {
            SharedTmdbClient.cleanTitle(rawTitle)
        } else {
            SharedTmdbClient.cleanTitle(clean)
        }

        return clean to extractedYear
    }

    private fun isTvSeries(rawTitle: String, url: String): Boolean {
        val lower = "$rawTitle $url".lowercase()
        return lower.contains(Regex("""\b(s\d+|ep\s*\(?[\d\-]+\)?|season|episode|web-series|tv-shows)\b"""))
    }

    private fun toSearchResponse(
        rawTitle: String,
        href: String,
        defaultCategory: String? = null
    ): SearchResponse? {
        val (cleanTitle, year) = parseTitleAndYear(rawTitle)
        if (cleanTitle.isBlank()) return null

        val languages = extractLanguages(rawTitle, defaultCategory)
        val isoLang = getPrimaryIsoLang(languages)
        val isTv = isTvSeries(rawTitle, href)
        val quality = parseQuality(rawTitle)

        // Instant zero-blocking poster URL; OnDevicePosterServer resolves TMDB + composites lazily per visible card
        val finalPoster = OnDevicePosterServer.buildFastCardPoster(
            title = cleanTitle,
            year = year,
            isTv = isTv,
            logoLang = isoLang,
            displayLang = languages
        )

        return if (isTv) {
            newTvSeriesSearchResponse(cleanTitle, href, TvType.TvSeries) {
                this.posterUrl = finalPoster
                this.year = year
                this.quality = quality
            }
        } else {
            newMovieSearchResponse(cleanTitle, href, TvType.Movie) {
                this.posterUrl = finalPoster
                this.year = year
                this.quality = quality
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val res = app.get(url, headers = DEFAULT_HEADERS, timeout = 12)
        updateDomain(res.url)
        val doc = res.document

        val pageTitle = doc.selectFirst("h1.ipsType_pageTitle, h1")?.text()?.trim() ?: doc.title()
        val (cleanTitle, parsedYear) = parseTitleAndYear(pageTitle)

        val languages = extractLanguages(pageTitle)
        val isoLang = getPrimaryIsoLang(languages)
        val isTv = isTvSeries(pageTitle, url)

        val commentWrap = doc.selectFirst("div[data-role=commentContent], div.cPost_contentWrap")

        // Extract scraped poster image from first post
        val scrapedPoster = extractPosterFromPost(commentWrap)

        // Query shared TMDB cache/client once for rich detail page metadata
        val tmdb = try {
            SharedTmdbClient.resolveDetailBlocking(cleanTitle, parsedYear, isoLang, isTv)
        } catch (_: Exception) {
            null
        }

        val baseTitle = tmdb?.resolvedTitle()?.ifBlank { null } ?: cleanTitle
        val finalTitle = if (baseTitle.contains(languages, ignoreCase = true)) {
            baseTitle
        } else {
            "$baseTitle ($languages)"
        }

        val tmdbPoster = tmdb?.directPosterUrl("w500")
        val finalPoster = OnDevicePosterServer.buildPosterUrl(
            PosterRequestSpec(
                tmdbId = tmdb?.id,
                isTv = isTv,
                queryTitle = if (tmdb == null) cleanTitle else null,
                year = tmdb?.resolvedYear() ?: parsedYear,
                logoLang = isoLang,
                displayLang = languages,
                fallbackPosterUrl = tmdbPoster ?: scrapedPoster,
                posterPath = tmdb?.posterPath,
                genre = tmdb?.genres?.firstOrNull()?.name,
                rating = tmdb?.voteAverage
            )
        ) ?: tmdbPoster ?: scrapedPoster
        val finalBackdrop = tmdb?.backdropUrl() ?: scrapedPoster
        val finalLogo = tmdb?.logoUrl(isoLang)
        val basePlot = tmdb?.overview?.ifBlank { null }
        val finalYear = tmdb?.resolvedYear() ?: parsedYear

        val finalPlot = buildString {
            append("Language: $languages • Year: ${finalYear ?: "N/A"}")
            if (!basePlot.isNullOrBlank()) {
                append("\n\n")
                append(basePlot)
            }
        }

        val finalTags = tmdb?.genres?.mapNotNull { it.name }?.ifEmpty { null }
        val finalActors = tmdb?.let { SharedTmdbClient.toActors(it) }?.ifEmpty { null }
        val finalTrailers = tmdb?.let {
            SharedTmdbClient.toTrailerUrls(it).map { u ->
                TrailerData(extractorUrl = u, referer = "https://www.youtube.com/", raw = false)
            }.toMutableList()
        } ?: mutableListOf()
        val finalRecs = tmdb?.let { detail ->
            SharedTmdbClient.toRecommendations(detail, this, isTv) { r ->
                "$currentDomain/index.php?/search/&q=${URLEncoder.encode(r.resolvedTitle(), "UTF-8")}&type=forums_topic"
            }
        } ?: emptyList()

        val syncMap = mutableMapOf<String, String>()
        if (tmdb?.id != null) {
            syncMap["tmdb"] = tmdb.id.toString()
            val imdb = tmdb.resolvedImdbId()
            if (!imdb.isNullOrBlank()) {
                syncMap["imdb"] = imdb
            }
        }

        if (isTv) {
            val episodes = parseEpisodes(pageTitle, url, finalPoster, commentWrap)
            return newTvSeriesLoadResponse(finalTitle, url, TvType.TvSeries, episodes) {
                this.posterUrl = finalPoster
                this.backgroundPosterUrl = finalBackdrop
                this.logoUrl = finalLogo
                this.plot = finalPlot
                this.year = finalYear
                this.tags = finalTags
                this.actors = finalActors
                this.trailers = finalTrailers
                this.recommendations = finalRecs
                this.syncData = syncMap
                if (tmdb?.voteAverage != null && tmdb.voteAverage > 0.0) {
                    this.score = Score.from10(tmdb.voteAverage)
                }
            }
        } else {
            return newMovieLoadResponse(finalTitle, url, TvType.Movie, url) {
                this.posterUrl = finalPoster
                this.backgroundPosterUrl = finalBackdrop
                this.logoUrl = finalLogo
                this.plot = finalPlot
                this.year = finalYear
                this.tags = finalTags
                this.actors = finalActors
                this.trailers = finalTrailers
                this.recommendations = finalRecs
                this.syncData = syncMap
                val rt = tmdb?.resolvedRuntime()
                if (rt != null && rt > 0) {
                    this.duration = rt
                }
                if (tmdb?.voteAverage != null && tmdb.voteAverage > 0.0) {
                    this.score = Score.from10(tmdb.voteAverage)
                }
            }
        }
    }

    private fun parseEpisodes(pageTitle: String, topicUrl: String, poster: String?, commentWrap: Element?): List<Episode> {
        val seasonMatch = Regex("""(?i)\bS(\d{1,2})\b""").find(pageTitle)
        val seasonNum = seasonMatch?.groupValues?.get(1)?.toIntOrNull() ?: 1

        val allMagnets = commentWrap?.select("a[href^=magnet:]") ?: emptyList()
        val allTorrents = commentWrap?.select("a[href*=attachment.php], a[href*=.torrent]") ?: emptyList()

        // 1. Check for individual episode numbers across all magnets and torrents
        val individualEps = mutableSetOf<Int>()
        for (a in allMagnets) {
            val rawHref = a.attr("href").replace("&amp;", "&")
            val dn = extractQueryParam(rawHref, "dn") ?: ""
            if (!dn.contains(Regex("""(?i)\bEP\s*\(?\d+\s*[-–]\s*\d+\)?"""))) {
                val m = Regex("""(?i)(?:^|[\s\.\-_\[\(]|S\d+)(?:EP|E)\s*0*(\d+)\b""").find(dn)
                if (m != null) {
                    m.groupValues[1].toIntOrNull()?.let { individualEps.add(it) }
                }
            }
        }
        for (a in allTorrents) {
            val text = a.text().trim()
            if (!text.contains(Regex("""(?i)\bEP\s*\(?\d+\s*[-–]\s*\d+\)?"""))) {
                val m = Regex("""(?i)(?:^|[\s\.\-_\[\(]|S\d+)(?:EP|E)\s*0*(\d+)\b""").find(text)
                if (m != null) {
                    m.groupValues[1].toIntOrNull()?.let { individualEps.add(it) }
                }
            }
        }

        if (individualEps.size > 1) {
            return individualEps.sorted().map { epNum ->
                newEpisode("$topicUrl#ep=$epNum&season=$seasonNum&startEp=$epNum&endEp=$epNum") {
                    this.name = "Episode $epNum"
                    this.season = seasonNum
                    this.episode = epNum
                    this.posterUrl = poster
                }
            }
        }

        // 2. Discover all ranges across magnets, torrents, and title
        val discoveredRanges = mutableListOf<Pair<Int, Int>>()
        for (a in allMagnets) {
            val rawHref = a.attr("href").replace("&amp;", "&")
            val dn = extractQueryParam(rawHref, "dn") ?: ""
            val m = Regex("""(?i)\bEP\s*\(?0*(\d+)\s*[-–]\s*0*(\d+)\)?""").find(dn)
            if (m != null) {
                val s = m.groupValues[1].toIntOrNull()
                val e = m.groupValues[2].toIntOrNull()
                if (s != null && e != null && e >= s) {
                    discoveredRanges.add(s to e)
                }
            }
        }
        for (a in allTorrents) {
            val text = a.text().trim()
            val m = Regex("""(?i)\bEP\s*\(?0*(\d+)\s*[-–]\s*0*(\d+)\)?""").find(text)
            if (m != null) {
                val s = m.groupValues[1].toIntOrNull()
                val e = m.groupValues[2].toIntOrNull()
                if (s != null && e != null && e >= s) {
                    discoveredRanges.add(s to e)
                }
            }
        }
        val titleRangeMatch = Regex("""(?i)\bEP\s*\(?0*(\d+)\s*[-–]\s*0*(\d+)\)?""").find(pageTitle)
        if (titleRangeMatch != null) {
            val s = titleRangeMatch.groupValues[1].toIntOrNull()
            val e = titleRangeMatch.groupValues[2].toIntOrNull()
            if (s != null && e != null && e >= s) {
                discoveredRanges.add(s to e)
            }
        }

        if (discoveredRanges.isNotEmpty()) {
            val minEp = discoveredRanges.minOf { it.first }
            val maxEp = discoveredRanges.maxOf { it.second }
            if (maxEp >= minEp && (maxEp - minEp) < 150) {
                return (minEp..maxEp).map { epNum ->
                    // Find the matching batch startEp for this episode
                    val matchingRange = discoveredRanges.filter { it.first <= epNum && epNum <= it.second }
                        .minByOrNull { it.second - it.first }
                    val batchStart = matchingRange?.first ?: minEp
                    val batchEnd = matchingRange?.second ?: maxEp

                    newEpisode("$topicUrl#ep=$epNum&season=$seasonNum&startEp=$batchStart&endEp=$batchEnd") {
                        this.name = "Episode $epNum"
                        this.season = seasonNum
                        this.episode = epNum
                        this.posterUrl = poster
                    }
                }
            }
        }

        // 3. Check for single episode like EP05 or EP 38
        val singleMatch = Regex("""(?i)\bEP\s*0*(\d+)\b""").find(pageTitle)
        if (singleMatch != null) {
            val epNum = singleMatch.groupValues[1].toIntOrNull() ?: 1
            return listOf(
                newEpisode("$topicUrl#ep=$epNum&season=$seasonNum&startEp=$epNum&endEp=$epNum") {
                    this.name = "Episode $epNum"
                    this.season = seasonNum
                    this.episode = epNum
                    this.posterUrl = poster
                }
            )
        }

        // 4. Default single episode for the whole batch
        return listOf(
            newEpisode("$topicUrl#ep=1&season=$seasonNum&startEp=1&endEp=1") {
                this.name = "Full Season / Release"
                this.season = seasonNum
                this.episode = 1
                this.posterUrl = poster
            }
        )
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val topicUrl = data.substringBefore("#")
        val fragment = data.substringAfter("#", "")
        val params = fragment.split("&").mapNotNull {
            val p = it.split("=", limit = 2)
            if (p.size == 2) p[0] to p[1] else null
        }.toMap()

        val targetEp = params["ep"]?.toIntOrNull()
        val startEp = params["startEp"]?.toIntOrNull() ?: 1
        val endEp = params["endEp"]?.toIntOrNull() ?: startEp

        val res = try {
            app.get(topicUrl, headers = DEFAULT_HEADERS, timeout = 12)
        } catch (_: Exception) {
            return false
        }

        if (res.code !in 200..299) return false
        val doc = res.document
        val commentWrap = doc.selectFirst("div[data-role=commentContent], div.cPost_contentWrap") ?: doc

        var foundLinks = false
        val seenUrls = mutableSetOf<String>()

        val epPattern = if (targetEp != null) {
            Regex("""(?i)(?:^|[\s\.\-_\[\(]|S\d+)(?:EP|E)\s*0*${targetEp}(?:[\s\.\-_\]\)]|$)""")
        } else null
        val allATags = commentWrap.select("a")

        // 1. Process and resolve all DIRECT LINKS first
        val directElements = allATags.filter { a ->
            val href = a.attr("href").trim()
            val text = a.text().trim().uppercase()
            (text.contains("DIRECT") || href.contains("cyberloom")) &&
                    !href.startsWith("magnet:") &&
                    !href.contains("attachment.php") &&
                    !href.endsWith(".torrent")
        }

        val directCandidates = directElements.mapNotNull { d ->
            val rawHref = d.attr("href").trim()
            if (rawHref.isBlank()) return@mapNotNull null
            val directUrl = fixUrl(rawHref)

            val dIdx = allATags.indexOf(d)
            var nameCandidate = ""
            for (i in (dIdx - 1) downTo 0) {
                val prev = allATags[i]
                val prevHref = prev.attr("href").trim()
                val prevText = prev.text().trim()
                if (prevHref.contains("attachment.php") || prevHref.endsWith(".torrent")) {
                    nameCandidate = prevText.ifBlank { prevHref.substringAfterLast("/") }
                    break
                } else if (prevHref.startsWith("magnet:")) {
                    val dn = extractQueryParam(prevHref, "dn")
                    if (!dn.isNullOrBlank()) {
                        nameCandidate = try {
                            URLDecoder.decode(dn, "UTF-8")
                        } catch (_: Exception) {
                            dn
                        }
                        break
                    }
                }
            }

            if (targetEp != null && nameCandidate.isNotBlank()) {
                val rangeMatch = Regex("""(?i)\bEP\s*\(?0*(\d+)\s*[-–]\s*0*(\d+)\)?""").find(nameCandidate)
                if (rangeMatch != null) {
                    val s = rangeMatch.groupValues[1].toIntOrNull() ?: 1
                    val e = rangeMatch.groupValues[2].toIntOrNull() ?: s
                    if (targetEp !in s..e) {
                        return@mapNotNull null
                    }
                } else if (epPattern != null && !epPattern.containsMatchIn(nameCandidate)) {
                    return@mapNotNull null
                }
            }

            directUrl to nameCandidate
        }

        val directResults = mutableListOf<ExtractorLink>()
        if (directCandidates.isNotEmpty()) {
            directCandidates.amap { (directUrl, nameCandidate) ->
                if (!seenUrls.add(directUrl)) return@amap

                val resolvedUrl = resolveDirectLink(directUrl)
                if (!resolvedUrl.isNullOrBlank()) {
                    val (linkName, quality) = formatLinkLabel(nameCandidate, null, prefix = "Direct")
                    val displayName = linkName
                    val directLink = newExtractorLink(
                        source = name,
                        name = displayName,
                        url = resolvedUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = "https://www.messycloud.ink/"
                        this.headers = mapOf(
                            "User-Agent" to DEFAULT_USER_AGENT,
                            "Referer" to "https://www.messycloud.ink/",
                            "Accept" to "*/*"
                        )
                        this.quality = quality
                    }
                    synchronized(directResults) {
                        directResults.add(directLink)
                    }
                } else {
                    if (loadExtractor(directUrl, topicUrl, subtitleCallback, callback)) {
                        foundLinks = true
                    }
                }
            }
        }

        // Sort direct links descending by quality (4K -> 1080p -> 720p -> 480p)
        directResults.sortedByDescending { it.quality }.forEach { link ->
            callback(link)
            foundLinks = true
        }

        // 2. Process all TORRENT / MAGNET links second
        val allMagnets = commentWrap.select("a[href^=magnet:]").mapNotNull { a ->
            val raw = a.attr("href").replace("&amp;", "&").trim()
            if (raw.isBlank()) null else {
                var dn = extractQueryParam(raw, "dn") ?: ""
                if (dn.isBlank()) {
                    val aIdx = allATags.indexOf(a)
                    if (aIdx > 0) {
                        for (i in (aIdx - 1) downTo 0) {
                            val prev = allATags[i]
                            val prevHref = prev.attr("href").trim()
                            if (prevHref.contains("attachment.php") || prevHref.endsWith(".torrent")) {
                                dn = prev.text().trim()
                                break
                            }
                        }
                    }
                }
                Triple(a, raw, dn)
            }
        }

        val torrentLinks = commentWrap.select("a[href*=attachment.php], a[href*=.torrent]")

        val magnetsToProcess = if (targetEp != null) {
            val individual = allMagnets.filter { (_, _, dn) ->
                !dn.contains(Regex("""(?i)\bEP\s*\(?\d+\s*[-–]\s*\d+\)?""")) && (epPattern?.containsMatchIn(dn) == true)
            }
            if (individual.isNotEmpty()) {
                individual
            } else {
                val batchMatching = allMagnets.filter { (_, _, dn) ->
                    val rangeMatch = Regex("""(?i)\bEP\s*\(?0*(\d+)\s*[-–]\s*0*(\d+)\)?""").find(dn)
                    if (rangeMatch != null) {
                        val s = rangeMatch.groupValues[1].toIntOrNull() ?: 1
                        val e = rangeMatch.groupValues[2].toIntOrNull() ?: s
                        targetEp in s..e
                    } else false
                }
                if (batchMatching.isNotEmpty()) {
                    batchMatching
                } else {
                    val anyHasRange = allMagnets.any { (_, _, dn) ->
                        Regex("""(?i)\bEP\s*\(?0*(\d+)\s*[-–]\s*0*(\d+)\)?""").containsMatchIn(dn)
                    }
                    if (anyHasRange) emptyList() else allMagnets
                }
            }
        } else {
            allMagnets
        }

        val torrentSources = mutableListOf<TorrentSource>()
        val torrentFilesCache = java.util.concurrent.ConcurrentHashMap<String, List<String>>()

        // Pre-fetch unique .torrent files concurrently for episode indexing when needed
        if (targetEp != null) {
            val urlsToFetch = LinkedHashSet<String>()
            for ((aTag, _, _) in magnetsToProcess) {
                val aIdx = allATags.indexOf(aTag)
                if (aIdx > 0) {
                    for (i in (aIdx - 1) downTo 0) {
                        val prevHref = allATags[i].attr("href").trim()
                        if (prevHref.contains("attachment.php") || prevHref.endsWith(".torrent")) {
                            urlsToFetch.add(fixUrl(prevHref))
                            break
                        }
                    }
                }
            }
            if (magnetsToProcess.isEmpty()) {
                for (a in torrentLinks) {
                    val h = a.attr("href").trim()
                    if (h.isNotBlank()) urlsToFetch.add(fixUrl(h))
                }
            }
            urlsToFetch.toList().amap { attUrl ->
                val files = try {
                    val headers = DEFAULT_HEADERS.toMutableMap().apply { this["Referer"] = topicUrl }
                    val attRes = app.get(attUrl, headers = headers, timeout = 8)
                    if (attRes.code in 200..299) {
                        val bytes = attRes.body.bytes()
                        if (bytes.isNotEmpty()) parseTorrentFiles(bytes) else emptyList()
                    } else emptyList()
                } catch (_: Exception) {
                    emptyList()
                }
                torrentFilesCache[attUrl] = files
            }
        }

        // If magnets exist, ONLY collect magnets cleanly (avoids duplicate sources and unauthenticated .torrent attachment errors)
        if (magnetsToProcess.isNotEmpty()) {
            for ((aTag, magnetUrl, dn) in magnetsToProcess) {
                if (!seenUrls.add(magnetUrl)) continue

                // Find corresponding .torrent attachment in DOM for authoritative file indexing
                val aIdx = allATags.indexOf(aTag)
                var matchingAttachmentUrl: String? = null
                if (aIdx > 0) {
                    for (i in (aIdx - 1) downTo 0) {
                        val prev = allATags[i]
                        val prevHref = prev.attr("href").trim()
                        if (prevHref.contains("attachment.php") || prevHref.endsWith(".torrent")) {
                            matchingAttachmentUrl = fixUrl(prevHref)
                            break
                        }
                    }
                }

                val fileIndex = resolveEpisodeFileIndex(
                    attachmentUrl = matchingAttachmentUrl,
                    topicUrl = topicUrl,
                    dn = dn,
                    targetEp = targetEp,
                    fallbackStartEp = startEp,
                    fallbackEndEp = endEp,
                    torrentFilesCache = torrentFilesCache
                )

                val finalMagnetUrl = if (fileIndex != null && fileIndex >= 0) {
                    if (magnetUrl.contains("index=")) {
                        magnetUrl.replace(Regex("""index=\d+"""), "index=$fileIndex")
                    } else if (magnetUrl.contains("?")) {
                        "$magnetUrl&index=$fileIndex"
                    } else {
                        "$magnetUrl?index=$fileIndex"
                    }
                } else {
                    magnetUrl
                }

                val (linkName, quality) = parseMagnetMetadata(magnetUrl)
                torrentSources.add(
                    TorrentSource(
                        magnetUrl = finalMagnetUrl,
                        torrentUrl = matchingAttachmentUrl,
                        title = linkName,
                        quality = quality,
                        referer = topicUrl,
                        torrentHeaders = DEFAULT_HEADERS,
                        targetEpisode = targetEp
                    )
                )
            }
        } else {
            // Fallback: If NO magnets are found on the page, process matching .torrent file attachments
            val torrentsToProcess = if (targetEp != null) {
                val individual = torrentLinks.filter { a ->
                    val text = a.text().trim()
                    !text.contains(Regex("""(?i)\bEP\s*\(?\d+\s*[-–]\s*\d+\)?""")) && (epPattern?.containsMatchIn(text) == true)
                }
                if (individual.isNotEmpty()) {
                    individual
                } else {
                    val batchMatching = torrentLinks.filter { a ->
                        val text = a.text().trim()
                        val rangeMatch = Regex("""(?i)\bEP\s*\(?0*(\d+)\s*[-–]\s*0*(\d+)\)?""").find(text)
                        if (rangeMatch != null) {
                            val s = rangeMatch.groupValues[1].toIntOrNull() ?: 1
                            val e = rangeMatch.groupValues[2].toIntOrNull() ?: s
                            targetEp in s..e
                        } else false
                    }
                    if (batchMatching.isNotEmpty()) {
                        batchMatching
                    } else {
                        val anyHasRange = torrentLinks.any { a ->
                            Regex("""(?i)\bEP\s*\(?0*(\d+)\s*[-–]\s*0*(\d+)\)?""").containsMatchIn(a.text())
                        }
                        if (anyHasRange) emptyList() else torrentLinks
                    }
                }
            } else {
                torrentLinks
            }

            for (a in torrentsToProcess) {
                val rawHref = a.attr("href").trim()
                if (rawHref.isBlank()) continue
                val torrentUrl = fixUrl(rawHref)
                if (!seenUrls.add(torrentUrl)) continue

                val torrentText = a.text().trim()
                val fileIndex = resolveEpisodeFileIndex(
                    attachmentUrl = torrentUrl,
                    topicUrl = topicUrl,
                    dn = torrentText,
                    targetEp = targetEp,
                    fallbackStartEp = startEp,
                    fallbackEndEp = endEp,
                    torrentFilesCache = torrentFilesCache
                )

                val finalTorrentUrl = if (fileIndex != null && fileIndex >= 0) {
                    if (torrentUrl.contains("index=")) {
                        torrentUrl.replace(Regex("""index=\d+"""), "index=$fileIndex")
                    } else if (torrentUrl.contains("?")) {
                        "$torrentUrl&index=$fileIndex"
                    } else {
                        "$torrentUrl?index=$fileIndex"
                    }
                } else {
                    torrentUrl
                }

                val (linkName, quality) = parseTorrentMetadata(torrentText, torrentUrl)
                torrentSources.add(
                    TorrentSource(
                        magnetUrl = null,
                        torrentUrl = finalTorrentUrl,
                        title = linkName,
                        quality = quality,
                        referer = topicUrl,
                        torrentHeaders = DEFAULT_HEADERS,
                        targetEpisode = targetEp
                    )
                )
            }
        }

        // Resolve TorBox / Seedr direct playback links (when configured) and emit raw torrent links
        if (DebridManager.emitTorrentAndDebridLinks(name, torrentSources, topicUrl, callback)) {
            foundLinks = true
        }

        // 3. Process any other stream/online embed links (e.g., doodstream, streamtape, mixdrop)
        val onlineLinks = commentWrap.select("a[href]").filter { a ->
            val href = a.attr("href").trim()
            val text = a.text().trim().uppercase()
            (text.contains("STREAM") || text.contains("ONLINE") || text.contains("WATCH") || href.contains("/d/")) &&
                    !href.startsWith("magnet:") &&
                    !href.contains("attachment.php") &&
                    !href.endsWith(".torrent") &&
                    !href.contains("cyberloom") &&
                    !seenUrls.contains(href)
        }
        onlineLinks.amap { a ->
            val href = fixUrl(a.attr("href").trim())
            if (seenUrls.add(href)) {
                if (loadExtractor(href, topicUrl, subtitleCallback, callback)) {
                    foundLinks = true
                }
            }
        }

        return foundLinks
    }

    private fun extractPosterFromPost(commentWrap: Element?): String? {
        if (commentWrap == null) return null
        return commentWrap.select("img").mapNotNull { img ->
            val src = img.attr("src").ifBlank { img.attr("data-src") }
            if (src.isBlank()) null else fixUrl(src)
        }.firstOrNull { src ->
            !src.contains("torrborder", ignoreCase = true) &&
                    !src.contains("utorrent", ignoreCase = true) &&
                    !src.contains("avatar", ignoreCase = true) &&
                    !src.contains("giphy", ignoreCase = true) &&
                    !src.contains("vlcsnap", ignoreCase = true) &&
                    !src.endsWith(".gif", ignoreCase = true)
        }
    }

    private suspend fun resolveDirectLink(directUrl: String): String? {
        return try {
            val r1 = app.get(directUrl, headers = DEFAULT_HEADERS)
            val stackmintHtml = if (r1.text.contains("id=\"cta\"") || r1.text.contains("out?t=")) {
                r1.text
            } else {
                val loc = r1.headers["Location"]
                if (!loc.isNullOrBlank()) {
                    app.get(fixUrl(loc), headers = DEFAULT_HEADERS).text
                } else {
                    r1.text
                }
            }
            val stackmintUrl = r1.url

            val ctaUrl = r1.document.selectFirst("#cta, a.btn[href*=out?t=]")?.attr("href")
                ?: Regex("""(?i)href=["'](https?://[^"']+/out\?t=[^"']+)["']""").find(stackmintHtml)?.groupValues?.get(1)
                ?: return null

            val headersWithRef = DEFAULT_HEADERS.toMutableMap().apply {
                this["Referer"] = stackmintUrl
            }
            val r2 = app.get(ctaUrl, headers = headersWithRef)
            val messyHtml = if (r2.text.contains("download-btn") || r2.text.contains("/files/")) {
                r2.text
            } else {
                val loc2 = r2.headers["Location"]
                if (!loc2.isNullOrBlank()) {
                    app.get(fixUrl(loc2), headers = DEFAULT_HEADERS).text
                } else {
                    r2.text
                }
            }

            val doc2 = Jsoup.parse(messyHtml)
            val dlBtn = doc2.selectFirst("a.download-btn, a[href*='/files/'], a[href*='cdn.']")?.attr("href")
            if (!dlBtn.isNullOrBlank()) return fixUrl(dlBtn)

            val regexMatch = Regex("""(?i)https?://[^\s"'<>]+\.(?:mkv|mp4)[^\s"'<>]*""").find(messyHtml)
            regexMatch?.value?.let { fixUrl(it) }
        } catch (e: Throwable) {
            e.printStackTrace()
            null
        }
    }

    private fun parseMagnetMetadata(magnetUrl: String): Pair<String, Int> {
        val dn = extractQueryParam(magnetUrl, "dn") ?: ""
        val xl = extractQueryParam(magnetUrl, "xl")?.toLongOrNull()

        val decodedDn = try {
            URLDecoder.decode(dn, "UTF-8")
        } catch (_: Exception) {
            dn
        }

        return formatLinkLabel(decodedDn, xl, prefix = "Torrent")
    }

    private fun parseTorrentMetadata(torrentText: String, torrentUrl: String): Pair<String, Int> {
        val nameCandidate = torrentText.ifBlank { torrentUrl.substringAfterLast("/") }
        return formatLinkLabel(nameCandidate, null, prefix = "Torrent")
    }

    private fun formatLinkLabel(rawName: String, sizeBytes: Long?, prefix: String? = null): Pair<String, Int> {
        val nameUpper = rawName.uppercase()

        val (qualityLabel, quality) = when {
            nameUpper.contains("2160P") || nameUpper.contains("4K") || nameUpper.contains("UHD") -> "4K" to Qualities.P2160.value
            nameUpper.contains("1080P") -> "1080p" to Qualities.P1080.value
            nameUpper.contains("720P") -> "720p" to Qualities.P720.value
            nameUpper.contains("480P") -> "480p" to Qualities.P480.value
            else -> "HD" to Qualities.Unknown.value
        }

        val codecs = mutableListOf<String>()
        if (nameUpper.contains("HEVC")) codecs.add("HEVC")
        else if (nameUpper.contains("X265")) codecs.add("x265")
        else if (nameUpper.contains("AVC")) codecs.add("AVC")
        else if (nameUpper.contains("X264")) codecs.add("x264")

        if (nameUpper.contains("DD+5.1") || nameUpper.contains("DD+ 5.1") || nameUpper.contains("DDP5.1")) codecs.add("DD+ 5.1")
        else if (nameUpper.contains("DD5.1") || nameUpper.contains("DD 5.1")) codecs.add("DD 5.1")
        else if (nameUpper.contains("AAC")) codecs.add("AAC")

        val sizeStr = if (sizeBytes != null && sizeBytes > 0) {
            val mb = sizeBytes / (1024.0 * 1024.0)
            if (mb >= 1024.0) {
                String.format("%.1f GB", mb / 1024.0)
            } else {
                String.format("%.0f MB", mb)
            }
        } else {
            val sizeMatch = Regex("""(?i)\b(\d+(?:\.\d+)?)\s*(GB|MB)\b""").find(rawName)
            if (sizeMatch != null) {
                "${sizeMatch.groupValues[1]} ${sizeMatch.groupValues[2].uppercase()}"
            } else null
        }

        val labelParts = mutableListOf<String>()
        labelParts.add(qualityLabel)
        labelParts.addAll(codecs)
        sizeStr?.let { labelParts.add(it) }

        val prefixStr = if (!prefix.isNullOrBlank()) "[$prefix] " else ""
        val finalLabel = "$prefixStr" + labelParts.joinToString(" • ")
        return finalLabel to quality
    }

    private fun extractQueryParam(url: String, key: String): String? {
        val query = url.replace("&amp;", "&").substringAfter("?", "")
        if (query.isBlank()) return null
        for (pair in query.split("&")) {
            val parts = pair.split("=", limit = 2)
            if (parts.size == 2 && parts[0].equals(key, ignoreCase = true)) {
                return try {
                    URLDecoder.decode(parts[1], "UTF-8")
                } catch (_: Exception) {
                    parts[1]
                }
            }
        }
        return null
    }

    private suspend fun resolveEpisodeFileIndex(
        attachmentUrl: String?,
        topicUrl: String,
        dn: String,
        targetEp: Int?,
        fallbackStartEp: Int,
        fallbackEndEp: Int,
        torrentFilesCache: MutableMap<String, List<String>>
    ): Int? {
        if (targetEp == null) return null

        // 1. Try to download and parse the .torrent file to find the authoritative file index
        if (!attachmentUrl.isNullOrBlank()) {
            val files = torrentFilesCache.getOrPut(attachmentUrl) {
                try {
                    val headers = DEFAULT_HEADERS.toMutableMap().apply {
                        this["Referer"] = topicUrl
                    }
                    val res = app.get(attachmentUrl, headers = headers)
                    if (res.code in 200..299 && res.body.bytes().isNotEmpty()) {
                        parseTorrentFiles(res.body.bytes())
                    } else emptyList()
                } catch (_: Exception) {
                    emptyList()
                }
            }

            if (files.isNotEmpty()) {
                val epPattern1 = Regex("""(?i)(?:^|[\s\.\-_\[\(]|S\d+)(?:EP|E)\s*0*${targetEp}(?:[\s\.\-_\]\)]|$)""")
                val epPattern2 = Regex("""(?i)\b(?:Episode|Ep)\s*0*${targetEp}\b""")
                val matchedIndex = files.indexOfFirst {
                    !it.contains("sample", ignoreCase = true) && !it.contains(".pad/", ignoreCase = true) &&
                            (epPattern1.containsMatchIn(it) || epPattern2.containsMatchIn(it))
                }.let {
                    if (it != -1) it else files.indexOfFirst { f ->
                        !f.contains(".pad/", ignoreCase = true) && (epPattern1.containsMatchIn(f) || epPattern2.containsMatchIn(f))
                    }
                }
                if (matchedIndex != -1) {
                    return matchedIndex
                }
            }
        }

        // 2. Fallback: calculate 0-based index from batch range
        val rangeMatch = Regex("""(?i)\bEP\s*\(?0*(\d+)\s*[-–]\s*0*(\d+)\)?""").find(dn)
        val batchStart = rangeMatch?.groupValues?.get(1)?.toIntOrNull() ?: fallbackStartEp
        val batchEnd = rangeMatch?.groupValues?.get(2)?.toIntOrNull() ?: fallbackEndEp

        return if (targetEp in batchStart..batchEnd) {
            maxOf(0, targetEp - batchStart)
        } else {
            0
        }
    }

    private fun parseTorrentFiles(bytes: ByteArray): List<String> {
        val needle = "4:infod".toByteArray(Charsets.US_ASCII)
        val infoIndex = indexOfBytes(bytes, needle, 0)
        if (infoIndex == -1) return emptyList()

        var idx = infoIndex + needle.size - 1
        fun decode(): Any? {
            if (idx >= bytes.size) return null
            val b = bytes[idx]
            return when (b.toInt().toChar()) {
                'i' -> {
                    val end = indexOfByte(bytes, 'e'.code.toByte(), idx)
                    if (end == -1) return null
                    val num = String(bytes, idx + 1, end - (idx + 1), Charsets.US_ASCII).toLongOrNull()
                    idx = end + 1
                    num
                }
                'l' -> {
                    val list = mutableListOf<Any?>()
                    idx++
                    while (idx < bytes.size && bytes[idx].toInt().toChar() != 'e') {
                        decode()?.let { list.add(it) }
                    }
                    if (idx < bytes.size && bytes[idx].toInt().toChar() == 'e') idx++
                    list
                }
                'd' -> {
                    val map = mutableMapOf<String, Any?>()
                    idx++
                    while (idx < bytes.size && bytes[idx].toInt().toChar() != 'e') {
                        val key = decode() as? String
                        if (key == null) {
                            decode()
                            continue
                        }
                        val value = decode()
                        map[key] = value
                    }
                    if (idx < bytes.size && bytes[idx].toInt().toChar() == 'e') idx++
                    map
                }
                in '0'..'9' -> {
                    val colon = indexOfByte(bytes, ':'.code.toByte(), idx)
                    if (colon == -1) return null
                    val len = String(bytes, idx, colon - idx, Charsets.US_ASCII).toIntOrNull() ?: return null
                    val start = colon + 1
                    idx = start + len
                    if (idx <= bytes.size) {
                        if (len > 5000) {
                            null // skip large binary blobs like pieces SHA1 hashes
                        } else {
                            String(bytes, start, len, Charsets.UTF_8)
                        }
                    } else null
                }
                else -> null
            }
        }

        val info = decode() as? Map<*, *> ?: return emptyList()
        val files = info["files"] as? List<*>
        if (files != null) {
            val result = mutableListOf<String>()
            for (f in files) {
                if (f is Map<*, *>) {
                    val pathList = f["path"] as? List<*>
                    if (pathList != null) {
                        result.add(pathList.filterIsInstance<String>().joinToString("/"))
                    }
                }
            }
            return result
        }
        val singleName = info["name"] as? String
        return if (singleName != null) listOf(singleName) else emptyList()
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, start: Int): Int {
        if (needle.isEmpty()) return 0
        outer@ for (i in start..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun indexOfByte(bytes: ByteArray, target: Byte, start: Int): Int {
        for (i in start until bytes.size) {
            if (bytes[i] == target) return i
        }
        return -1
    }
}
