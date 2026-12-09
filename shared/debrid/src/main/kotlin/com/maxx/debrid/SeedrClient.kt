package com.maxx.debrid

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import java.net.URLEncoder

/**
 * Seedr.cc API client supporting both OAuth password login (`oauth_test/token.php`),
 * Device Code pairing (`api/device/code` -> `seedr.cc/devices`), folder/file traversal,
 * and direct video stream URL retrieval (`func=fetch_file`).
 */
class SeedrClient(
    private val http: DebridHttp,
    private val baseUrl: String = DEFAULT_BASE_URL
) {
    private val mapper = ObjectMapper().registerKotlinModule()

    companion object {
        const val DEFAULT_BASE_URL = "https://www.seedr.cc"
        private const val PSWRD_CLIENT_ID = "seedr_chrome"
        private const val DEVICE_CLIENT_ID = "seedr_xbmc"
    }

    /** Authenticate with Seedr email & password via OAuth password grant. */
    suspend fun loginWithPassword(email: String, password: String): Result<SeedrToken> {
        val u = email.trim()
        if (u.isBlank() || password.isBlank()) {
            return Result.failure(IllegalArgumentException("Email and password are required"))
        }
        val resp = http.postForm(
            url = "$baseUrl/oauth_test/token.php",
            fields = mapOf(
                "grant_type" to "password",
                "client_id" to PSWRD_CLIENT_ID,
                "type" to "login",
                "username" to u,
                "password" to password
            )
        )
        val root = parseJson(resp.text)
            ?: return Result.failure(IllegalStateException("Invalid Seedr response (${resp.code})"))
        val token = root.path("access_token").asText("")
        if (token.isBlank()) {
            val msg = root.path("error_description").asText(root.path("error").asText("Login failed"))
            return Result.failure(IllegalStateException(msg))
        }
        return Result.success(
            SeedrToken(
                accessToken = token,
                refreshToken = root.path("refresh_token").asText(""),
                expiresIn = root.path("expires_in").asLong(0L)
            )
        )
    }

    /** Start device-code flow so users can pair via https://www.seedr.cc/devices without typing passwords. */
    suspend fun requestDeviceCode(): Result<SeedrDeviceCode> {
        val resp = http.get("$baseUrl/api/device/code?client_id=$DEVICE_CLIENT_ID")
        val root = parseJson(resp.text)
            ?: return Result.failure(IllegalStateException("Invalid Seedr response (${resp.code})"))
        val deviceCode = root.path("device_code").asText("")
        val userCode = root.path("user_code").asText("")
        val verifyUrl = root.path("verification_url").asText("https://www.seedr.cc/devices")
        if (deviceCode.isBlank() || userCode.isBlank()) {
            return Result.failure(IllegalStateException("Failed to acquire device code"))
        }
        return Result.success(SeedrDeviceCode(deviceCode, userCode, verifyUrl))
    }

    /** Exchange an authorized device code for an OAuth access token. */
    suspend fun authorizeDeviceCode(deviceCode: String): Result<SeedrToken> {
        val code = deviceCode.trim()
        if (code.isBlank()) return Result.failure(IllegalArgumentException("Device code is blank"))
        val resp = http.get(
            "$baseUrl/api/device/authorize?device_code=${URLEncoder.encode(code, "UTF-8")}&client_id=$DEVICE_CLIENT_ID"
        )
        val root = parseJson(resp.text)
            ?: return Result.failure(IllegalStateException("Invalid Seedr response (${resp.code})"))
        val token = root.path("access_token").asText("")
        if (token.isBlank()) {
            val err = root.path("error_description").asText(root.path("error").asText("Not yet authorized"))
            return Result.failure(IllegalStateException(err))
        }
        return Result.success(
            SeedrToken(
                accessToken = token,
                refreshToken = root.path("refresh_token").asText(""),
                expiresIn = root.path("expires_in").asLong(0L)
            )
        )
    }

    /** Verify current credentials/tokens and return user account + quota summary. */
    suspend fun verifyAccount(
        config: DebridConfigState,
        onTokenUpdated: (SeedrToken) -> Unit = {}
    ): Result<String> {
        val token = ensureAccessToken(config, onTokenUpdated)
            ?: return Result.failure(IllegalStateException("Not logged in to Seedr"))
        val root = callResource(token, "get_settings", emptyMap(), config, onTokenUpdated)
            ?: return Result.failure(IllegalStateException("Seedr settings request failed"))
        if (!root.path("result").asBoolean(false)) {
            val err = root.path("error").asText("Authentication failed")
            return Result.failure(IllegalStateException(err))
        }
        val acct = root.path("account")
        val email = acct.path("email").asText(acct.path("username").asText("Seedr user"))
        val used = TorrentMetaHelper.formatSize(acct.path("space_used").asLong(0L)).ifBlank { "0 MB" }
        val max = TorrentMetaHelper.formatSize(acct.path("space_max").asLong(0L)).ifBlank { "?" }
        return Result.success("$email ($used / $max used)")
    }

    /**
     * Resolve a magnet or .torrent source through Seedr into one or more direct video links.
     */
    suspend fun resolveTorrent(
        config: DebridConfigState,
        source: TorrentSource,
        onTokenUpdated: (SeedrToken) -> Unit = {}
    ): List<DebridStreamResult> {
        val token = ensureAccessToken(config, onTokenUpdated) ?: return emptyList()
        val hash = TorrentMetaHelper.extractInfoHash(source.magnetUrl)
        val targetName = TorrentMetaHelper.extractDisplayName(source.magnetUrl) ?: source.title

        val rootListing = listContents(token, "0", config, onTokenUpdated) ?: return emptyList()
        val initialFolderIds = extractFolderIds(rootListing)

        // Reuse existing completed folder or root file if already present on Seedr
        var targetFolderId = findMatchingFolderId(rootListing, targetName)
        var targetRootFile = if (targetFolderId == null) findMatchingRootFile(rootListing, targetName, hash) else null

        if (targetFolderId == null && targetRootFile == null) {
            val addResp = addTorrent(token, source, config, onTokenUpdated) ?: return emptyList()
            if (!addResp.path("result").asBoolean(false)) {
                return emptyList()
            }
            val addedTitle = addResp.path("title").asText(targetName)
            val addedHash = addResp.path("torrent_hash").asText(hash ?: "")

            // Poll briefly until completed folder or root file appears (cached torrents complete ~1-3s)
            repeat(6) { attempt ->
                if (attempt > 0) TorrentMetaHelper.suspendPause(1500L)
                val listing = listContents(token, "0", config, onTokenUpdated) ?: return@repeat
                val matchedFolder = findMatchingFolderId(listing, addedTitle)
                    ?: findNewFolderId(listing, initialFolderIds)
                if (matchedFolder != null) {
                    targetFolderId = matchedFolder
                    return@repeat
                }
                val rootFile = findMatchingRootFile(listing, addedTitle, addedHash)
                if (rootFile != null) {
                    targetRootFile = rootFile
                    return@repeat
                }
                // Check if active transfer stopped or failed permanently
                val active = listing.path("torrents")
                if (active.isArray && active.size() == 0 && attempt >= 2) {
                    return@repeat
                }
            }
        }

        val collectedFiles = mutableListOf<DebridFile>()
        targetRootFile?.let { collectedFiles.add(it) }
            ?: targetFolderId?.let { fId ->
                collectFolderFiles(token, fId, 0, config, onTokenUpdated, collectedFiles)
            }

        if (collectedFiles.isEmpty()) return emptyList()

        val chosen = TorrentMetaHelper.selectBestVideoFiles(collectedFiles, source.targetEpisode)
        val results = mutableListOf<DebridStreamResult>()
        for (file in chosen) {
            val streamUrl = fetchFileUrl(token, file.id, config, onTokenUpdated) ?: continue
            val inferredQ = TorrentMetaHelper.inferQuality(file.name, source.quality)
            results.add(
                DebridStreamResult(
                    providerName = "Seedr",
                    url = streamUrl,
                    fileName = file.name,
                    quality = inferredQ,
                    sizeBytes = file.sizeBytes,
                    isCached = true
                )
            )
        }
        return results
    }

    private suspend fun ensureAccessToken(
        config: DebridConfigState,
        onTokenUpdated: (SeedrToken) -> Unit
    ): String? {
        if (config.seedrAccessToken.isNotBlank()) return config.seedrAccessToken
        return refreshToken(config, onTokenUpdated)
    }

    private suspend fun refreshToken(
        config: DebridConfigState,
        onTokenUpdated: (SeedrToken) -> Unit
    ): String? {
        if (config.seedrRefreshToken.isNotBlank()) {
            val resp = http.postForm(
                url = "$baseUrl/oauth_test/token.php",
                fields = mapOf(
                    "grant_type" to "refresh_token",
                    "client_id" to PSWRD_CLIENT_ID,
                    "refresh_token" to config.seedrRefreshToken
                )
            )
            parseJson(resp.text)?.path("access_token")?.asText("")?.takeIf { it.isNotBlank() }?.let { tok ->
                onTokenUpdated(SeedrToken(tok, config.seedrRefreshToken))
                return tok
            }
        }
        if (config.seedrDeviceCode.isNotBlank()) {
            authorizeDeviceCode(config.seedrDeviceCode).getOrNull()?.let { tok ->
                onTokenUpdated(tok)
                return tok.accessToken
            }
        }
        if (config.seedrEmail.isNotBlank() && config.seedrPassword.isNotBlank()) {
            loginWithPassword(config.seedrEmail, config.seedrPassword).getOrNull()?.let { tok ->
                onTokenUpdated(tok)
                return tok.accessToken
            }
        }
        return null
    }

    private suspend fun callResource(
        accessToken: String,
        func: String,
        extraFields: Map<String, String>,
        config: DebridConfigState,
        onTokenUpdated: (SeedrToken) -> Unit
    ): JsonNode? {
        val fields = HashMap<String, String>(extraFields.size + 2).apply {
            put("access_token", accessToken)
            put("func", func)
            putAll(extraFields)
        }
        var resp = http.postForm("$baseUrl/oauth_test/resource.php", fields)
        var root = parseJson(resp.text)
        val err = root?.path("error")?.asText("") ?: ""
        if (resp.code == 401 || err == "expired_token" || err == "access_denied") {
            val fresh = refreshToken(config, onTokenUpdated) ?: return root
            fields["access_token"] = fresh
            resp = http.postForm("$baseUrl/oauth_test/resource.php", fields)
            root = parseJson(resp.text)
        }
        return root
    }

    private suspend fun listContents(
        token: String,
        folderId: String,
        config: DebridConfigState,
        onTokenUpdated: (SeedrToken) -> Unit
    ): JsonNode? = callResource(
        accessToken = token,
        func = "list_contents",
        extraFields = mapOf("content_type" to "folder", "content_id" to folderId),
        config = config,
        onTokenUpdated = onTokenUpdated
    )

    private suspend fun addTorrent(
        token: String,
        source: TorrentSource,
        config: DebridConfigState,
        onTokenUpdated: (SeedrToken) -> Unit
    ): JsonNode? {
        val magnet = source.magnetUrl?.takeIf { it.startsWith("magnet:", ignoreCase = true) }
        if (magnet != null) {
            return callResource(
                accessToken = token,
                func = "add_torrent",
                extraFields = mapOf("folder_id" to "-1", "torrent_magnet" to magnet),
                config = config,
                onTokenUpdated = onTokenUpdated
            )
        }
        val torrentUrl = source.torrentUrl?.takeIf { it.isNotBlank() } ?: return null
        val bytes = http.downloadBytes(
            url = torrentUrl,
            headers = source.torrentHeaders,
            referer = source.referer.ifBlank { null }
        ) ?: return null

        val resp = http.postMultipart(
            url = "$baseUrl/oauth_test/resource.php",
            fields = mapOf(
                "access_token" to token,
                "func" to "add_torrent",
                "folder_id" to "-1"
            ),
            fileField = "torrent_file",
            fileName = "upload.torrent",
            fileBytes = bytes
        )
        return parseJson(resp.text)
    }

    private suspend fun collectFolderFiles(
        token: String,
        folderId: String,
        depth: Int,
        config: DebridConfigState,
        onTokenUpdated: (SeedrToken) -> Unit,
        out: MutableList<DebridFile>
    ) {
        if (depth > 3) return
        val listing = listContents(token, folderId, config, onTokenUpdated) ?: return
        val files = listing.path("files")
        if (files.isArray) {
            for (f in files) {
                val ffId = f.path("folder_file_id").asText("").ifBlank { f.path("file_id").asText("") }
                val name = f.path("name").asText("")
                val size = f.path("size").asLong(0L)
                if (ffId.isNotBlank() && name.isNotBlank()) {
                    out.add(DebridFile(ffId, name, size))
                }
            }
        }
        val subfolders = listing.path("folders")
        if (subfolders.isArray) {
            for (sf in subfolders) {
                val subId = sf.path("id").asText("")
                if (subId.isNotBlank()) {
                    collectFolderFiles(token, subId, depth + 1, config, onTokenUpdated, out)
                }
            }
        }
    }

    private suspend fun fetchFileUrl(
        token: String,
        folderFileId: String,
        config: DebridConfigState,
        onTokenUpdated: (SeedrToken) -> Unit
    ): String? {
        val root = callResource(
            accessToken = token,
            func = "fetch_file",
            extraFields = mapOf("folder_file_id" to folderFileId),
            config = config,
            onTokenUpdated = onTokenUpdated
        ) ?: return null
        if (!root.path("result").asBoolean(false)) return null
        return root.path("url").asText("").takeIf { it.startsWith("http") }
    }

    private fun extractFolderIds(listing: JsonNode): Set<String> {
        val ids = mutableSetOf<String>()
        val folders = listing.path("folders")
        if (folders.isArray) {
            for (f in folders) {
                f.path("id").asText("").takeIf { it.isNotBlank() }?.let { ids.add(it) }
            }
        }
        return ids
    }

    private fun findMatchingFolderId(listing: JsonNode, targetName: String): String? {
        val folders = listing.path("folders")
        if (!folders.isArray || targetName.isBlank()) return null
        var bestId: String? = null
        var bestScore = 0.59
        for (f in folders) {
            val id = f.path("id").asText("")
            val name = f.path("fullname").asText("").ifBlank { f.path("name").asText("") }
            val score = TorrentMetaHelper.nameSimilarityScore(targetName, name)
            if (id.isNotBlank() && score > bestScore) {
                bestScore = score
                bestId = id
            }
        }
        return bestId
    }

    private fun findNewFolderId(listing: JsonNode, previousIds: Set<String>): String? {
        val folders = listing.path("folders")
        if (!folders.isArray) return null
        for (f in folders) {
            val id = f.path("id").asText("")
            if (id.isNotBlank() && id !in previousIds) return id
        }
        return null
    }

    private fun findMatchingRootFile(listing: JsonNode, targetName: String, hash: String?): DebridFile? {
        val files = listing.path("files")
        if (!files.isArray) return null
        for (f in files) {
            val ffId = f.path("folder_file_id").asText("").ifBlank { f.path("file_id").asText("") }
            val name = f.path("name").asText("")
            val fHash = f.path("hash").asText("")
            val size = f.path("size").asLong(0L)
            if (ffId.isBlank() || name.isBlank()) continue
            val hashMatch = !hash.isNullOrBlank() && fHash.equals(hash, ignoreCase = true)
            val nameMatch = TorrentMetaHelper.nameSimilarityScore(targetName, name) >= 0.6
            if ((hashMatch || nameMatch) && TorrentMetaHelper.isVideoFile(name)) {
                return DebridFile(ffId, name, size)
            }
        }
        return null
    }

    private fun parseJson(text: String): JsonNode? =
        runCatching { if (text.isBlank()) null else mapper.readTree(text) }.getOrNull()
}
