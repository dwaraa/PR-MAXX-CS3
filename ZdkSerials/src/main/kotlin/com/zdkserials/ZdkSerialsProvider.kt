package com.zdkserials

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

class ZdkSerialsProvider : MainAPI() {
    override var name = "ZDK Serials"
    override var mainUrl = "https://zdkserials.site"
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie)
    override var lang = "all"

    override val hasMainPage = true
    override val hasQuickSearch = true

    // Top row: Recent Episodes (standalone playable episodes as Movie, like in TamilDhool)
    // Channel rows: By channel with show blocks (as TvSeries, like Mahanadhi under Star Vijay)
    override val mainPage = mainPageOf(
        MainPageData(name = "Recent Episodes", data = "recent_episodes", horizontalImages = true),
        MainPageData(name = "Bigg Boss", data = "channel:bigg-boss", horizontalImages = true),
        MainPageData(name = "Star Vijay", data = "channel:star-vijay", horizontalImages = true),
        MainPageData(name = "Sun TV", data = "channel:sun-tv", horizontalImages = true),
        MainPageData(name = "Zee Tamil", data = "channel:zee-tamil", horizontalImages = true),
        MainPageData(name = "Sony Tamil", data = "channel:sony-tamil", horizontalImages = true),
        MainPageData(name = "Star Maa", data = "channel:star-maa", horizontalImages = true),
        MainPageData(name = "Zee Telugu", data = "channel:zee-telugu", horizontalImages = true),
        MainPageData(name = "Sun Gemini Telugu", data = "channel:sun-gemini-telugu", horizontalImages = true),
        MainPageData(name = "Colors TV", data = "channel:colors-tv", horizontalImages = true),
        MainPageData(name = "Star Plus", data = "channel:star-plus", horizontalImages = true),
        MainPageData(name = "Zee TV", data = "channel:zee-tv", horizontalImages = true),
        MainPageData(name = "Sony TV", data = "channel:sony-tv", horizontalImages = true),
        MainPageData(name = "Sab TV", data = "channel:sab-tv", horizontalImages = true),
        MainPageData(name = "Dangal TV", data = "channel:dangal-tv", horizontalImages = true),
        MainPageData(name = "Sun Neo Hindi", data = "channel:sun-neo-hindi", horizontalImages = true),
        MainPageData(name = "Colors Kannada", data = "channel:colors-kannada", horizontalImages = true),
        MainPageData(name = "Zee Kannada", data = "channel:zee-kannada", horizontalImages = true),
        MainPageData(name = "Sun Udaya Kannada", data = "channel:sun-udaya-kannada", horizontalImages = true),
        MainPageData(name = "Star Suvarna", data = "channel:star-suvarna", horizontalImages = true),
        MainPageData(name = "Colors Marathi", data = "channel:colors-marathi", horizontalImages = true),
        MainPageData(name = "Zee Marathi", data = "channel:zee-marathi", horizontalImages = true),
        MainPageData(name = "Star Pravah", data = "channel:star-pravah", horizontalImages = true),
        MainPageData(name = "Sun Marathi", data = "channel:sun-marathi", horizontalImages = true),
        MainPageData(name = "Colors Bangla", data = "channel:colors-bangla", horizontalImages = true),
        MainPageData(name = "Zee Bangla", data = "channel:zee-bangla", horizontalImages = true),
        MainPageData(name = "Star Jalsha", data = "channel:star-jalsha", horizontalImages = true),
        MainPageData(name = "Sun Bangla", data = "channel:sun-bangla", horizontalImages = true),
        MainPageData(name = "Asianet", data = "channel:asia-net", horizontalImages = true),
        MainPageData(name = "Zee Keralam", data = "channel:zee-keralam", horizontalImages = true),
        MainPageData(name = "Sun Surya Malayalam", data = "channel:sunnxt-surya-tv-malayalam", horizontalImages = true)
    )

    companion object {
        private const val WP_FIELDS = "id,link,title,_links,_embedded"
        private const val CACHE_TTL_MS = 5L * 60L * 1000L
        private const val SHOW_CACHE_TTL_MS = 10L * 60L * 1000L
        private val responseCache = ConcurrentHashMap<String, Pair<Long, String>>()
        private val showEpisodesCache = ConcurrentHashMap<String, Pair<Long, List<Episode>>>()
    }

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        "Referer" to "$mainUrl/"
    )

    private suspend fun cachedGetText(url: String, timeoutSec: Long = 10): String? {
        val now = System.currentTimeMillis()
        val cached = responseCache[url]
        if (cached != null && now - cached.first < CACHE_TTL_MS) return cached.second
        val res = try {
            app.get(url, headers = defaultHeaders, timeout = timeoutSec)
        } catch (_: Exception) {
            null
        } ?: return null
        if (res.code !in 200..299) return null
        val txt = res.text
        if (txt.isNotBlank()) responseCache[url] = now to txt
        return txt
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val reqData = request.data

        // 1. TOP ROW ONLY: Recent Episodes (playable movies with direct playback, like TamilDhool)
        if (reqData == "recent_episodes") {
            val endpoint = "$mainUrl/wp-json/wp/v2/ps_episode?per_page=25&page=$page&_embed=wp:featuredmedia&_fields=$WP_FIELDS"
            val jsonText = cachedGetText(endpoint, timeoutSec = 10)
            if (jsonText.isNullOrBlank()) {
                return newHomePageResponse(
                    listOf(HomePageList(request.name, emptyList(), isHorizontalImages = true)),
                    hasNext = false
                )
            }

            val eps = try { parseJson<List<WpEpisode>>(jsonText) } catch (_: Exception) { emptyList() }

            val items = eps.mapNotNull { ep ->
                val link = ep.link ?: return@mapNotNull null
                val title = ep.cleanTitle
                val poster = ep.posterUrl
                newMovieSearchResponse(title, link, TvType.Movie) {
                    this.posterUrl = poster
                }
            }

            val hasNext = eps.size >= 25

            return newHomePageResponse(
                listOf(HomePageList(request.name, items, isHorizontalImages = true)),
                hasNext = hasNext
            )
        }

        // 2. CHANNEL ROWS: Grouped by channel, each item is a SHOW (single block as TvSeries)
        if (reqData.startsWith("channel:")) {
            val channelSlug = reqData.removePrefix("channel:")
            val channelUrl = "$mainUrl/channel/$channelSlug/"

            if (page > 1) {
                return newHomePageResponse(
                    listOf(HomePageList(request.name, emptyList(), isHorizontalImages = true)),
                    hasNext = false
                )
            }

            val items = try {
                val html = cachedGetText(channelUrl, timeoutSec = 10) ?: ""
                if (html.isBlank()) emptyList() else {
                    val doc = Jsoup.parse(html, channelUrl)
                    doc.select("a.zdk-card, .zdk-card").mapNotNull { card ->
                        val link = if (card.tagName() == "a") card.attr("abs:href") else card.selectFirst("a")?.attr("abs:href")
                        if (link.isNullOrBlank()) return@mapNotNull null

                        val showTitle = card.selectFirst(".zdk-ttl")?.text()?.trim()
                            ?: card.selectFirst("h3")?.text()?.trim()
                            ?: card.text().trim()

                        val poster = card.selectFirst("img")?.attr("abs:src")
                            ?: card.selectFirst("img")?.attr("src")

                        newTvSeriesSearchResponse(showTitle, link, TvType.TvSeries) {
                            this.posterUrl = poster
                        }
                    }.distinctBy { it.url }
                }
            } catch (_: Exception) {
                emptyList()
            }

            return newHomePageResponse(
                listOf(HomePageList(request.name, items, isHorizontalImages = true)),
                hasNext = false
            )
        }

        return newHomePageResponse(
            listOf(HomePageList(request.name, emptyList(), isHorizontalImages = true)),
            hasNext = false
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")

        // Run ps_tvshow and ps_episode searches concurrently
        val restResults = listOf("ps_tvshow", "ps_episode").amap { postType ->
            try {
                val url = "$mainUrl/wp-json/wp/v2/$postType?search=$encoded&per_page=20&_embed=wp:featuredmedia&_fields=$WP_FIELDS"
                val res = app.get(url, headers = defaultHeaders, timeout = 8)
                if (res.code !in 200..299) return@amap emptyList()
                if (postType == "ps_tvshow") {
                    parseJson<List<WpShow>>(res.text).mapNotNull { s ->
                        val link = s.link ?: return@mapNotNull null
                        newTvSeriesSearchResponse(s.cleanTitle, link, TvType.TvSeries) {
                            this.posterUrl = s.posterUrl
                        }
                    }
                } else {
                    parseJson<List<WpEpisode>>(res.text).mapNotNull { ep ->
                        val link = ep.link ?: return@mapNotNull null
                        newMovieSearchResponse(ep.cleanTitle, link, TvType.Movie) {
                            this.posterUrl = ep.posterUrl
                        }
                    }
                }
            } catch (_: Exception) {
                emptyList()
            }
        }.flatten()

        if (restResults.isNotEmpty()) {
            return restResults.distinctBy { it.url }
        }

        // Fallback: Search website HTML if API results were empty
        val htmlResults = mutableListOf<SearchResponse>()
        try {
            val searchHtml = app.get("$mainUrl/?s=$encoded", headers = defaultHeaders, timeout = 8).document
            searchHtml.select("a.zdk-card, .zdk-card").forEach { card ->
                val link = if (card.tagName() == "a") card.attr("abs:href") else card.selectFirst("a")?.attr("abs:href")
                if (link.isNullOrBlank()) return@forEach
                val cardTitle = card.selectFirst(".zdk-ttl")?.text()?.trim()
                    ?: card.selectFirst("h3")?.text()?.trim()
                    ?: card.text().trim()
                val poster = card.selectFirst("img")?.attr("abs:src")
                    ?: card.selectFirst("img")?.attr("src")

                val isShow = link.contains("/show/") && !link.contains("/watch/")
                if (isShow) {
                    htmlResults.add(
                        newTvSeriesSearchResponse(cardTitle, link, TvType.TvSeries) {
                            this.posterUrl = poster
                        }
                    )
                } else {
                    htmlResults.add(
                        newMovieSearchResponse(cardTitle, link, TvType.Movie) {
                            this.posterUrl = poster
                        }
                    )
                }
            }
        } catch (_: Exception) {}

        return htmlResults.distinctBy { it.url }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse {
        val cleanUrl = if (url.endsWith("/")) url else "$url/"

        // 1. If direct episode watch URL (e.g. from Recent Episodes or search)
        if (cleanUrl.contains("/watch/") || Regex("""/season-\d+/\d+/""").containsMatchIn(cleanUrl)) {
            val doc = try {
                app.get(cleanUrl, headers = defaultHeaders).document
            } catch (_: Exception) {
                null
            }

            val title = doc?.selectFirst("h1")?.text()?.trim()
                ?: doc?.title()?.substringBefore("-")?.trim()
                ?: "Episode"
            val poster = doc?.selectFirst("meta[property=og:image]")?.attr("content")
                ?: doc?.selectFirst(".zdk-show-poster img")?.attr("abs:src")
            val plot = doc?.selectFirst("meta[property=og:description]")?.attr("content")

            val cleanTitle = title.replace(Regex("""\s+"""), " ").trim()

            // As Movie, Cloudstream opens player directly without season/episode split
            val singleEpisode = newEpisode(cleanUrl) {
                this.name = cleanTitle
                this.posterUrl = poster
                this.data = cleanUrl
            }

            return newTvSeriesLoadResponse(cleanTitle, cleanUrl, TvType.Movie, listOf(singleEpisode)) {
                this.posterUrl = poster
                this.backgroundPosterUrl = poster
                this.plot = plot
            }
        }

        // 2. If channel page URL: load channel show cards
        if (cleanUrl.contains("/channel/")) {
            return loadChannel(cleanUrl)
        }

        // 3. Show page (e.g. /show/mahanadhi/): load as TvSeries with all series episodes (no seasons, accurate count)
        return loadShow(cleanUrl)
    }

    private suspend fun loadShow(url: String): LoadResponse {
        val cleanUrl = if (url.endsWith("/")) url else "$url/"
        val doc = app.get(cleanUrl, headers = defaultHeaders, timeout = 10).document

        val title = doc.selectFirst("h1")?.text()?.trim() ?: "Show"
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?: doc.selectFirst(".zdk-show-poster img")?.attr("abs:src")
            ?: doc.selectFirst(".zdk-wrap img")?.attr("abs:src")
        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")

        val showSlug = cleanUrl.trimEnd('/').substringAfterLast('/')
        val now = System.currentTimeMillis()
        val cachedEps = showEpisodesCache[showSlug]
        val episodes = if (cachedEps != null && now - cachedEps.first < SHOW_CACHE_TTL_MS) {
            cachedEps.second.toMutableList()
        } else {
            val collected = mutableListOf<Episode>()
            doc.select("a.zdk-ep").forEach { a ->
                parseEpisodeLink(a, poster)?.let { collected.add(it) }
            }

            // Probe offset 0 first, then fetch remaining pages in parallel batches of 4
            val ajaxHeaders = defaultHeaders + mapOf("X-Requested-With" to "XMLHttpRequest")
            var offset = 0
            var pageStep = 40
            var hasMore = false
            try {
                val form0 = mapOf(
                    "action" to "zdk_load_more",
                    "offset" to "0",
                    "show" to showSlug,
                    "order" to "desc"
                )
                val txt0 = app.post("$mainUrl/wp-admin/admin-ajax.php", headers = ajaxHeaders, data = form0, timeout = 8).text
                val res0 = parseJson<ZdkLoadMoreResponse>(txt0)
                var added0 = 0
                if (!res0.html.isNullOrBlank()) {
                    Jsoup.parse(res0.html, mainUrl).select("a.zdk-ep").forEach { a ->
                        parseEpisodeLink(a, poster)?.let {
                            collected.add(it)
                            added0++
                        }
                    }
                }
                pageStep = (res0.count ?: added0).coerceAtLeast(20)
                offset = pageStep
                hasMore = res0.more == true && added0 > 0
            } catch (_: Exception) {
                hasMore = false
            }

            while (hasMore && offset < 1000) {
                val offsets = (0 until 4).map { offset + it * pageStep }.filter { it < 1000 }
                if (offsets.isEmpty()) break
                val batchResults = offsets.amap { off ->
                    try {
                        val formData = mapOf(
                            "action" to "zdk_load_more",
                            "offset" to off.toString(),
                            "show" to showSlug,
                            "order" to "desc"
                        )
                        val resText = app.post("$mainUrl/wp-admin/admin-ajax.php", headers = ajaxHeaders, data = formData, timeout = 8).text
                        off to parseJson<ZdkLoadMoreResponse>(resText)
                    } catch (_: Exception) {
                        off to null
                    }
                }.sortedBy { it.first }

                var stopAfterBatch = false
                for ((_, res) in batchResults) {
                    if (res == null || res.html.isNullOrBlank()) {
                        stopAfterBatch = true
                        continue
                    }
                    var added = 0
                    Jsoup.parse(res.html, mainUrl).select("a.zdk-ep").forEach { a ->
                        parseEpisodeLink(a, poster)?.let {
                            collected.add(it)
                            added++
                        }
                    }
                    if (res.more != true || added == 0) {
                        stopAfterBatch = true
                    }
                }
                if (stopAfterBatch) break
                offset += offsets.size * pageStep
            }

            if (collected.isNotEmpty()) {
                showEpisodesCache[showSlug] = now to collected.distinctBy { it.data }
            }
            collected
        }

        // Deduplicate episodes by watch URL
        val uniqueEpisodes = episodes.distinctBy { it.data }

        // Fallback: if no episodes found, add watch now button link
        val finalEpisodes = if (uniqueEpisodes.isEmpty()) {
            val watchNowLink = doc.selectFirst("a.zdk-watchnow")?.attr("abs:href") ?: url
            listOf(
                newEpisode(watchNowLink) {
                    this.name = title
                    this.posterUrl = poster
                    this.data = watchNowLink
                    this.episode = 1
                }
            )
        } else {
            uniqueEpisodes
        }

        // Return TvSeries response without season categorization
        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, finalEpisodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.plot = plot
        }
    }

    private suspend fun loadChannel(url: String): LoadResponse {
        val doc = app.get(url, headers = defaultHeaders).document
        val title = doc.selectFirst("h1")?.text()?.trim() ?: "Channel"
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")

        val episodes = mutableListOf<Episode>()
        doc.select("a.zdk-card, .zdk-card").forEachIndexed { idx, card ->
            val link = if (card.tagName() == "a") card.attr("abs:href") else card.selectFirst("a")?.attr("abs:href")
            if (link.isNullOrBlank()) return@forEachIndexed
            val cardTitle = card.selectFirst(".zdk-ttl")?.text()?.trim()
                ?: card.selectFirst("h3")?.text()?.trim()
                ?: card.text().trim()
            val cardPoster = card.selectFirst("img")?.attr("abs:src")
                ?: card.selectFirst("img")?.attr("src") ?: poster

            episodes.add(
                newEpisode(link) {
                    this.name = cardTitle
                    this.posterUrl = cardPoster
                    this.data = link
                    this.episode = idx + 1
                }
            )
        }

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.plot = plot
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // 1. If data is directly an embed URL (e.g. upbolt.to/e/... or wexiostream.com/e/...)
        if (data.contains("upbolt", ignoreCase = true) || data.contains("wexio", ignoreCase = true)) {
            return ZdkExtractor.resolveAndExtract(
                htmlOrUrl = data,
                baseUrl = mainUrl,
                subtitleCallback = subtitleCallback,
                callback = callback
            )
        }

        // 2. Fetch watch page HTML
        val htmlContent = try {
            app.get(data, headers = defaultHeaders).text
        } catch (_: Exception) {
            return false
        }

        // 3. Resolve and extract links with multiple checks (iframes, servers, regex, direct m3u8)
        val extracted = ZdkExtractor.resolveAndExtract(
            htmlOrUrl = htmlContent,
            baseUrl = data,
            subtitleCallback = subtitleCallback,
            callback = callback
        )

        if (extracted) return true

        // 4. Fallback: if data was a show page URL where play was clicked directly,
        // find watch-now or first episode link and extract from it
        val doc = Jsoup.parse(htmlContent, data)
        val watchLink = doc.selectFirst("a.zdk-watchnow")?.attr("abs:href")
            ?: doc.selectFirst("a.zdk-ep")?.attr("abs:href")
        if (!watchLink.isNullOrBlank() && watchLink != data) {
            return loadLinks(watchLink, isCasting, subtitleCallback, callback)
        }

        return false
    }

    private fun parseEpisodeLink(a: org.jsoup.nodes.Element, defaultPoster: String?): Episode? {
        val epHref = a.attr("abs:href").ifBlank { a.attr("href") }
        if (epHref.isBlank()) return null

        val epName = a.selectFirst(".zdk-ep-info .n")?.text()?.trim() ?: a.text().trim()
        val epDate = a.selectFirst(".zdk-ep-info .m")?.text()?.trim()
        val displayName = if (!epDate.isNullOrBlank()) "$epName ($epDate)" else epName

        val epThumb = a.selectFirst(".zdk-ep-thumb img")?.attr("abs:src")
            ?: a.selectFirst("img")?.attr("abs:src")
            ?: a.selectFirst("img")?.attr("src")
            ?: defaultPoster

        val epNum = Regex("""/season-\d+/(\d+)/watch/""").find(epHref)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("""\b(?:Episode|Ep|E)\s*(\d+)\b""", RegexOption.IGNORE_CASE).find(epName)?.groupValues?.get(1)?.toIntOrNull()

        // NOTE: We deliberately DO NOT set `this.season = ...`!
        // Leaving season as null tells CloudStream not to create season tabs,
        // displaying all episodes in a single clean flat series list matching the website.
        return newEpisode(epHref) {
            this.name = displayName
            this.posterUrl = epThumb
            this.data = epHref
            this.episode = epNum
        }
    }
}
