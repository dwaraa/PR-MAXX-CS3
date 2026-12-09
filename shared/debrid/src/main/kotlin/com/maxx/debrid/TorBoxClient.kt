package com.maxx.debrid

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import java.net.URLEncoder

/**
 * TorBox REST API v1 client supporting cached lookup, magnet/.torrent submission,
 * file selection, and direct CDN download link retrieval.
 */
class TorBoxClient(
    private val http: DebridHttp,
    private val baseUrl: String = DEFAULT_BASE_URL
) {
    private val mapper = ObjectMapper().registerKotlinModule()

    companion object {
        const val DEFAULT_BASE_URL = "https://api.torbox.app"
    }

    private fun authHeader(apiKey: String): Map<String, String> =
        mapOf("Authorization" to "Bearer ${apiKey.trim()}")

    /** Validate an API key and return human-readable account info (email + plan). */
    suspend fun verifyToken(apiKey: String): Result<String> {
        val key = apiKey.trim()
        if (key.isBlank()) return Result.failure(IllegalArgumentException("API key is empty"))
        val resp = http.get("$baseUrl/v1/api/user/me", headers = authHeader(key))
        val root = parseJson(resp.text)
            ?: return Result.failure(IllegalStateException("Invalid response (${resp.code})"))
        if (!root.path("success").asBoolean(false)) {
            val detail = root.path("detail").asText(root.path("error").asText("Authentication failed"))
            return Result.failure(IllegalStateException(detail))
        }
        val data = root.path("data")
        val email = data.path("email").asText("verified")
        val plan = when (data.path("plan").asInt(0)) {
            1 -> "Essential"
            2 -> "Pro"
            3 -> "Standard"
            else -> "Free"
        }
        return Result.success("$email ($plan plan)")
    }

    /** Check which lowercase 40-char BTIH info-hashes are cached on TorBox. */
    suspend fun checkCachedHashes(apiKey: String, hashes: List<String>): Set<String> {
        val clean = hashes.map { it.trim().lowercase() }.filter { it.length == 40 }.distinct()
        if (clean.isEmpty()) return emptySet()
        val body = mapper.writeValueAsString(mapOf("hashes" to clean))
        val resp = http.postJson(
            url = "$baseUrl/v1/api/torrents/checkcached?format=list&list_files=false",
            jsonBody = body,
            headers = authHeader(apiKey)
        )
        val root = parseJson(resp.text) ?: return emptySet()
        if (!root.path("success").asBoolean(false)) return emptySet()
        val data = root.path("data")
        val cached = mutableSetOf<String>()
        if (data.isArray) {
            for (item in data) {
                item.path("hash").asText("").takeIf { it.isNotBlank() }?.let { cached.add(it.lowercase()) }
            }
        } else if (data.isObject) {
            val fields = data.fields()
            while (fields.hasNext()) {
                val entry = fields.next()
                cached.add(entry.key.lowercase())
                entry.value.path("hash").asText("").takeIf { it.isNotBlank() }?.let { cached.add(it.lowercase()) }
            }
        }
        return cached
    }

    /**
     * Resolve a magnet or .torrent URL through TorBox into one or more playable direct CDN links.
     */
    suspend fun resolveTorrent(
        apiKey: String,
        source: TorrentSource,
        cachedOnly: Boolean
    ): List<DebridStreamResult> {
        val key = apiKey.trim()
        if (key.isBlank()) return emptyList()

        val hash = TorrentMetaHelper.extractInfoHash(source.magnetUrl)

        // Check existing user list first to avoid unnecessary create calls
        var torrentNode = if (hash != null) findInMyListByHash(key, hash) else null
        var isCachedResult = torrentNode != null

        if (torrentNode == null) {
            val created = submitTorrent(key, source, cachedOnly) ?: return emptyList()
            val detail = created.first
            isCachedResult = "cached" in detail.lowercase()
            val torrentId = created.second
            if (torrentId <= 0L) return emptyList()
            torrentNode = awaitTorrentFiles(key, torrentId, allowWait = !cachedOnly) ?: return emptyList()
        }

        val torrentId = torrentNode.path("id").asLong(0L)
        if (torrentId <= 0L) return emptyList()

        val filesNode = torrentNode.path("files")
        if (!filesNode.isArray || filesNode.size() == 0) return emptyList()

        val allFiles = filesNode.mapNotNull { f ->
            val id = f.path("id").asText("")
            val name = f.path("short_name").asText("").ifBlank { f.path("name").asText("") }
            val size = f.path("size").asLong(0L)
            if (id.isNotBlank() && name.isNotBlank()) DebridFile(id, name, size) else null
        }

        val chosen = TorrentMetaHelper.selectBestVideoFiles(allFiles, source.targetEpisode)
        if (chosen.isEmpty()) return emptyList()

        val results = mutableListOf<DebridStreamResult>()
        for (file in chosen) {
            val directUrl = requestDownloadLink(key, torrentId, file.id) ?: continue
            val inferredQ = TorrentMetaHelper.inferQuality(file.name, source.quality)
            results.add(
                DebridStreamResult(
                    providerName = "TorBox",
                    url = directUrl,
                    fileName = file.name,
                    quality = inferredQ,
                    sizeBytes = file.sizeBytes,
                    isCached = isCachedResult
                )
            )
        }
        return results
    }

    private suspend fun findInMyListByHash(apiKey: String, hash: String): JsonNode? {
        val resp = http.get(
            url = "$baseUrl/v1/api/torrents/mylist?files=true&bypass_cache=true&limit=100",
            headers = authHeader(apiKey)
        )
        val root = parseJson(resp.text) ?: return null
        val data = root.path("data")
        if (!data.isArray) return null
        for (item in data) {
            if (item.path("hash").asText("").equals(hash, ignoreCase = true) &&
                item.path("download_present").asBoolean(false)
            ) {
                return item
            }
        }
        return null
    }

    private suspend fun submitTorrent(
        apiKey: String,
        source: TorrentSource,
        cachedOnly: Boolean
    ): Pair<String, Long>? {
        val fields = mutableMapOf(
            "allow_zip" to "false",
            "add_only_if_cached" to cachedOnly.toString()
        )
        val magnet = source.magnetUrl?.takeIf { it.startsWith("magnet:", ignoreCase = true) }
        val resp = if (magnet != null) {
            fields["magnet"] = magnet
            http.postMultipart(
                url = "$baseUrl/v1/api/torrents/createtorrent",
                fields = fields,
                headers = authHeader(apiKey)
            )
        } else if (!source.torrentUrl.isNullOrBlank()) {
            val bytes = http.downloadBytes(
                url = source.torrentUrl,
                headers = source.torrentHeaders,
                referer = source.referer.ifBlank { null }
            ) ?: return null
            http.postMultipart(
                url = "$baseUrl/v1/api/torrents/createtorrent",
                fields = fields,
                fileField = "file",
                fileName = "upload.torrent",
                fileBytes = bytes,
                headers = authHeader(apiKey)
            )
        } else {
            return null
        }

        val root = parseJson(resp.text) ?: return null
        if (!root.path("success").asBoolean(false)) return null
        val detail = root.path("detail").asText("")
        val torrentId = root.path("data").path("torrent_id").asLong(0L)
        if (torrentId <= 0L) return null
        return detail to torrentId
    }

    private suspend fun awaitTorrentFiles(apiKey: String, torrentId: Long, allowWait: Boolean): JsonNode? {
        val attempts = if (allowWait) 4 else 1
        repeat(attempts) { attempt ->
            val resp = http.get(
                url = "$baseUrl/v1/api/torrents/mylist?id=$torrentId&bypass_cache=true&files=true",
                headers = authHeader(apiKey)
            )
            val root = parseJson(resp.text) ?: return null
            val data = root.path("data")
            val item = if (data.isArray && data.size() > 0) data.get(0) else data
            if (item != null && !item.isMissingNode) {
                val present = item.path("download_present").asBoolean(false)
                val files = item.path("files")
                if (present && files.isArray && files.size() > 0) {
                    return item
                }
            }
            if (attempt < attempts - 1) TorrentMetaHelper.suspendPause(1500L)
        }
        return null
    }

    private suspend fun requestDownloadLink(apiKey: String, torrentId: Long, fileId: String): String? {
        val encodedToken = URLEncoder.encode(apiKey, "UTF-8")
        val url = "$baseUrl/v1/api/torrents/requestdl?token=$encodedToken&torrent_id=$torrentId&file_id=$fileId&redirect=false"
        val resp = http.get(url, headers = authHeader(apiKey))
        val root = parseJson(resp.text) ?: return null
        if (root.path("success").asBoolean(false)) {
            val direct = root.path("data").asText("")
            if (direct.startsWith("http")) return direct
        }
        return null
    }

    private fun parseJson(text: String): JsonNode? =
        runCatching { if (text.isBlank()) null else mapper.readTree(text) }.getOrNull()
}
