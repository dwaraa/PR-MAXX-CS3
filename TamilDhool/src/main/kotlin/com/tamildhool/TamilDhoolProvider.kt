package com.tamildhool

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import org.jsoup.Jsoup

class TamilDhoolProvider : MainAPI() {
    override var name = "TamilDhool"
    override var mainUrl = "https://www.tamildhool.tech"
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie)
    override var lang = "ta"

    override val hasMainPage = true
    override val hasQuickSearch = true

    // Configure all homescreen sections with horizontalImages = true for landscape card posters
    override val mainPage = mainPageOf(
        MainPageData(name = "Latest Episodes", data = "posts?categories_exclude=28&per_page=24", horizontalImages = true),
        MainPageData(name = "Sun TV Serials", data = "posts?search=Sun+TV+Serial&categories_exclude=28&per_page=24", horizontalImages = true),
        MainPageData(name = "Sun TV Shows", data = "posts?search=Sun+TV+Show&categories_exclude=28&per_page=24", horizontalImages = true),
        MainPageData(name = "Vijay TV Serials", data = "posts?search=Vijay+TV+Serial&categories_exclude=28&per_page=24", horizontalImages = true),
        MainPageData(name = "Vijay TV Shows", data = "posts?search=Vijay+TV+Show&categories_exclude=28&per_page=24", horizontalImages = true),
        MainPageData(name = "Zee Tamil Serials", data = "posts?search=Zee+Tamil+Serial&categories_exclude=28&per_page=24", horizontalImages = true),
        MainPageData(name = "Zee Tamil Shows", data = "posts?search=Zee+Tamil+Show&categories_exclude=28&per_page=24", horizontalImages = true),
        MainPageData(name = "Sony Vizha Serials", data = "posts?search=Sony+Vizha+Serial&categories_exclude=28&per_page=24", horizontalImages = true),
        MainPageData(name = "Sony Vizha Shows", data = "posts?search=Sony+Vizha+Show&categories_exclude=28&per_page=24", horizontalImages = true),
        MainPageData(name = "News & Promos", data = "posts?categories=28&per_page=24", horizontalImages = true)
    )

    companion object {
        private const val WP_SLIM_LIST = "_embed=wp:featuredmedia,wp:term&_fields=id,date,slug,link,title,categories,jetpack_featured_media_url,_links,_embedded"
        private const val WP_SLIM_SLUG = "_embed=wp:featuredmedia,wp:term&_fields=id,date,slug,link,title,excerpt,categories,jetpack_featured_media_url,_links,_embedded"
        private const val CACHE_TTL_MS = 5L * 60L * 1000L
        private val responseCache = ConcurrentHashMap<String, Pair<Long, String>>()
    }

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        "Accept" to "application/json, text/plain, */*"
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
        val endpoint = "$mainUrl/wp-json/wp/v2/${request.data}&page=$page&$WP_SLIM_LIST"
        val jsonText = cachedGetText(endpoint, timeoutSec = 10)

        if (jsonText.isNullOrBlank()) {
            return newHomePageResponse(
                listOf(HomePageList(request.name, emptyList(), isHorizontalImages = true)),
                hasNext = false
            )
        }

        val posts = try {
            parseJson<List<WpPost>>(jsonText)
        } catch (_: Exception) {
            emptyList()
        }

        val hasNext = posts.size >= 24

        val isPromoSection = request.data.contains("categories=28")
        val filteredPosts = if (isPromoSection) {
            posts
        } else {
            posts.filter { !it.isPromoCategory && !it.isPromoOnly }
        }

        // Deduplicate so each show/serial card appears only once per row
        val items = filteredPosts.mapNotNull { it.toSearchResponse() }
            .distinctBy { it.name }

        // Always return HomePageList with isHorizontalImages = true for landscape card rendering
        return newHomePageResponse(
            listOf(HomePageList(request.name, items, isHorizontalImages = true)),
            hasNext = hasNext
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val endpoint = "$mainUrl/wp-json/wp/v2/posts?search=$encoded&$WP_SLIM_LIST&per_page=24"
        val posts = fetchPosts(endpoint)

        return posts.mapNotNull { post ->
            post.toSearchResponse()
        }.distinctBy { it.name }
    }

    override suspend fun load(url: String): LoadResponse {
        var post: WpPost? = null

        // 1. If URL is directly a REST API endpoint
        if (url.contains("/wp-json/wp/v2/posts/")) {
            post = fetchSinglePost(url)
        }

        // 2. If URL is a standard post webpage link, query by slug
        if (post == null && url.startsWith(mainUrl)) {
            val slug = url.trimEnd('/').substringAfterLast('/')
            if (slug.isNotBlank()) {
                val slugEndpoint = "$mainUrl/wp-json/wp/v2/posts?slug=$slug&$WP_SLIM_SLUG"
                val results = fetchPosts(slugEndpoint)
                post = results.firstOrNull()
            }
        }

        // 3. If post successfully retrieved from WordPress REST API
        if (post != null) {
            val title = if (post.isStandaloneItem) post.cleanTitle else post.resolvedShowTitle
            val poster = post.posterUrl
            val plot = post.excerpt?.rendered?.let { Jsoup.parse(it).text() }
            val year = post.date?.take(4)?.toIntOrNull()

            // 1. If it is an individual promo or special program (e.g. sun-special-program, news-gossips)
            // treat as a single standalone playable video
            if (post.isStandaloneItem) {
                val singleEpisode = newEpisode(post.link ?: url) {
                    this.name = post.cleanTitle
                    this.posterUrl = poster
                    this.data = post.link ?: url
                }
                return newTvSeriesLoadResponse(title, url, TvType.Movie, listOf(singleEpisode)) {
                    this.posterUrl = poster
                    this.backgroundPosterUrl = poster
                    this.plot = plot
                    this.year = year
                }
            }

            // 2. For serials and recurring shows, fetch episodes specifically for THIS show category!
            val episodes = mutableListOf<Episode>()
            val categoryId = post.showCategory?.id ?: post.categories?.lastOrNull()?.toLong()
            val showName = post.resolvedShowTitle

            val currentEpisode = newEpisode(post.link ?: url) {
                val epDate = post.displayDate
                val epDay = Regex("""\b(?:Day\s*\d+)\b""", RegexOption.IGNORE_CASE).find(post.cleanTitle)?.value
                this.name = when {
                    epDay != null && epDate.isNotBlank() -> "$epDate ($epDay)"
                    epDate.isNotBlank() -> epDate
                    epDay != null -> epDay
                    else -> "Latest Episode"
                }
                this.posterUrl = poster
                this.data = post.link ?: url
            }

            // TamilDhool organizes series under specific show subcategories (e.g., kitchen-galatta, singappenne)
            if (categoryId != null && categoryId != 28L) {
                try {
                    val catEndpoint = "$mainUrl/wp-json/wp/v2/posts?categories=$categoryId&categories_exclude=28&per_page=50&$WP_SLIM_LIST&orderby=date&order=desc"
                    val catText = cachedGetText(catEndpoint, timeoutSec = 10)
                    if (!catText.isNullOrBlank()) {
                        val catPosts = parseJson<List<WpPost>>(catText)
                        val matchingPosts = catPosts.filter { !it.isPromoCategory && !it.isPromoOnly }
                            .sortedByDescending { it.date ?: "" }

                        matchingPosts.forEachIndexed { index, p ->
                            val epDate = p.displayDate
                            val epDay = Regex("""\b(?:Day\s*\d+)\b""", RegexOption.IGNORE_CASE).find(p.cleanTitle)?.value
                            val epTitle = when {
                                epDay != null && epDate.isNotBlank() -> "$epDate ($epDay)"
                                epDate.isNotBlank() -> epDate
                                epDay != null -> epDay
                                else -> "Episode ${matchingPosts.size - index}"
                            }
                            episodes.add(
                                newEpisode(p.link ?: "$mainUrl/?p=${p.id}") {
                                    this.name = epTitle
                                    this.posterUrl = p.posterUrl
                                    this.data = p.link ?: "$mainUrl/?p=${p.id}"
                                    this.episode = matchingPosts.size - index
                                }
                            )
                        }
                    }
                } catch (_: Exception) {}
            }

            // Fallback: If show category fetch returned no episodes, search specifically for this show name
            if (episodes.isEmpty()) {
                try {
                    val encodedShow = URLEncoder.encode(showName, "UTF-8")
                    val searchEndpoint = "$mainUrl/wp-json/wp/v2/posts?search=$encodedShow&categories_exclude=28&per_page=50&$WP_SLIM_LIST&orderby=date&order=desc"
                    val searchText = cachedGetText(searchEndpoint, timeoutSec = 10)
                    if (!searchText.isNullOrBlank()) {
                        val foundPosts = parseJson<List<WpPost>>(searchText)
                        val matchingPosts = foundPosts.filter { p ->
                            !p.isPromoCategory && !p.isPromoOnly && (
                                p.resolvedShowTitle.equals(showName, ignoreCase = true) ||
                                p.pureShowTitle.equals(showName, ignoreCase = true) ||
                                p.cleanTitle.contains(showName, ignoreCase = true)
                            )
                        }.sortedByDescending { it.date ?: "" }

                        matchingPosts.forEachIndexed { index, p ->
                            val epDate = p.displayDate
                            val epDay = Regex("""\b(?:Day\s*\d+)\b""", RegexOption.IGNORE_CASE).find(p.cleanTitle)?.value
                            val epTitle = when {
                                epDay != null && epDate.isNotBlank() -> "$epDate ($epDay)"
                                epDate.isNotBlank() -> epDate
                                epDay != null -> epDay
                                else -> "Episode ${matchingPosts.size - index}"
                            }
                            episodes.add(
                                newEpisode(p.link ?: "$mainUrl/?p=${p.id}") {
                                    this.name = epTitle
                                    this.posterUrl = p.posterUrl
                                    this.data = p.link ?: "$mainUrl/?p=${p.id}"
                                    this.episode = matchingPosts.size - index
                                }
                            )
                        }
                    }
                } catch (_: Exception) {}
            }

            // Guarantee current episode is in list (at top if not already present)
            if (episodes.isEmpty()) {
                episodes.add(currentEpisode)
            } else {
                val currentUrl = post.link ?: url
                val alreadyContains = episodes.any { it.data == currentUrl }
                if (!alreadyContains) {
                    episodes.add(0, currentEpisode)
                }
            }

            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = poster
                this.plot = plot
                this.year = year
            }
        }

        // 4. Fallback to scraping webpage directly if REST API call didn't yield post
        val doc = app.get(url, headers = defaultHeaders).document
        val rawTitle = doc.selectFirst("h1.entry-title, h1")?.text() ?: "TamilDhool Video"
        val fallbackDate = extractDateFromText(rawTitle)
        val isPromo = rawTitle.contains("promo", ignoreCase = true) || rawTitle.contains("trailer", ignoreCase = true)
        val title = if (isPromo) rawTitle else cleanShowTitleFromText(rawTitle)
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?: doc.selectFirst(".entry-content img")?.attr("abs:src")
        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")

        return newTvSeriesLoadResponse(
            title,
            url,
            if (isPromo) TvType.Movie else TvType.TvSeries,
            listOf(
                newEpisode(url) {
                    this.name = if (isPromo) rawTitle else fallbackDate.ifBlank { "Episode 1" }
                    this.posterUrl = poster
                    this.data = url
                }
            )
        ) {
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
        // Fetch HTML content from either REST API post endpoint or post webpage
        val htmlContent = if (data.contains("/wp-json/wp/v2/posts/")) {
            val post = fetchSinglePost(data)
            post?.content?.rendered ?: ""
        } else {
            val slug = data.trimEnd('/').substringAfterLast('/')
            val wpContent = try {
                val slugEndpoint = "$mainUrl/wp-json/wp/v2/posts?slug=$slug&_fields=id,content"
                val posts = fetchPosts(slugEndpoint)
                posts.firstOrNull()?.content?.rendered
            } catch (_: Exception) {
                null
            }

            wpContent ?: app.get(data, headers = defaultHeaders, timeout = 10).text
        }

        if (htmlContent.isBlank()) return false

        return TamilDhoolExtractor.resolveAndExtract(
            elementOrHtml = htmlContent,
            baseUrl = mainUrl,
            subtitleCallback = subtitleCallback,
            callback = callback
        )
    }

    private suspend fun fetchPosts(url: String): List<WpPost> {
        return try {
            val res = cachedGetText(url, timeoutSec = 10) ?: return emptyList()
            parseJson<List<WpPost>>(res)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun fetchSinglePost(url: String): WpPost? {
        return try {
            val res = cachedGetText(url, timeoutSec = 10) ?: return null
            parseJson<WpPost>(res)
        } catch (_: Exception) {
            null
        }
    }

    private fun WpPost.toSearchResponse(): SearchResponse? {
        val linkUrl = link ?: return null
        val titleText = homeCardTitle.ifBlank { return null }

        return if (isStandalone) {
            newMovieSearchResponse(titleText, linkUrl, TvType.Movie) {
                this.posterUrl = this@toSearchResponse.posterUrl
            }
        } else {
            newTvSeriesSearchResponse(titleText, linkUrl, TvType.TvSeries) {
                this.posterUrl = this@toSearchResponse.posterUrl
            }
        }
    }

    private fun extractDateFromText(text: String): String {
        val dmyRegex = Regex("""\b(\d{1,2})[-./](\d{1,2})[-./](\d{2,4})\b""")
        val dmyMatch = dmyRegex.find(text)
        if (dmyMatch != null) {
            val d = dmyMatch.groupValues[1].padStart(2, '0')
            val m = dmyMatch.groupValues[2].padStart(2, '0')
            val y = dmyMatch.groupValues[3].let { if (it.length == 2) "20$it" else it }
            return "$d-$m-$y"
        }
        return ""
    }

    private fun cleanShowTitleFromText(raw: String): String {
        var text = raw.replace(Regex("""\b\d{1,2}[-./]\d{1,2}[-./]\d{2,4}\b"""), " ")
        text = text.replace(Regex("""\b(?:Episode|Epi|Ep)\s*\.?\s*\d+\b""", RegexOption.IGNORE_CASE), " ")
        text = text.replace(Regex("""\b(?:Day)\s*\.?\s*\d+\b""", RegexOption.IGNORE_CASE), " ")
        text = text.replace(Regex("""\b(?:Part)\s*\.?\s*\d+\b""", RegexOption.IGNORE_CASE), " ")

        val channelPatterns = listOf(
            """(?:Sun|Vijay|Star\s*Vijay|Zee\s*Tamil|Colors\s*Tamil|Kalaignar|Jaya|Raj|Polimer)\s*TV\s*(?:Serial|Show|Reality\s*Show)?""",
            """(?:Sun|Vijay|Zee|Colors|Kalaignar)\s*(?:Serial|Show)""",
            """(?:TV\s*)?(?:Serial|Show|Reality\s*Show)""",
            """(?:சன்|விஜய்|ஜீ|கலர்ஸ்|கலைஞர்)\s*(?:டிவி)?\s*(?:சீரியல்|நிகழ்ச்சி)?""",
            """(?:Special\s*Episode|Mega\s*Episode|Maha\s*Sangamam|Special\s*Show|Special)""",
            """(?:Watch\s*Online|Full\s*Episode|Today\s*Episode|Online)"""
        )
        for (p in channelPatterns) {
            text = text.replace(Regex("""(?i)\b$p\b"""), " ")
        }
        return text.replace('–', '-').replace('—', '-')
            .replace(Regex("""[\[\]\(\)]"""), " ")
            .replace(Regex("""[\s\-_|–—:]+$"""), "")
            .replace(Regex("""^[\s\-_|–—:]+"""), "")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
            .ifBlank { raw }
    }
}
