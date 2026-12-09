package com.maxx.tmdb

import android.content.Context
import android.graphics.BitmapFactory
import okhttp3.Request
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * High-speed on-device loopback HTTP poster service replacing `bp-cs3.devs-10f.workers.dev`.
 *
 * Features:
 * - Lazy ephemeral port binding (`127.0.0.1:0`) so isolated `.cs3` plugins never collide.
 * - Process-wide WebP disk cache (`<cacheDir>/maxx_poster_cache`) shared across all plugins & restarts.
 * - Lazy TMDB search & artwork rendering only when Coil actually requests visible cards.
 * - Concurrent request coalescing so identical poster requests decode & render only once.
 */
object OnDevicePosterServer {
    private const val IMAGE_BASE = "https://image.tmdb.org/t/p"
    private const val CACHE_TTL_MS = 7L * 24L * 60L * 60L * 1000L

    private val workerPool = Executors.newFixedThreadPool(10) { r ->
        Thread(r, "maxx-poster-worker").apply { isDaemon = true }
    }
    private val inFlight = ConcurrentHashMap<String, CompletableFuture<ByteArray?>>()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var port: Int = -1

    @Volatile
    private var posterCacheDir: File? = null

    fun init(context: Context) {
        SharedTmdbClient.init(context)
        if (posterCacheDir == null) {
            posterCacheDir = File(context.applicationContext.cacheDir, "maxx_poster_cache").apply { mkdirs() }
        }
    }

    /** Return an instant local `http://127.0.0.1:<port>/poster?...` URL (falling back safely if loopback fails). */
    fun buildPosterUrl(spec: PosterRequestSpec): String? {
        val srvPort = ensureStarted()
        if (srvPort <= 0) {
            return spec.fallbackPosterUrl
                ?: spec.posterPath?.let { "$IMAGE_BASE/w500$it" }
        }
        return "http://127.0.0.1:$srvPort/poster?${spec.toQueryString()}"
    }

    /** Convenience helper for cards that already know title + optional fallback scraped image. */
    fun buildFastCardPoster(
        title: String,
        year: Int? = null,
        isTv: Boolean = false,
        logoLang: String = "en",
        displayLang: String = "auto",
        scrapedPosterUrl: String? = null,
        tmdbQuick: TmdbQuickMeta? = null,
        imdbId: String? = null
    ): String? {
        val resolved = tmdbQuick
            ?: if (!imdbId.isNullOrBlank()) null else null
        return buildPosterUrl(
            PosterRequestSpec(
                tmdbId = resolved?.id,
                isTv = isTv,
                queryTitle = if (resolved == null) title else null,
                year = resolved?.year ?: year,
                imdbId = imdbId,
                logoLang = logoLang,
                displayLang = displayLang,
                topBadge = "auto",
                fallbackPosterUrl = resolved?.directPosterUrl("w500") ?: scrapedPosterUrl,
                posterPath = resolved?.posterPath,
                genre = resolved?.genreName,
                rating = resolved?.voteAverage
            )
        )
    }

    @Synchronized
    private fun ensureStarted(): Int {
        val existing = serverSocket
        if (existing != null && !existing.isClosed && port > 0) return port
        return runCatching {
            val ss = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            port = ss.localPort
            thread(name = "maxx-poster-accept", isDaemon = true) {
                while (!ss.isClosed) {
                    try {
                        val client = ss.accept()
                        workerPool.execute {
                            try {
                                handleClient(client)
                            } catch (_: Throwable) {
                                runCatching { client.close() }
                            }
                        }
                    } catch (_: Throwable) {
                        if (ss.isClosed) break
                    }
                }
            }
            port
        }.getOrDefault(-1)
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.use { sock ->
                sock.soTimeout = 10_000
                val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                val reqLine = reader.readLine() ?: return
                while (true) {
                    val h = reader.readLine() ?: break
                    if (h.isBlank()) break
                }
                val parts = reqLine.split(" ")
                val method = parts.getOrNull(0)?.uppercase().orEmpty()
                val rawTarget = parts.getOrNull(1) ?: return
                val isHead = method == "HEAD"

                if (!rawTarget.startsWith("/poster")) {
                    writeResponse(sock, "404 Not Found", "text/plain", ByteArray(0), isHead)
                    return
                }

                val query = rawTarget.substringAfter('?', "")
                val params = parseQuery(query)
                val fallback = params["img"]?.takeIf { it.startsWith("http") }

                val bytes = resolveOrRenderBytes(query, params)
                if (bytes != null && bytes.isNotEmpty()) {
                    val contentType = detectImageMime(bytes)
                    writeResponse(sock, "200 OK", contentType, bytes, isHead)
                } else if (!fallback.isNullOrBlank()) {
                    writeRedirect(sock, fallback)
                } else {
                    writeResponse(sock, "404 Not Found", "text/plain", ByteArray(0), isHead)
                }
            }
        } catch (_: Throwable) {
            // Client (e.g. Coil) cancelled/closed socket mid-scroll (Broken pipe / ECONNRESET) — safe to ignore.
        }
    }

    private fun resolveOrRenderBytes(canonKey: String, params: Map<String, String>): ByteArray? {
        val keyHash = SharedTmdbClient.sha1Hex(canonKey)
        val cacheFile = posterCacheDir?.let { File(it, "v2_$keyHash.webp") }
        if (cacheFile != null && cacheFile.exists()) {
            val age = System.currentTimeMillis() - cacheFile.lastModified()
            if (age in 0 until CACHE_TTL_MS && cacheFile.length() > 100L) {
                runCatching { return cacheFile.readBytes() }
            }
        }

        val existingFuture = inFlight[keyHash]
        if (existingFuture != null) {
            return runCatching { existingFuture.get(12, TimeUnit.SECONDS) }.getOrNull()
        }

        val createdFuture = CompletableFuture<ByteArray?>()
        val prev = inFlight.putIfAbsent(keyHash, createdFuture)
        if (prev != null) {
            return runCatching { prev.get(12, TimeUnit.SECONDS) }.getOrNull()
        }

        return try {
            val result = renderPosterBytes(params)
            if (result != null && result.isNotEmpty() && cacheFile != null) {
                runCatching {
                    val tmp = File(cacheFile.parentFile, "v2_$keyHash.tmp")
                    tmp.writeBytes(result)
                    tmp.renameTo(cacheFile)
                }
            }
            createdFuture.complete(result)
            result
        } catch (t: Throwable) {
            createdFuture.complete(null)
            null
        } finally {
            inFlight.remove(keyHash)
        }
    }

    private fun renderPosterBytes(params: Map<String, String>): ByteArray? {
        val isTv = params["type"].equals("tv", ignoreCase = true)
        val logoLang = params["logo"]?.ifBlank { "en" } ?: "en"
        val fallbackLang = params["fallback"]?.ifBlank { "en" } ?: "en"
        val displayLangOpt = params["lang"] ?: "auto"
        val topOpt = params["top"] ?: "auto"
        val width = params["w"]?.toIntOrNull()?.coerceIn(180, 750) ?: 360
        val scrapedImg = params["img"]?.takeIf { it.startsWith("http") }

        var tmdbId = params["tmdb"]?.toIntOrNull()?.takeIf { it > 0 }
        var quick: TmdbQuickMeta? = tmdbId?.let { SharedTmdbClient.getCachedQuickById(it, isTv) }

        if (tmdbId == null) {
            val q = params["q"].orEmpty()
            val y = params["y"]?.toIntOrNull()
            val imdb = params["imdb"]
            if (q.isNotBlank() || !imdb.isNullOrBlank()) {
                quick = SharedTmdbClient.matchCardBlocking(q, y, logoLang, isTv, imdb)
                tmdbId = quick?.id
            }
        }

        if (tmdbId != null && tmdbId > 0) {
            // Pull slim detail & images (~10KB, or 0KB if full detail was already cached)
            val detail = SharedTmdbClient.getPosterMetaBlocking(tmdbId, isTv)
            val images = detail?.images ?: SharedTmdbClient.getImagesBlocking(tmdbId, isTv)
            val defaultPosterPath = detail?.posterPath ?: quick?.posterPath ?: params["poster"]
            val artwork = PosterRenderer.selectArtwork(
                images = images,
                defaultPosterPath = defaultPosterPath,
                logoLang = logoLang,
                fallbackLang = fallbackLang,
                forcedPosterPath = params["poster"]
            )

            if (artwork != null) {
                val psize = if (width <= 342) "w342" else "w500"
                val posterBytes = fetchBytes("$IMAGE_BASE/$psize${artwork.posterPath}")
                if (posterBytes != null) {
                    val logoBytes = artwork.logoPath?.let { fetchBytes("$IMAGE_BASE/w300$it") }
                    val genreLine = detail?.genres?.firstOrNull()?.name ?: quick?.genreName ?: params["genre"]
                    val rating = detail?.voteAverage ?: quick?.voteAverage ?: params["rating"]?.toDoubleOrNull()
                    val voteCount = detail?.voteCount ?: quick?.voteCount ?: if (rating != null && rating > 0) 10 else 0
                    val langInput = when (displayLangOpt.lowercase()) {
                        "0", "off", "false", "no", "none", "hide" -> null
                        "auto", "" -> detail?.originalLanguage ?: quick?.originalLanguage
                        else -> displayLangOpt
                    }
                    val formattedLangBadge = SharedTmdbClient.formatLanguageBadge(langInput).ifBlank { null }
                    val topBadge = when (topOpt.lowercase()) {
                        "0", "off", "false", "no", "none", "hide" -> null
                        "auto", "" -> formattedLangBadge ?: if (detail != null || quick != null) {
                            val rank = SharedTmdbClient.getTrendingRankBlocking(tmdbId, isTv)
                            PosterRenderer.autoTopBadge(
                                isTv = isTv,
                                releaseDate = detail?.resolvedDate() ?: quick?.releaseDate,
                                lastAirDate = detail?.lastAirDate ?: quick?.lastAirDate,
                                status = detail?.status ?: quick?.status,
                                showType = detail?.showType ?: quick?.showType,
                                trendingRank = rank
                            ).ifBlank { null }
                        } else null
                        else -> topOpt
                    }
                    val titleText = detail?.resolvedTitle()?.ifBlank { null }
                        ?: quick?.title?.ifBlank { null }
                        ?: params["q"].orEmpty()

                    PosterRenderer.renderTmdbPoster(
                        posterBytes = posterBytes,
                        logoBytes = logoBytes,
                        artwork = artwork,
                        title = titleText,
                        genreLine = genreLine,
                        rating = rating,
                        voteCount = voteCount,
                        displayLanguage = null,
                        topBadge = topBadge,
                        targetW = width
                    )?.let { return it }
                }
            }
        }

        val customTop = topOpt.takeIf { it.lowercase() !in setOf("auto", "0", "off", "false", "no", "none", "hide", "") }
        val formattedFallbackLang = SharedTmdbClient.formatLanguageBadge(displayLangOpt).ifBlank { null }
        val resolvedFallbackTop = customTop ?: formattedFallbackLang

        // Fallback: legacy scraped poster + formatted language at Top Badge only
        if (scrapedImg != null) {
            val rawBytes = fetchBytes(scrapedImg) ?: return null
            return PosterRenderer.renderLegacyPoster(rawBytes, langBadge = null, topBadge = resolvedFallbackTop, targetW = width) ?: rawBytes
        }

        // Last-resort card render when a release title did not match TMDB and has no scraped thumbnail
        val fallbackTitle = params["q"]?.trim()?.takeIf { it.isNotBlank() }
        if (fallbackTitle != null) {
            return PosterRenderer.renderFallbackTextPoster(fallbackTitle, langBadge = null, topBadge = resolvedFallbackTop, targetW = width)
        }

        return null
    }

    private fun fetchBytes(url: String): ByteArray? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36")
            .build()
        return runCatching {
            SharedTmdbClient.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = resp.body.bytes()
                if (bytes.size > 5 * 1024 * 1024) null else bytes
            }
        }.getOrNull()
    }

    private fun detectImageMime(bytes: ByteArray): String {
        if (bytes.size >= 12 && bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte()) return "image/webp"
        if (bytes.size >= 4 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte()) return "image/png"
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) return "image/jpeg"
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        return opts.outMimeType ?: "image/webp"
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = runCatching { URLDecoder.decode(pair.substring(0, eq), "UTF-8") }.getOrDefault(pair.substring(0, eq))
                val v = runCatching { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") }.getOrDefault(pair.substring(eq + 1))
                out[k] = v
            }
        }
        return out
    }

    private fun writeResponse(sock: Socket, status: String, contentType: String, body: ByteArray, isHead: Boolean = false) {
        runCatching {
            val hdr = buildString {
                append("HTTP/1.1 ").append(status).append("\r\n")
                append("Content-Type: ").append(contentType).append("\r\n")
                append("Content-Length: ").append(body.size).append("\r\n")
                append("Cache-Control: public, max-age=604800\r\n")
                append("Connection: close\r\n\r\n")
            }.toByteArray(Charsets.US_ASCII)
            val os = sock.getOutputStream()
            os.write(hdr)
            if (!isHead && body.isNotEmpty()) os.write(body)
            os.flush()
        }
    }

    private fun writeRedirect(sock: Socket, location: String) {
        runCatching {
            val hdr = buildString {
                append("HTTP/1.1 302 Found\r\n")
                append("Location: ").append(location).append("\r\n")
                append("Content-Length: 0\r\n")
                append("Connection: close\r\n\r\n")
            }.toByteArray(Charsets.US_ASCII)
            val os = sock.getOutputStream()
            os.write(hdr)
            os.flush()
        }
    }
}
