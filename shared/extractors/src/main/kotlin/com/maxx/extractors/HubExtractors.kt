package com.maxx.extractors

import android.util.Base64
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.JsUnpacker
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URI
import java.net.URLDecoder
import java.util.Collections

/**
 * Shared extractor chain for HDHub4u and 4KHDHub:
 * - greenmotors / gadgetsweb ROT13+Base64 redirectors (`?id=...`)
 * - hblinks archive pages
 * - hubdrive (`/file/...` and `/packs/...`)
 * - hubcloud -> gamerxyt (FSL, FSLv2, T3 via non-body HEAD/302, hbplay base64, verified PixelDrain)
 * - hubcdn (`reurl` base64 -> `?link=...` direct R2)
 * - hdplay4u (`window.__PA_PLAY__` XOR unseal -> `#EXTM3U`)
 * - hdstream4u / FileLions packed JS HLS embeds
 */
object HubExtractors {
    private val mapper = ObjectMapper()
    private val O_REGEX = Regex("""s\(\s*'o'\s*,\s*'([^']+)'""")
    private val REURL_REGEX = Regex("""var\s+reurl\s*=\s*["']([^"']+)["']""")
    private val PA_KEY_REGEX = Regex("""__PA_SEAL_KEY__\s*=\s*["']([^"']+)["']""")
    private val PA_PLAY_REGEX = Regex("""window\.__PA_PLAY__\s*=\s*(\{.*?\});""", RegexOption.DOT_MATCHES_ALL)
    private val STREAM_URL_REGEX = Regex("""https?://[^\s"'<>]+\.(?:m3u8|txt|mp4|mkv)(?:\?[^\s"'<>]*)?""")
    private val B64_FLAGS = Base64.DEFAULT

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val defaultHeaders = mapOf(
        "User-Agent" to UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
    )

    suspend fun resolveAll(
        links: List<Pair<String, String>>,
        referer: String,
        sourceName: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (links.isEmpty()) return false
        val visited = Collections.synchronizedSet(HashSet<String>())
        val emitted = Collections.synchronizedSet(HashSet<String>())
        var found = false

        links.distinctBy { it.first }.amap { (url, label) ->
            resolveUrl(
                rawUrl = url,
                label = label,
                referer = referer,
                sourceName = sourceName,
                depth = 0,
                visited = visited,
                emitted = emitted
            ) { link ->
                found = true
                callback(link)
            }
        }
        return found
    }

    private suspend fun resolveUrl(
        rawUrl: String,
        label: String,
        referer: String,
        sourceName: String,
        depth: Int,
        visited: MutableSet<String>,
        emitted: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val url = rawUrl.trim()
        if (depth > 6 || url.isBlank() || !url.startsWith("http") || !visited.add(url)) return
        val host = runCatching { URI(url).host.orEmpty().lowercase() }.getOrDefault("")

        when {
            host.contains("greenmotors") || host.contains("gadgetsweb") || host.contains("taazablog") ||
                (url.contains("?id=") && !host.contains("hubcloud") && !host.contains("pixel")) -> {
                val unwrapped = unwrapRedirector(url, referer) ?: return
                resolveUrl(unwrapped, label, url, sourceName, depth + 1, visited, emitted, callback)
            }

            host.contains("hblinks") -> {
                val doc = runCatching { app.get(url, referer = referer, headers = defaultHeaders).document }.getOrNull()
                    ?: return
                val subLinks = doc.select(".entry-content a[href], main a[href], a[href]")
                    .map { it.attr("href").trim() }
                    .filter { h ->
                        h.startsWith("http") && !h.contains("hblinks") &&
                            listOf("hubcloud", "hubdrive", "hubcdn", "gdflix", "vcloud", "gofile", "greenmotors").any {
                                h.contains(it, ignoreCase = true)
                            }
                    }
                    .distinct()
                subLinks.amap { sub ->
                    resolveUrl(sub, label, url, sourceName, depth + 1, visited, emitted, callback)
                }
            }

            host.contains("hubdrive") -> {
                resolveHubDrive(url, label, referer, sourceName, depth, visited, emitted, callback)
            }

            host.contains("hubcdn") -> {
                resolveHubCdn(url, label, referer, sourceName, emitted, callback)
            }

            host.contains("hubcloud") -> {
                resolveHubCloud(url, label, referer, sourceName, emitted, callback)
            }

            host.contains("hdplay4u") -> {
                resolveHdPlay4u(url, label, referer, sourceName, emitted, callback)
            }

            host.contains("hdstream4u") -> {
                resolvePackedEmbed(url, label, referer, sourceName, emitted, callback)
            }

            host.contains("hbplay.pages.dev") -> {
                extractQueryParam(url, "u")?.let { b64 ->
                    val target = decodeBase64(b64)?.trim()
                    if (!target.isNullOrBlank() && target.startsWith("http") && emitted.add(target)) {
                        emitVideoLink(sourceName, "$label (Direct)", target, referer, inferQuality(target, label), false, callback)
                    }
                }
            }

            else -> {
                runCatching {
                    loadExtractor(url, referer, {}) { link ->
                        if (emitted.add(link.url)) callback(link)
                    }
                }
            }
        }
    }

    /** Decode greenmotors / gadgetsweb / taazablog `s('o',...)` ROT13+Base64 payload. */
    suspend fun unwrapRedirector(url: String, referer: String): String? {
        val text = runCatching { app.get(url, referer = referer, headers = defaultHeaders).text }.getOrNull() ?: return null
        val encodedO = O_REGEX.find(text)?.groupValues?.get(1) ?: return extractRParam(text)
        return runCatching {
            val step1 = String(Base64.decode(encodedO, B64_FLAGS), Charsets.UTF_8)
            val step2 = String(Base64.decode(step1, B64_FLAGS), Charsets.UTF_8)
            val rot = rot13(step2)
            val jsonStr = String(decodeBase64Bytes(rot), Charsets.UTF_8)
            val innerO = mapper.readTree(jsonStr).path("o").asText("")
            if (innerO.isBlank()) null else String(decodeBase64Bytes(innerO), Charsets.UTF_8).trim()
        }.getOrNull()
    }

    private fun extractRParam(html: String): String? {
        val rawUrl = REURL_REGEX.find(html)?.groupValues?.get(1) ?: return null
        val rVal = extractQueryParam(rawUrl, "r") ?: return rawUrl
        return decodeBase64(rVal)
    }

    private suspend fun resolveHubDrive(
        url: String,
        label: String,
        referer: String,
        sourceName: String,
        depth: Int,
        visited: MutableSet<String>,
        emitted: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val doc = runCatching { app.get(url, referer = referer, headers = defaultHeaders).document }.getOrNull() ?: return
        val baseUri = runCatching { URI(url).let { "${it.scheme}://${it.host}" } }.getOrDefault("")
        if (url.contains("/packs/")) {
            val fileLinks = doc.select("a[href*='/file/']")
                .map { a ->
                    val h = a.attr("href").trim()
                    if (h.startsWith("/")) "$baseUri$h" else h
                }
                .distinct()
                .take(12)
            fileLinks.amap { fUrl ->
                resolveUrl(fUrl, label, url, sourceName, depth + 1, visited, emitted, callback)
            }
            return
        }

        val downstream = doc.select("a[href]")
            .map { it.attr("href").trim() to it.text().trim() }
            .filter { (h, _) ->
                h.startsWith("http") &&
                    (h.contains("hubcloud", true) || h.contains("gdflix", true) ||
                        h.contains("hubcdn", true) || h.contains("workers.dev", true))
            }
            .distinctBy { it.first }
        downstream.amap { (h, t) ->
            if (h.contains("workers.dev", true) || h.contains(".mkv", true) || h.contains(".mp4", true)) {
                if (emitted.add(h)) {
                    emitVideoLink(sourceName, "$label ($t)", h, url, inferQuality(h, label), false, callback)
                }
            } else {
                resolveUrl(h, label.ifBlank { t }, url, sourceName, depth + 1, visited, emitted, callback)
            }
        }
    }

    private suspend fun resolveHubCdn(
        url: String,
        label: String,
        referer: String,
        sourceName: String,
        emitted: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val doc = runCatching { app.get(url, referer = referer, headers = defaultHeaders).document }.getOrNull() ?: return
        val html = doc.html()
        var direct: String? = null

        REURL_REGEX.find(html)?.groupValues?.get(1)?.let { reurl ->
            val rParam = extractQueryParam(reurl, "r")
            val decoded = if (rParam != null) decodeBase64(rParam) else reurl
            if (decoded != null) {
                direct = extractQueryParam(decoded, "link") ?: decoded.takeIf { !it.contains("inventoryidea") }
            }
        }
        if (direct == null) {
            direct = doc.selectFirst("a#vd, a[href*='.r2.dev'], a[href*='pub-']")?.attr("href")?.trim()
        }
        val finalUrl = direct?.takeIf { it.startsWith("http") } ?: return
        if (emitted.add(finalUrl)) {
            emitVideoLink(sourceName, "$label (HubCDN)", finalUrl, "", inferQuality(finalUrl, label), false, callback)
        }
    }

    private suspend fun resolveHubCloud(
        url: String,
        label: String,
        referer: String,
        sourceName: String,
        emitted: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val doc1 = runCatching { app.get(url, referer = referer, headers = defaultHeaders).document }.getOrNull() ?: return
        val genHref = doc1.select("a#download, a[href*='hubcloud.php'], a[href*='gamerxyt']")
            .firstOrNull { !it.attr("href").isNullOrBlank() }
            ?.attr("href")
            ?.trim()
            ?: doc1.select("a").firstOrNull {
                it.text().contains("Generate Direct Download Link", ignoreCase = true)
            }?.attr("href")?.trim()
            ?: return

        val step2Url = resolveRelative(url, genHref)
        val doc2 = runCatching { app.get(step2Url, referer = url, headers = defaultHeaders).document }.getOrNull() ?: return

        val buttons = doc2.select("a[href]")
        buttons.amap { a ->
            val href = a.attr("href").trim()
            val btnText = a.text().trim()
            if (!href.startsWith("http")) return@amap

            when {
                href.contains("t3dl.php") -> {
                    val redirected = resolveRedirectOnly(href, step2Url)
                    if (!redirected.isNullOrBlank() && emitted.add(redirected)) {
                        emitVideoLink(sourceName, "$label [T3 Server]", redirected, "", inferQuality(redirected, label), false, callback)
                    }
                }

                btnText.contains("FSL", ignoreCase = true) ||
                    href.contains("r2.cloudflarestorage.com") ||
                    href.contains(".mkv", ignoreCase = true) ||
                    href.contains(".mp4", ignoreCase = true) -> {
                    if (emitted.add(href)) {
                        val tag = btnText.removePrefix("Download ").ifBlank { "FSL" }
                        emitVideoLink(sourceName, "$label $tag", href, "", inferQuality(href, label), false, callback)
                    }
                }

                href.contains("hbplay.pages.dev") -> {
                    extractQueryParam(href, "u")?.let { b64 ->
                        decodeBase64(b64)?.takeIf { it.startsWith("http") }?.let { direct ->
                            if (emitted.add(direct)) {
                                emitVideoLink(sourceName, "$label [HBPlay Direct]", direct, "", inferQuality(direct, label), false, callback)
                            }
                        }
                    }
                }

                href.contains("pixeldrain.") -> {
                    val fileId = Regex("""/u/([A-Za-z0-9]+)""").find(href)?.groupValues?.get(1)
                    if (fileId != null) {
                        val apiUrl = "https://pixeldrain.dev/api/file/$fileId?download"
                        val ok = runCatching { app.head(apiUrl, headers = defaultHeaders).code in 200..299 }.getOrDefault(false)
                        if (ok && emitted.add(apiUrl)) {
                            emitVideoLink(sourceName, "$label [PixelDrain]", apiUrl, href, inferQuality(label, label), false, callback)
                        }
                    }
                }
            }
        }
    }

    private suspend fun resolveHdPlay4u(
        url: String,
        label: String,
        referer: String,
        sourceName: String,
        emitted: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val html = runCatching { app.get(url, referer = referer, headers = defaultHeaders).text }.getOrNull() ?: return
        val sealKey = PA_KEY_REGEX.find(html)?.groupValues?.get(1) ?: "pa4u-stream-seal-v1"
        val playJsonStr = PA_PLAY_REGEX.find(html)?.groupValues?.get(1) ?: return
        val root = runCatching { mapper.readTree(playJsonStr) }.getOrNull() ?: return

        val streams = root.path("streams")
        if (streams.isArray) {
            for (st in streams) {
                val sealedUrl = st.path("m3u8_url").asText("")
                val m3u8Url = unsealPaUrl(sealedUrl, sealKey) ?: continue
                if (!m3u8Url.startsWith("http") || !emitted.add(m3u8Url)) continue
                val streamLabel = st.path("label").asText("").takeIf { it.isNotBlank() } ?: label
                emitVideoLink(
                    sourceName = "$sourceName (HDPlay4u)",
                    name = "$streamLabel [Multi-Audio HLS]",
                    url = m3u8Url,
                    referer = "https://hdplay4u.tv/",
                    quality = inferQuality(streamLabel, label),
                    isM3u8 = true,
                    callback = callback
                )
            }
        }
    }

    /** Unseal `pa!~<base64url>` payload from HDPlay4u via cyclic UTF-8 XOR. */
    fun unsealPaUrl(sealed: String, key: String): String? {
        if (!sealed.startsWith("pa!~")) return sealed.takeIf { it.startsWith("http") }
        val b64 = sealed.removePrefix("pa!~")
        val decoded = decodeBase64Bytes(b64, urlSafe = true)
        if (decoded.isEmpty() || key.isEmpty()) return null
        val keyBytes = key.toByteArray(Charsets.UTF_8)
        val out = ByteArray(decoded.size)
        for (i in decoded.indices) {
            out[i] = (decoded[i].toInt() xor keyBytes[i % keyBytes.size].toInt()).toByte()
        }
        return String(out, Charsets.UTF_8).trim().takeIf { it.startsWith("http") }
    }

    private suspend fun resolvePackedEmbed(
        url: String,
        label: String,
        referer: String,
        sourceName: String,
        emitted: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val doc = runCatching { app.get(url, referer = referer, headers = defaultHeaders).document }.getOrNull() ?: return
        val embedBase = runCatching { URI(url).let { "${it.scheme}://${it.host}/" } }.getOrDefault(referer)
        for (script in doc.select("script")) {
            val data = script.data()
            if (!data.contains("eval(function(p,a,c,k,e")) continue
            val unpacked = JsUnpacker(data).let { if (it.detect()) it.unpack() else null } ?: continue
            val candidate = STREAM_URL_REGEX.findAll(unpacked)
                .map { it.value }
                .firstOrNull { !it.endsWith(".jpg") && !it.endsWith(".png") && !it.contains("thumb") }
                ?: Regex("""["']([^"']*master\.(?:m3u8|txt)[^"']*)["']""").find(unpacked)?.groupValues?.get(1)?.let {
                    if (it.startsWith("/")) "${embedBase.trimEnd('/')}$it" else it
                }
            if (!candidate.isNullOrBlank() && emitted.add(candidate)) {
                emitVideoLink(sourceName, "$label [PLYR-2 HLS]", candidate, embedBase, inferQuality(candidate, label), true, callback)
                return
            }
        }
    }

    private suspend fun resolveRedirectOnly(url: String, referer: String): String? {
        val headResp = runCatching {
            app.head(url, referer = referer, headers = defaultHeaders, allowRedirects = true)
        }.getOrNull()
        if (headResp != null && headResp.url != url && headResp.url.startsWith("http") && headResp.code in 200..399) {
            return headResp.url
        }
        val noRedir = runCatching {
            app.get(url, referer = referer, headers = defaultHeaders, allowRedirects = false)
        }.getOrNull()
        val loc = noRedir?.headers?.get("location") ?: noRedir?.headers?.get("Location")
        return loc?.trim()?.takeIf { it.startsWith("http") }
    }

    private suspend fun emitVideoLink(
        sourceName: String,
        name: String,
        url: String,
        referer: String,
        quality: Int,
        isM3u8: Boolean,
        callback: (ExtractorLink) -> Unit
    ) {
        callback(
            newExtractorLink(
                source = sourceName,
                name = name.ifBlank { sourceName },
                url = url,
                type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = referer
                this.quality = quality
                if (referer.isNotBlank()) {
                    val origin = runCatching { URI(referer).let { "${it.scheme}://${it.host}" } }.getOrNull()
                    if (origin != null) {
                        this.headers = mapOf("Origin" to origin, "User-Agent" to UA)
                    }
                }
            }
        )
    }

    fun inferQuality(text: String, label: String = ""): Int {
        val combined = "$label $text"
        return when {
            Regex("""(?i)\b(2160p|4k|uhd)\b""").containsMatchIn(combined) -> Qualities.P2160.value
            Regex("""(?i)\b1080p\b""").containsMatchIn(combined) -> Qualities.P1080.value
            Regex("""(?i)\b720p\b""").containsMatchIn(combined) -> Qualities.P720.value
            Regex("""(?i)\b480p\b""").containsMatchIn(combined) -> Qualities.P480.value
            Regex("""(?i)\b360p\b""").containsMatchIn(combined) -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }
    }

    private fun extractQueryParam(url: String, key: String): String? {
        val q = url.substringAfter('?', "")
        if (q.isBlank()) return null
        for (pair in q.split('&')) {
            val idx = pair.indexOf('=')
            if (idx > 0 && pair.substring(0, idx) == key) {
                return runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }.getOrNull()
            }
        }
        return null
    }

    private fun decodeBase64(input: String): String? {
        val bytes = decodeBase64Bytes(input, urlSafe = false)
        return if (bytes.isEmpty()) null else String(bytes, Charsets.UTF_8)
    }

    private fun decodeBase64Bytes(input: String, urlSafe: Boolean = false): ByteArray {
        val clean = input.trim()
        val pad = clean + "=".repeat((4 - clean.length % 4) % 4)
        val flags = if (urlSafe) (Base64.URL_SAFE or Base64.NO_WRAP) else B64_FLAGS
        return runCatching { Base64.decode(pad, flags) }.getOrDefault(ByteArray(0))
    }

    private fun rot13(input: String): String = buildString(input.length) {
        for (c in input) {
            append(
                when (c) {
                    in 'a'..'m', in 'A'..'M' -> (c.code + 13).toChar()
                    in 'n'..'z', in 'N'..'Z' -> (c.code - 13).toChar()
                    else -> c
                }
            )
        }
    }

    private fun resolveRelative(base: String, target: String): String {
        if (target.startsWith("http")) return target
        return runCatching { URI(base).resolve(target).toString() }.getOrDefault(target)
    }
}
