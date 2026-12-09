package com.movierulz

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.maxx.common.DomainTracker
import com.maxx.debrid.DebridManager
import com.maxx.debrid.TorrentSource
import com.maxx.tmdb.OnDevicePosterServer
import com.maxx.tmdb.PosterRequestSpec
import com.maxx.tmdb.SharedTmdbClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder

class MovieRulzProvider : MainAPI() {
    override var name = "MovieRulz"
    override var mainUrl = "https://www.5movierulz.hospital"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Torrent)
    override var lang = "hi"
    override val hasMainPage = true
    override val hasQuickSearch = true

    private val cfKiller by lazy { CloudflareKiller() }

    companion object {
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private val DEFAULT_HEADERS = mapOf(
            "User-Agent" to UA,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        )

        private val STREAM_HOSTS = listOf(
            "vcdnlare", "uperbox", "easysyncr", "minochinos", "callistanise",
            "filelions", "hglink", "streamwish", "streamtape", "dood", "mixdrop",
            "voe", "droplaress", "filemoon", "vidhide"
        )
    }

    override val mainPage = mainPageOf(
        "/movies?sort=featured" to "Featured Movies",
        "/category/telugu-featured" to "Telugu Featured",
        "/category/tamil-featured" to "Tamil Featured",
        "/category/malayalam-featured" to "Malayalam Featured",
        "/category/bollywood-featured" to "Bollywood Featured",
        "/category/hollywood-featured" to "Hollywood Featured",
        "/category/web-series" to "Web Series",
        "/category/telugu-movies-2026" to "Telugu 2026",
        "/category/tamil-movies-2026" to "Tamil 2026",
        "/category/bollywood-movies-2026" to "Bollywood 2026",
        "/language/hindi" to "Hindi Dubbed"
    )

    private suspend fun activeBaseUrl(): String {
        val resolved = DomainTracker.getDomain("5movierulz", mainUrl)
        mainUrl = resolved
        return resolved
    }

    private suspend fun fetchDoc(url: String, referer: String? = null): Document {
        val resp = app.get(url, headers = DEFAULT_HEADERS, referer = referer, interceptor = cfKiller, timeout = 12)
        return resp.document
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = activeBaseUrl()
        val targetUrl = buildPagedUrl(base, request.data, page)
        val doc = fetchDoc(targetUrl, referer = base)
        val items = parseCards(doc, base)
        val hasNext = doc.selectFirst(".pagination a:contains(Next), a.next.page-numbers, .nav-links a.next") != null ||
            items.size >= 16
        return newHomePageResponse(HomePageList(request.name, items), hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return emptyList()
        val base = activeBaseUrl()
        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        val doc = runCatching {
            fetchDoc("$base/search_movies?s=$encoded", referer = "$base/")
        }.getOrNull() ?: return emptyList()
        return parseCards(doc, base)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val base = activeBaseUrl()
        val normalizedUrl = normalizeToBase(url, base)
        val doc = fetchDoc(normalizedUrl, referer = base)

        val rawTitle = doc.selectFirst("h2.entry-title, h1.entry-title, h1")?.text()?.trim()
            ?: doc.title().substringBefore(" Watch Online").substringBefore(" | MovieRulz").trim()
        val cleanTitle = cleanMovieTitle(rawTitle)
        val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()

        val posterUrl = doc.selectFirst(".entry-content img.attachment-post-thumbnail, .entry-content img[src*='/uploads/'], .entry-content img")
            ?.let { img -> img.attr("data-src").ifBlank { img.attr("src") } }
            ?.trim()
            ?.let { fixRelativeUrl(it, base) }

        val content = doc.selectFirst(".entry-content") ?: doc.body()
        val paragraphs = content.select("p")
        var synopsis = ""
        for (i in paragraphs.indices) {
            val txt = paragraphs[i].text().trim()
            if (txt.contains("Synopsis", ignoreCase = true)) {
                val next = paragraphs.getOrNull(i + 1)?.text()?.trim().orEmpty()
                if (next.length > 20 && !next.startsWith("Player") && !next.startsWith("GET THIS TORRENT")) {
                    synopsis = next
                }
                break
            }
        }
        val metaInfo = paragraphs.filter { p ->
            val t = p.text()
            t.contains("Directed by:", true) || t.contains("Starring by:", true) || t.contains("Genres:", true)
        }.joinToString("\n") { it.text().trim() }
        val plot = listOf(synopsis, metaInfo).filter { it.isNotBlank() }.joinToString("\n\n").ifBlank { null }

        val tags = content.select("a[href*='/genre/'], a[href*='/language/']")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()

        // Collect all magnet torrents and direct online player URLs
        val magnets = mutableListOf<MagnetItem>()
        val streamUrls = mutableListOf<String>()
        val seenHrefs = HashSet<String>()

        for (a in content.select("a[href]")) {
            val href = a.attr("href").replace(Regex("\\s+"), "").trim()
            val label = a.text().trim()
            if (href.startsWith("magnet:", ignoreCase = true)) {
                if (seenHrefs.add(href)) {
                    magnets.add(MagnetItem(url = href, label = label.ifBlank { cleanTitle }))
                }
            } else if (href.startsWith("http") && !href.contains("5movierulz", ignoreCase = true)) {
                if (STREAM_HOSTS.any { href.contains(it, ignoreCase = true) } && seenHrefs.add(href)) {
                    streamUrls.add(href)
                }
            }
        }
        for (iframe in content.select("iframe[src], iframe[data-src]")) {
            val src = iframe.attr("data-src").ifBlank { iframe.attr("src") }.trim()
            if (src.startsWith("http") && seenHrefs.add(src)) {
                streamUrls.add(src)
            }
        }

        val payload = MovieRulzData(
            pageUrl = normalizedUrl,
            title = cleanTitle,
            magnets = magnets,
            streamUrls = streamUrls
        ).toJson()

        val isSeries = rawTitle.contains(Regex("""(?i)\bSeason\s+\d+\b""")) ||
            content.select("a[href*='/category/web-series'], a[href*='-web-series']").isNotEmpty()

        val displayLang = detectDisplayLanguage(rawTitle)
        val isoLang = if (displayLang == "auto") "hi" else SharedTmdbClient.toIso6391(displayLang)
        val tmdb = runCatching {
            SharedTmdbClient.resolveDetailBlocking(cleanTitle, year, isoLang, isSeries)
        }.getOrNull()

        val finalTitle = tmdb?.resolvedTitle()?.ifBlank { null } ?: cleanTitle
        val finalPoster = OnDevicePosterServer.buildPosterUrl(
            PosterRequestSpec(
                tmdbId = tmdb?.id,
                isTv = isSeries,
                queryTitle = if (tmdb == null) cleanTitle else null,
                year = tmdb?.resolvedYear() ?: year,
                logoLang = isoLang,
                displayLang = displayLang,
                fallbackPosterUrl = tmdb?.directPosterUrl("w500") ?: posterUrl,
                posterPath = tmdb?.posterPath,
                genre = tmdb?.genres?.firstOrNull()?.name,
                rating = tmdb?.voteAverage
            )
        ) ?: tmdb?.directPosterUrl("w500") ?: posterUrl
        val finalBackdrop = tmdb?.backdropUrl() ?: posterUrl
        val finalLogo = tmdb?.logoUrl(isoLang)
        val finalPlot = listOfNotNull(plot, tmdb?.overview?.ifBlank { null }).distinct().joinToString("\n\n").ifBlank { null }
        val finalTags = if (tags.isNotEmpty()) tags else tmdb?.genres?.mapNotNull { it.name }.orEmpty()
        val finalActors = tmdb?.let { SharedTmdbClient.toActors(it) }?.ifEmpty { null }
        val finalTrailers = tmdb?.let {
            SharedTmdbClient.toTrailerUrls(it).map { u ->
                TrailerData(extractorUrl = u, referer = "https://www.youtube.com/", raw = false)
            }.toMutableList()
        } ?: mutableListOf()
        val finalYear = tmdb?.resolvedYear() ?: year
        val syncMap = mutableMapOf<String, String>().apply {
            if (tmdb?.id != null) {
                put("tmdb", tmdb.id.toString())
                tmdb.resolvedImdbId()?.takeIf { it.isNotBlank() }?.let { put("imdb", it) }
            }
        }

        return if (isSeries) {
            newTvSeriesLoadResponse(finalTitle, normalizedUrl, TvType.TvSeries, listOf(
                newEpisode(payload) {
                    this.name = finalTitle
                    this.season = Regex("""(?i)Season\s*(\d+)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 1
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
        } else {
            newMovieLoadResponse(finalTitle, normalizedUrl, TvType.Movie, payload) {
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
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parsed = runCatching { parseJson<MovieRulzData>(data) }.getOrNull() ?: return false
        var found = false

        // 1. Resolve online stream players (Streamlare, UperBox, EasySyncr, FileLions, StreamWish, etc.)
        if (parsed.streamUrls.isNotEmpty()) {
            if (MovieRulzExtractors.resolveAll(parsed.streamUrls, parsed.pageUrl, name, callback)) {
                found = true
            }
        }

        // 2. Resolve magnets via configured TorBox / Seedr debrid and emit raw TORRENT magnet links
        if (parsed.magnets.isNotEmpty()) {
            val torrentSources = parsed.magnets.map { m ->
                val cleanLabel = m.label.replace(Regex("""[^\x20-\x7E]"""), "").trim()
                val q = inferQuality("$cleanLabel ${m.url}")
                TorrentSource(
                    magnetUrl = m.url,
                    torrentUrl = null,
                    title = cleanLabel.ifBlank { parsed.title },
                    quality = q,
                    referer = parsed.pageUrl
                )
            }
            if (DebridManager.emitTorrentAndDebridLinks(name, torrentSources, parsed.pageUrl, callback)) {
                found = true
            }
        }
        return found
    }

    private fun parseCards(doc: Document, base: String): List<SearchResponse> {
        val seen = HashSet<String>()
        return doc.select("div.boxed.film, div.boxed").mapNotNull { card ->
            val linkEl = card.selectFirst("a[href]") ?: return@mapNotNull null
            val rawHref = linkEl.attr("href").trim()
            if (rawHref.isBlank() || !seen.add(rawHref)) return@mapNotNull null
            val fullUrl = normalizeToBase(fixRelativeUrl(rawHref, base), base)

            val rawTitle = card.selectFirst("p b, p")?.text()?.trim()
                ?.ifBlank { linkEl.attr("title").trim() }
                ?.ifBlank { card.selectFirst("img")?.attr("alt")?.trim().orEmpty() }
                .orEmpty()
            if (rawTitle.isBlank()) return@mapNotNull null

            val rawPoster = card.selectFirst("img")?.let { img ->
                img.attr("data-src").ifBlank { img.attr("src") }.trim()
            }?.takeIf { it.isNotBlank() }?.let { fixRelativeUrl(it, base) }

            val clean = cleanMovieTitle(rawTitle)
            val cardYear = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
            val langDisplay = detectDisplayLanguage(rawTitle)
            val isTv = rawTitle.contains(Regex("""(?i)\bSeason\s+\d+\b"""))
            val type = if (isTv) TvType.TvSeries else TvType.Movie
            val finalPoster = OnDevicePosterServer.buildFastCardPoster(
                title = clean,
                year = cardYear,
                isTv = isTv,
                logoLang = "en",
                displayLang = langDisplay,
                scrapedPosterUrl = rawPoster
            )
            newMovieSearchResponse(clean, fullUrl, type) {
                this.posterUrl = finalPoster
                this.year = cardYear
            }
        }
    }

    private fun detectDisplayLanguage(rawTitle: String): String {
        val lower = rawTitle.lowercase()
        val found = buildList {
            if ("telugu" in lower) add("Telugu")
            if ("tamil" in lower) add("Tamil")
            if ("hindi" in lower || "bollywood" in lower) add("Hindi")
            if ("malayalam" in lower) add("Malayalam")
            if ("kannada" in lower) add("Kannada")
        }
        return when {
            found.isEmpty() -> "auto"
            found.size == 1 -> found[0]
            else -> found.take(2).joinToString(" + ")
        }
    }

    private fun buildPagedUrl(base: String, path: String, page: Int): String {
        if (page <= 1) return "$base$path"
        val qIdx = path.indexOf('?')
        return if (qIdx >= 0) {
            val cleanPath = path.substring(0, qIdx).trimEnd('/')
            val queryPart = path.substring(qIdx)
            "$base$cleanPath/page/$page$queryPart"
        } else {
            "$base${path.trimEnd('/')}/page/$page"
        }
    }

    private fun fixRelativeUrl(raw: String, base: String): String {
        if (raw.startsWith("http")) return raw
        if (raw.startsWith("//")) return "https:$raw"
        return "$base/${raw.trimStart('/')}"
    }

    private fun normalizeToBase(rawUrl: String, base: String): String {
        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return rawUrl
        val host = uri.host.orEmpty().lowercase()
        return if ("movierulz" in host && !rawUrl.startsWith(base)) {
            val pathAndQuery = (uri.rawPath ?: "") + (uri.rawQuery?.let { "?$it" } ?: "")
            "$base$pathAndQuery"
        } else {
            rawUrl
        }
    }

    private fun cleanMovieTitle(raw: String): String =
        raw.replace(Regex("""\s+(Full Movie\s+)?Watch Online.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+Movie\s*$""", RegexOption.IGNORE_CASE), "")
            .trim()

    private fun inferQuality(text: String): Int = when {
        Regex("""(?i)\b(2160p|4k|uhd)\b""").containsMatchIn(text) -> Qualities.P2160.value
        Regex("""(?i)\b1080p\b""").containsMatchIn(text) -> Qualities.P1080.value
        Regex("""(?i)\b720p\b""").containsMatchIn(text) -> Qualities.P720.value
        Regex("""(?i)\b480p\b""").containsMatchIn(text) -> Qualities.P480.value
        Regex("""(?i)\b320p\b""").containsMatchIn(text) -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    data class MagnetItem(
        val url: String = "",
        val label: String = ""
    )

    data class MovieRulzData(
        val pageUrl: String = "",
        val title: String = "",
        val magnets: List<MagnetItem> = emptyList(),
        val streamUrls: List<String> = emptyList()
    )
}
