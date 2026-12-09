package com.specialitystream

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.specialitystream.crypto.TweetNaclFast
import java.nio.ByteBuffer
import java.nio.ByteOrder

object VidLinkHelper {
    private const val KEY_HEX = "c75136c5668bbfe65a7ecad431a745db68b5f381555b38d8f6c699449cf11fcd"

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
        "Origin" to "https://vidlink.pro",
        "Referer" to "https://vidlink.pro/",
        "Accept" to "application/json, text/plain, */*"
    )

    private fun hexToBytes(hex: String): ByteArray {
        val bytes = ByteArray(hex.length / 2)
        for (i in 0 until hex.length step 2) {
            bytes[i / 2] = hex.substring(i, i + 2).toInt(16).toByte()
        }
        return bytes
    }

    private fun base64UrlEncode(input: ByteArray): String {
        val table = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        val sb = StringBuilder()
        var i = 0
        while (i < input.size) {
            val b1 = input[i++].toInt() and 0xFF
            if (i < input.size) {
                val b2 = input[i++].toInt() and 0xFF
                if (i < input.size) {
                    val b3 = input[i++].toInt() and 0xFF
                    sb.append(table[b1 shr 2])
                    sb.append(table[((b1 and 0x03) shl 4) or (b2 shr 4)])
                    sb.append(table[((b2 and 0x0F) shl 2) or (b3 shr 6)])
                    sb.append(table[b3 and 0x3F])
                } else {
                    sb.append(table[b1 shr 2])
                    sb.append(table[((b1 and 0x03) shl 4) or (b2 shr 4)])
                    sb.append(table[(b2 and 0x0F) shl 2])
                }
            } else {
                sb.append(table[b1 shr 2])
                sb.append(table[(b1 and 0x03) shl 4])
            }
        }
        return sb.toString()
    }

    fun encryptToken(mediaId: String): String {
        val key = hexToBytes(KEY_HEX)
        val nonce = ByteArray(24)
        val timestamp = (System.currentTimeMillis() / 1000) + 480

        val mediaBytes = mediaId.toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(mediaBytes.size + 8).order(ByteOrder.BIG_ENDIAN)
        buf.put(mediaBytes)
        buf.putLong(timestamp)
        val message = buf.array()

        val box = TweetNaclFast.SecretBox(key)
        val cipher = box.box(message, nonce)

        val fullPayload = ByteArray(nonce.size + cipher.size)
        System.arraycopy(nonce, 0, fullPayload, 0, nonce.size)
        System.arraycopy(cipher, 0, fullPayload, nonce.size, cipher.size)

        return base64UrlEncode(fullPayload)
    }

    suspend fun getStream(
        tmdbId: Long,
        season: Int?,
        episode: Int?,
        callback: (ExtractorLink) -> Unit,
        subtitleCallback: (SubtitleFile) -> Unit
    ): Boolean {
        val seenUrls = mutableSetOf<String>()
        val seenCaptions = mutableSetOf<String>()
        var found = false

        // Prefer dash-hevc (live Hakunaymatata DASH MPD + Edge-Cache-Cookie), then standard for direct MP4/HLS
        for (env in listOf("dash-hevc", "standard")) {
            try {
                if (fetchStreamForEnv(tmdbId, season, episode, env, seenUrls, seenCaptions, callback, subtitleCallback)) {
                    found = true
                }
            } catch (_: Exception) {
            }
        }
        return found
    }

    private fun buildStreamHeaders(rawHeaders: Map<String, String>?): Map<String, String> {
        val merged = mutableMapOf<String, String>()
        rawHeaders?.forEach { (k, v) -> merged[k] = v }
        if (!merged.keys.any { it.equals("User-Agent", ignoreCase = true) }) {
            merged["User-Agent"] = headers["User-Agent"]!!
        }
        if (!merged.keys.any { it.equals("Referer", ignoreCase = true) }) {
            merged["Referer"] = "https://vidlink.pro/"
        }
        if (!merged.keys.any { it.equals("Origin", ignoreCase = true) }) {
            merged["Origin"] = "https://vidlink.pro"
        }
        return merged
    }

    private fun isPlayableDirectUrl(url: String): Boolean {
        val lower = url.lowercase()
        if (lower.contains("ailok.pe/info/") || lower.endsWith(".htm") || lower.endsWith(".html")) {
            return false
        }
        if (lower.contains(".htm-")) return false
        return true
    }

    private suspend fun fetchStreamForEnv(
        tmdbId: Long,
        season: Int?,
        episode: Int?,
        playbackEnv: String,
        seenUrls: MutableSet<String>,
        seenCaptions: MutableSet<String>,
        callback: (ExtractorLink) -> Unit,
        subtitleCallback: (SubtitleFile) -> Unit
    ): Boolean {
        val token = encryptToken(tmdbId.toString())
        val url = if (season != null && episode != null) {
            "https://vidlink.pro/api/b/tv/$token/$season/$episode?multiLang=1"
        } else {
            "https://vidlink.pro/api/b/movie/$token?multiLang=1"
        }

        val reqHeaders = headers + mapOf("X-Playback-Environment" to playbackEnv)
        val response = app.get(url, headers = reqHeaders, timeout = 10)
        if (response.code !in 200..299) return false

        val data = parseJson<VidlinkResponse>(response.text)
        val stream = data.stream ?: return false
        var found = false

        // 1. Primary playlist (DASH MPD or HLS M3U8)
        val playlist = stream.playlist
        if (!playlist.isNullOrBlank() && seenUrls.add(playlist)) {
            val isDash = stream.deliveryType.equals("dash", ignoreCase = true) ||
                stream.type.equals("dash", ignoreCase = true) ||
                playlist.contains(".mpd", ignoreCase = true)
            val linkHeaders = buildStreamHeaders(stream.playlistHeaders)
            val refererVal = linkHeaders["Referer"] ?: linkHeaders["referer"] ?: "https://vidlink.pro/"

            callback(
                newExtractorLink(
                    source = "VidLink",
                    name = if (isDash) "VidLink Auto (DASH)" else "VidLink Auto (HLS)",
                    url = playlist,
                    type = if (isDash) ExtractorLinkType.DASH else ExtractorLinkType.M3U8
                ) {
                    this.referer = refererVal
                    this.headers = linkHeaders
                }
            )
            found = true
        }

        // 2. Alternate audio/stream tracks if present
        stream.alternates?.forEach { (altKey, alt) ->
            val altPlaylist = alt.playlist ?: return@forEach
            if (!seenUrls.add(altPlaylist)) return@forEach
            val isDash = alt.type.equals("dash", ignoreCase = true) || altPlaylist.contains(".mpd", ignoreCase = true)
            val linkHeaders = buildStreamHeaders(alt.headers)
            val refererVal = linkHeaders["Referer"] ?: linkHeaders["referer"] ?: "https://vidlink.pro/"
            val label = alt.label ?: alt.language ?: altKey

            callback(
                newExtractorLink(
                    source = "VidLink",
                    name = "VidLink ($label)",
                    url = altPlaylist,
                    type = if (isDash) ExtractorLinkType.DASH else ExtractorLinkType.M3U8
                ) {
                    this.referer = refererVal
                    this.headers = linkHeaders
                }
            )
            found = true
        }

        // 3. Direct qualities (filtering out non-playable HTML/info decoy links)
        stream.qualities?.forEach { (resKey, q) ->
            val qUrl = q.url ?: return@forEach
            if (!isPlayableDirectUrl(qUrl) || !seenUrls.add(qUrl)) return@forEach
            val qualityInt = resKey.toIntOrNull() ?: Qualities.Unknown.value
            val isHls = qUrl.contains(".m3u8", ignoreCase = true)
            val isDash = qUrl.contains(".mpd", ignoreCase = true)
            val codec = if (!q.codecName.isNullOrBlank()) " (${q.codecName})" else ""
            val playerHeaders = buildStreamHeaders(q.headers)
            val refererVal = playerHeaders["Referer"] ?: playerHeaders["referer"] ?: "https://vidlink.pro/"

            callback(
                newExtractorLink(
                    source = "VidLink",
                    name = "VidLink ${resKey}p$codec",
                    url = qUrl,
                    type = when {
                        isDash -> ExtractorLinkType.DASH
                        isHls -> ExtractorLinkType.M3U8
                        else -> ExtractorLinkType.VIDEO
                    }
                ) {
                    this.referer = refererVal
                    this.headers = playerHeaders
                    this.quality = qualityInt
                }
            )
            found = true
        }

        // 4. Captions / Subtitles
        stream.captions?.forEach { cap ->
            val capUrl = cap.url ?: return@forEach
            if (!seenCaptions.add(capUrl)) return@forEach
            val lang = cap.language?.ifBlank { "English" } ?: "English"
            subtitleCallback(
                SubtitleFile(
                    lang = lang,
                    url = capUrl
                )
            )
        }

        return found
    }
}
