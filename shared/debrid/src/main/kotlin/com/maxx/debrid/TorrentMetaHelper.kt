package com.maxx.debrid

import com.lagradost.cloudstream3.utils.Qualities
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.suspendCoroutine

internal object TorrentMetaHelper {
    private val delayScheduler by lazy {
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "maxx-debrid-timer").apply { isDaemon = true }
        }
    }

    /** Non-blocking suspend delay using standard JDK scheduler so no direct kotlinx.coroutines dep is needed. */
    suspend fun suspendPause(ms: Long) = suspendCoroutine<Unit> { cont ->
        delayScheduler.schedule({ cont.resumeWith(Result.success(Unit)) }, ms, TimeUnit.MILLISECONDS)
    }
    private val HEX_BTIH_REGEX = Regex("""urn:btih:([0-9a-fA-F]{40})(?:[&\s]|$)""")
    private val B32_BTIH_REGEX = Regex("""urn:btih:([A-Za-z2-7]{32})(?:[&\s]|$)""")
    private val DN_REGEX = Regex("""[?&]dn=([^&]+)""")
    private val VIDEO_EXTENSIONS = setOf("mkv", "mp4", "m4v", "avi", "mov", "webm", "ts", "wmv")
    private val TOKEN_SPLIT_REGEX = Regex("""[^a-z0-9]+""")

    /** Extract lowercase 40-char hex info-hash from a magnet URI (converting Base32 BTIH when needed). */
    fun extractInfoHash(magnetOrUrl: String?): String? {
        if (magnetOrUrl.isNullOrBlank()) return null
        HEX_BTIH_REGEX.find(magnetOrUrl)?.groupValues?.get(1)?.let {
            return it.lowercase(Locale.US)
        }
        B32_BTIH_REGEX.find(magnetOrUrl)?.groupValues?.get(1)?.let { b32 ->
            return decodeBase32ToHex(b32)
        }
        return null
    }

    fun extractDisplayName(magnetUrl: String?): String? {
        if (magnetUrl.isNullOrBlank()) return null
        val raw = DN_REGEX.find(magnetUrl)?.groupValues?.get(1) ?: return null
        return runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    fun isVideoFile(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext !in VIDEO_EXTENSIONS) return false
        val lower = fileName.lowercase(Locale.US)
        if ("sample" in lower && !lower.contains("episode")) return false
        return true
    }

    /**
     * Select playable video file(s) from a torrent/folder file list.
     * For series (`targetEpisode != null`), prioritizes files matching the requested episode number.
     * For movies (`targetEpisode == null`), returns the largest main feature video file.
     */
    fun selectBestVideoFiles(files: List<DebridFile>, targetEpisode: Int?): List<DebridFile> {
        val videos = files.filter { isVideoFile(it.name) }
            .ifEmpty {
                // Keep non-sample video extensions even if filename included "sample" when no other video exists
                files.filter { f ->
                    f.name.substringAfterLast('.', "").lowercase(Locale.US) in VIDEO_EXTENSIONS
                }
            }
        if (videos.isEmpty()) return emptyList()

        if (targetEpisode != null && targetEpisode > 0) {
            val matched = videos.filter { matchesEpisodeNumber(it.name, targetEpisode) }
            if (matched.isNotEmpty()) {
                return matched.sortedByDescending { it.sizeBytes }
            }
        }
        return listOf(videos.maxBy { it.sizeBytes })
    }

    fun matchesEpisodeNumber(fileName: String, epNum: Int): Boolean {
        val padded = epNum.toString().padStart(2, '0')
        val patterns = listOf(
            Regex("""(?i)\bS\d{1,2}\s*[-_.]?\s*E(?:p)?0?$epNum\b"""),
            Regex("""(?i)\bE(?:p(?:isode)?)?[\s._-]*0?$epNum\b"""),
            Regex("""(?i)(?:^|[\s.\[-])(?:0?$epNum|$padded)(?:[\s.\]-]|$)""")
        )
        return patterns.take(2).any { it.containsMatchIn(fileName) } ||
            (!Regex("""(?i)\bS\d+E\d+\b""").containsMatchIn(fileName) && patterns[2].containsMatchIn(fileName))
    }

    fun inferQuality(name: String, fallback: Int = Qualities.Unknown.value): Int {
        return when {
            Regex("""(?i)\b(2160p|4k|uhd)\b""").containsMatchIn(name) -> Qualities.P2160.value
            Regex("""(?i)\b1080p\b""").containsMatchIn(name) -> Qualities.P1080.value
            Regex("""(?i)\b720p\b""").containsMatchIn(name) -> Qualities.P720.value
            Regex("""(?i)\b480p\b""").containsMatchIn(name) -> Qualities.P480.value
            Regex("""(?i)\b360p\b""").containsMatchIn(name) -> Qualities.P360.value
            else -> fallback
        }
    }

    fun formatSize(bytes: Long): String {
        if (bytes <= 0L) return ""
        val gb = bytes / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 1.0) {
            String.format(Locale.US, "%.2f GB", gb)
        } else {
            val mb = bytes / (1024.0 * 1024.0)
            String.format(Locale.US, "%.0f MB", mb)
        }
    }

    /** Normalized token similarity check to match an existing Seedr folder with a torrent name. */
    fun nameSimilarityScore(a: String, b: String): Double {
        val ta = TOKEN_SPLIT_REGEX.split(a.lowercase(Locale.US)).filter { it.length >= 2 }.toSet()
        val tb = TOKEN_SPLIT_REGEX.split(b.lowercase(Locale.US)).filter { it.length >= 2 }.toSet()
        if (ta.isEmpty() || tb.isEmpty()) return 0.0
        val overlap = ta.intersect(tb).size.toDouble()
        return overlap / minOf(ta.size, tb.size).toDouble()
    }

    private fun decodeBase32ToHex(input: String): String? {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val clean = input.uppercase(Locale.US).trimEnd('=')
        var buffer = 0
        var bitsLeft = 0
        val bytes = ArrayList<Byte>(clean.length * 5 / 8)
        for (ch in clean) {
            val valIdx = alphabet.indexOf(ch)
            if (valIdx < 0) return null
            buffer = (buffer shl 5) or valIdx
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                bytes.add(((buffer shr bitsLeft) and 0xFF).toByte())
            }
        }
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
