package com.maxx.debrid

/** Persistent user settings for Seedr and TorBox debrid integration. */
data class DebridConfigState(
    val torboxEnabled: Boolean = false,
    val torboxApiKey: String = "",
    val torboxCachedOnly: Boolean = true,
    val seedrEnabled: Boolean = false,
    val seedrEmail: String = "",
    val seedrPassword: String = "",
    val seedrAccessToken: String = "",
    val seedrRefreshToken: String = "",
    val seedrDeviceCode: String = "",
    val keepRawTorrents: Boolean = true
) {
    fun hasTorBox(): Boolean = torboxEnabled && torboxApiKey.isNotBlank()

    fun hasSeedr(): Boolean = seedrEnabled && (
        seedrAccessToken.isNotBlank() ||
            seedrRefreshToken.isNotBlank() ||
            seedrDeviceCode.isNotBlank() ||
            (seedrEmail.isNotBlank() && seedrPassword.isNotBlank())
        )
}

/** Input torrent/magnet candidate supplied by a provider (e.g. TamilMV, MovieRulz). */
data class TorrentSource(
    val magnetUrl: String? = null,
    val torrentUrl: String? = null,
    val title: String,
    val quality: Int,
    val referer: String = "",
    val torrentHeaders: Map<String, String> = emptyMap(),
    val targetEpisode: Int? = null
)

/** File metadata returned inside a TorBox torrent or Seedr folder. */
data class DebridFile(
    val id: String,
    val name: String,
    val sizeBytes: Long
)

/** Resolved direct playable video link produced by a debrid service. */
data class DebridStreamResult(
    val providerName: String,
    val url: String,
    val fileName: String,
    val quality: Int,
    val sizeBytes: Long = 0L,
    val isCached: Boolean = true
)

/** Seedr OAuth token bundle. */
data class SeedrToken(
    val accessToken: String,
    val refreshToken: String = "",
    val expiresIn: Long = 0L
)

/** Seedr device-code authorization prompt info for seedr.cc/devices. */
data class SeedrDeviceCode(
    val deviceCode: String,
    val userCode: String,
    val verificationUrl: String
)

data class DebridHttpResponse(
    val code: Int,
    val text: String,
    val url: String = ""
) {
    val isSuccessful: Boolean get() = code in 200..299
}

/** Minimal HTTP transport abstraction so clients work over CloudStream NiceHttp and JVM tests. */
interface DebridHttp {
    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): DebridHttpResponse

    suspend fun postForm(
        url: String,
        fields: Map<String, String>,
        headers: Map<String, String> = emptyMap()
    ): DebridHttpResponse

    suspend fun postJson(
        url: String,
        jsonBody: String,
        headers: Map<String, String> = emptyMap()
    ): DebridHttpResponse

    suspend fun postMultipart(
        url: String,
        fields: Map<String, String>,
        fileField: String? = null,
        fileName: String? = null,
        fileBytes: ByteArray? = null,
        headers: Map<String, String> = emptyMap()
    ): DebridHttpResponse

    suspend fun downloadBytes(
        url: String,
        headers: Map<String, String> = emptyMap(),
        referer: String? = null
    ): ByteArray?
}
