package com.maxx.debrid

import android.content.Context
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink

/**
 * Coordinates TorBox + Seedr debrid resolution across all torrent-capable extensions.
 */
class DebridResolver(
    private val torboxClient: TorBoxClient = TorBoxClient(CloudStreamDebridHttp),
    private val seedrClient: SeedrClient = SeedrClient(CloudStreamDebridHttp)
) {
    /**
     * Resolve configured debrid links from `entries` and invoke `onStream` for each direct video link.
     * Deduplicates by BTIH info-hash and prioritizes cached TorBox entries first when available.
     */
    suspend fun resolveAll(
        config: DebridConfigState,
        entries: List<TorrentSource>,
        onSeedrTokenUpdated: (SeedrToken) -> Unit = {},
        onStream: suspend (DebridStreamResult) -> Unit
    ) {
        if (entries.isEmpty()) return
        val hasTorBox = config.hasTorBox()
        val hasSeedr = config.hasSeedr()
        if (!hasTorBox && !hasSeedr) return

        val deduped = mutableListOf<TorrentSource>()
        val seenKeys = HashSet<String>()
        for (e in entries.sortedByDescending { it.quality }) {
            val key = TorrentMetaHelper.extractInfoHash(e.magnetUrl)
                ?: e.torrentUrl
                ?: e.magnetUrl
                ?: continue
            if (seenKeys.add(key)) {
                deduped.add(e)
            }
        }

        val torboxHashes = deduped.mapNotNull { TorrentMetaHelper.extractInfoHash(it.magnetUrl) }
        val cachedHashes = if (hasTorBox && torboxHashes.isNotEmpty()) {
            runCatching { torboxClient.checkCachedHashes(config.torboxApiKey, torboxHashes) }.getOrDefault(emptySet())
        } else {
            emptySet()
        }

        val emittedUrls = java.util.Collections.synchronizedSet(HashSet<String>())

        listOf(true, false).amap { isTorBox ->
            if (isTorBox && hasTorBox) {
                val ordered = deduped.sortedByDescending { entry ->
                    val h = TorrentMetaHelper.extractInfoHash(entry.magnetUrl)
                    val isCached = h != null && h in cachedHashes
                    (if (isCached) 1_000_000 else 0) + entry.quality
                }.take(4)

                ordered.amap { source ->
                    val resolved = runCatching {
                        torboxClient.resolveTorrent(config.torboxApiKey, source, config.torboxCachedOnly)
                    }.getOrDefault(emptyList())
                    for (res in resolved) {
                        if (emittedUrls.add(res.url)) {
                            onStream(res)
                        }
                    }
                }
            } else if (!isTorBox && hasSeedr) {
                val seedrCandidates = deduped.take(2)
                for (source in seedrCandidates) {
                    val resolved = runCatching {
                        seedrClient.resolveTorrent(config, source, onSeedrTokenUpdated)
                    }.getOrDefault(emptyList())
                    for (res in resolved) {
                        if (emittedUrls.add(res.url)) {
                            onStream(res)
                        }
                    }
                    if (resolved.isNotEmpty()) break
                }
            }
        }
    }
}

object DebridManager {
    private val torboxClient = TorBoxClient(CloudStreamDebridHttp)
    private val seedrClient = SeedrClient(CloudStreamDebridHttp)
    private val resolver = DebridResolver(torboxClient, seedrClient)

    fun init(context: Context) {
        DebridConfigStore.init(context)
    }

    fun getTorBoxClient(): TorBoxClient = torboxClient
    fun getSeedrClient(): SeedrClient = seedrClient

    /**
     * Resolve configured TorBox/Seedr streams and emit them to CloudStream alongside raw torrent links.
     */
    suspend fun emitTorrentAndDebridLinks(
        sourceName: String,
        entries: List<TorrentSource>,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (entries.isEmpty()) return false
        val config = DebridConfigStore.load()
        var foundAny = false

        resolver.resolveAll(
            config = config,
            entries = entries,
            onSeedrTokenUpdated = { token -> DebridConfigStore.updateSeedrToken(token) }
        ) { stream ->
            val sizeTag = TorrentMetaHelper.formatSize(stream.sizeBytes)
            val cacheTag = if (stream.isCached) "Cached" else "Cloud"
            val qLabel = qualityLabel(stream.quality)
            val label = buildString {
                append("[").append(stream.providerName).append(" ").append(cacheTag).append("] ")
                append(qLabel)
                if (sizeTag.isNotBlank()) append(" | ").append(sizeTag)
                append(" - ").append(stream.fileName.take(60))
            }
            callback(
                newExtractorLink(
                    source = "$sourceName (${stream.providerName})",
                    name = label,
                    url = stream.url,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.quality = stream.quality
                }
            )
            foundAny = true
        }

        if (config.keepRawTorrents) {
            for (entry in entries.sortedByDescending { it.quality }) {
                val rawUrl = entry.magnetUrl ?: entry.torrentUrl ?: continue
                callback(
                    newExtractorLink(
                        source = sourceName,
                        name = entry.title,
                        url = rawUrl,
                        type = ExtractorLinkType.TORRENT
                    ) {
                        this.referer = entry.referer.ifBlank { referer }
                        this.quality = entry.quality
                        if (entry.torrentHeaders.isNotEmpty()) {
                            this.headers = entry.torrentHeaders
                        }
                    }
                )
                foundAny = true
            }
        }
        return foundAny
    }

    private fun qualityLabel(quality: Int): String = when {
        quality >= 2160 -> "4K 2160p"
        quality >= 1080 -> "1080p"
        quality >= 720 -> "720p"
        quality >= 480 -> "480p"
        quality > 0 -> "${quality}p"
        else -> "HD"
    }
}
