package com.movierulz

import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.JsUnpacker
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URI
import java.util.Collections

/**
 * Resolves MovieRulz direct video embeds (vcdnlare, uperbox, easysyncr, minochinos/callistanise FileLions,
 * plus StreamWish/StreamTape/Dood fallback).
 */
object MovieRulzExtractors {
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val defaultHeaders = mapOf(
        "User-Agent" to UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
    )

    private val HLS_REGEX = Regex("""https?://[^\s"'<>]+(?:\.m3u8|master\.txt)[^\s"'<>]*""")

    suspend fun resolveAll(
        urls: List<String>,
        referer: String,
        sourceName: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (urls.isEmpty()) return false
        val emitted = Collections.synchronizedSet(HashSet<String>())
        var found = false

        urls.map { it.replace(Regex("\\s+"), "").trim() }
            .filter { it.startsWith("http") }
            .distinct()
            .amap { url ->
                resolveHost(url, referer, sourceName, emitted) { link ->
                    found = true
                    callback(link)
                }
            }
        return found
    }

    private suspend fun resolveHost(
        url: String,
        referer: String,
        sourceName: String,
        emitted: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val host = runCatching { URI(url).host.orEmpty().lowercase() }.getOrDefault("")
        when {
            host.contains("vcdnlare") -> {
                resolveVcdnlare(url, referer, sourceName, emitted, callback)
            }

            host.contains("uperbox") || host.contains("easysyncr") -> {
                val label = if (host.contains("uperbox")) "UperBox" else "EasySyncr"
                resolveTokenDownloadHost(url, label, referer, sourceName, emitted, callback)
            }

            host.contains("minochinos") || host.contains("callistanise") || host.contains("filelions") -> {
                if (!resolvePackedHls(url, "FileLions", referer, sourceName, emitted, callback)) {
                    fallbackLoadExtractor(url, referer, emitted, callback)
                }
            }

            else -> {
                if (!resolvePackedHls(url, host.substringBefore('.').replaceFirstChar { it.uppercase() }, referer, sourceName, emitted, callback)) {
                    fallbackLoadExtractor(url, referer, emitted, callback)
                }
            }
        }
    }

    private suspend fun resolveVcdnlare(
        url: String,
        referer: String,
        sourceName: String,
        emitted: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val doc = runCatching { app.get(url, referer = referer, headers = defaultHeaders).document }.getOrNull() ?: return
        val embedBase = baseOrigin(url)
        val src = doc.selectFirst("video source[src], source[src]")?.attr("src")?.trim()
            ?: Regex("""https?://[^\s"'<>]*vcdnx\.com/hls/[^\s"'<>]+""").find(doc.html())?.value
            ?: return

        if (emitted.add(src)) {
            emitM3u8(sourceName, "$sourceName (Streamlare)", src, "$embedBase/", Qualities.Unknown.value, callback)
        }
    }

    private suspend fun resolveTokenDownloadHost(
        url: String,
        hostLabel: String,
        referer: String,
        sourceName: String,
        emitted: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val step1Doc = runCatching { app.get(url, referer = referer, headers = defaultHeaders).document }.getOrNull() ?: return
        val step1Href = step1Doc.select("a[href*='/download'], a:contains(Download Now)")
            .firstOrNull { !it.attr("href").isNullOrBlank() }
            ?.attr("href")?.trim() ?: return
        val step2Url = resolveRelative(url, step1Href)

        val step2Doc = runCatching { app.get(step2Url, referer = url, headers = defaultHeaders).document }.getOrNull() ?: return
        val dlHref = step2Doc.select("a[href*='/dl?'], a:contains(Start Download)")
            .firstOrNull { !it.attr("href").isNullOrBlank() }
            ?.attr("href")?.trim() ?: return
        val dlUrl = resolveRelative(step2Url, dlHref)

        // Resolve only the 302 Location target so large video files are not downloaded into memory
        val finalUrl = resolveRedirectTarget(dlUrl, step2Url) ?: return
        if (emitted.add(finalUrl)) {
            callback(
                newExtractorLink(
                    source = sourceName,
                    name = "$sourceName ($hostLabel MP4)",
                    url = finalUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = baseOrigin(url) + "/"
                    this.quality = inferQuality(finalUrl)
                }
            )
        }
    }

    private suspend fun resolvePackedHls(
        url: String,
        hostLabel: String,
        referer: String,
        sourceName: String,
        emitted: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = runCatching { app.get(url, referer = referer, headers = defaultHeaders).document }.getOrNull() ?: return false
        val embedOrigin = baseOrigin(url)
        for (script in doc.select("script")) {
            val data = script.data()
            if (!data.contains("eval(function(p,a,c,k,e")) continue
            val unpacked = JsUnpacker(data).let { if (it.detect()) it.unpack() else null } ?: continue
            val hls = Regex(""""hls2"\s*:\s*"([^"]+)"""").find(unpacked)?.groupValues?.get(1)
                ?: Regex(""""hls4"\s*:\s*"([^"]+)"""").find(unpacked)?.groupValues?.get(1)
                ?: Regex(""""hls3"\s*:\s*"([^"]+)"""").find(unpacked)?.groupValues?.get(1)
                ?: HLS_REGEX.findAll(unpacked).map { it.value }.firstOrNull()
            if (!hls.isNullOrBlank() && hls.startsWith("http") && emitted.add(hls)) {
                emitM3u8(sourceName, "$sourceName ($hostLabel HLS)", hls, "$embedOrigin/", Qualities.Unknown.value, callback)
                return true
            }
        }
        return false
    }

    private suspend fun fallbackLoadExtractor(
        url: String,
        referer: String,
        emitted: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        runCatching {
            loadExtractor(url, referer, {}) { link ->
                if (emitted.add(link.url)) callback(link)
            }
        }
    }

    private suspend fun emitM3u8(
        source: String,
        name: String,
        url: String,
        referer: String,
        quality: Int,
        callback: (ExtractorLink) -> Unit
    ) {
        val origin = runCatching { URI(referer).let { "${it.scheme}://${it.host}" } }.getOrDefault("")
        callback(
            newExtractorLink(
                source = source,
                name = name,
                url = url,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = referer
                this.quality = quality
                if (origin.isNotBlank()) {
                    this.headers = mapOf("Origin" to origin, "User-Agent" to UA)
                }
            }
        )
    }

    private suspend fun resolveRedirectTarget(url: String, referer: String): String? {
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

    private fun baseOrigin(url: String): String =
        runCatching { URI(url).let { "${it.scheme}://${it.host}" } }.getOrDefault(url)

    private fun resolveRelative(base: String, href: String): String {
        if (href.startsWith("http")) return href
        return runCatching { URI(base).resolve(href).toString() }.getOrDefault(href)
    }

    private fun inferQuality(url: String): Int = when {
        url.contains("2160p", true) || url.contains("4k", true) -> Qualities.P2160.value
        url.contains("1080p", true) -> Qualities.P1080.value
        url.contains("720p", true) -> Qualities.P720.value
        url.contains("480p", true) -> Qualities.P480.value
        else -> Qualities.Unknown.value
    }
}
