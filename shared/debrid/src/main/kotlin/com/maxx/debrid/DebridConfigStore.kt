package com.maxx.debrid

import android.content.Context
import android.content.SharedPreferences
import com.lagradost.cloudstream3.app
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody

/** Persistent preference store shared across all torrent-capable plugins. */
object DebridConfigStore {
    private const val PREFS_NAME = "maxx_debrid_prefs"
    private const val KEY_TORBOX_ENABLED = "torbox_enabled"
    private const val KEY_TORBOX_API_KEY = "torbox_api_key"
    private const val KEY_TORBOX_CACHED_ONLY = "torbox_cached_only"
    private const val KEY_SEEDR_ENABLED = "seedr_enabled"
    private const val KEY_SEEDR_EMAIL = "seedr_email"
    private const val KEY_SEEDR_PASSWORD = "seedr_password"
    private const val KEY_SEEDR_ACCESS_TOKEN = "seedr_access_token"
    private const val KEY_SEEDR_REFRESH_TOKEN = "seedr_refresh_token"
    private const val KEY_SEEDR_DEVICE_CODE = "seedr_device_code"
    private const val KEY_KEEP_RAW_TORRENTS = "keep_raw_torrents"

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private fun prefs(context: Context? = null): SharedPreferences? {
        val ctx = context?.applicationContext ?: appContext ?: return null
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun load(context: Context? = null): DebridConfigState {
        val p = prefs(context) ?: return DebridConfigState()
        return DebridConfigState(
            torboxEnabled = p.getBoolean(KEY_TORBOX_ENABLED, false),
            torboxApiKey = p.getString(KEY_TORBOX_API_KEY, "") ?: "",
            torboxCachedOnly = p.getBoolean(KEY_TORBOX_CACHED_ONLY, true),
            seedrEnabled = p.getBoolean(KEY_SEEDR_ENABLED, false),
            seedrEmail = p.getString(KEY_SEEDR_EMAIL, "") ?: "",
            seedrPassword = p.getString(KEY_SEEDR_PASSWORD, "") ?: "",
            seedrAccessToken = p.getString(KEY_SEEDR_ACCESS_TOKEN, "") ?: "",
            seedrRefreshToken = p.getString(KEY_SEEDR_REFRESH_TOKEN, "") ?: "",
            seedrDeviceCode = p.getString(KEY_SEEDR_DEVICE_CODE, "") ?: "",
            keepRawTorrents = p.getBoolean(KEY_KEEP_RAW_TORRENTS, true)
        )
    }

    fun save(state: DebridConfigState, context: Context? = null) {
        val p = prefs(context) ?: return
        p.edit()
            .putBoolean(KEY_TORBOX_ENABLED, state.torboxEnabled)
            .putString(KEY_TORBOX_API_KEY, state.torboxApiKey.trim())
            .putBoolean(KEY_TORBOX_CACHED_ONLY, state.torboxCachedOnly)
            .putBoolean(KEY_SEEDR_ENABLED, state.seedrEnabled)
            .putString(KEY_SEEDR_EMAIL, state.seedrEmail.trim())
            .putString(KEY_SEEDR_PASSWORD, state.seedrPassword)
            .putString(KEY_SEEDR_ACCESS_TOKEN, state.seedrAccessToken.trim())
            .putString(KEY_SEEDR_REFRESH_TOKEN, state.seedrRefreshToken.trim())
            .putString(KEY_SEEDR_DEVICE_CODE, state.seedrDeviceCode.trim())
            .putBoolean(KEY_KEEP_RAW_TORRENTS, state.keepRawTorrents)
            .apply()
    }

    fun updateSeedrToken(token: SeedrToken, deviceCode: String? = null, context: Context? = null) {
        val cur = load(context)
        save(
            cur.copy(
                seedrAccessToken = token.accessToken,
                seedrRefreshToken = token.refreshToken.ifBlank { cur.seedrRefreshToken },
                seedrDeviceCode = deviceCode ?: cur.seedrDeviceCode
            ),
            context
        )
    }
}

/** NiceHttp-backed HTTP client inheriting CloudStream's DoH and connection pool. */
object CloudStreamDebridHttp : DebridHttp {
    override suspend fun get(url: String, headers: Map<String, String>): DebridHttpResponse {
        val r = app.get(url, headers = headers)
        return DebridHttpResponse(r.code, r.text, r.url)
    }

    override suspend fun postForm(
        url: String,
        fields: Map<String, String>,
        headers: Map<String, String>
    ): DebridHttpResponse {
        val r = app.post(url, headers = headers, data = fields)
        return DebridHttpResponse(r.code, r.text, r.url)
    }

    override suspend fun postJson(
        url: String,
        jsonBody: String,
        headers: Map<String, String>
    ): DebridHttpResponse {
        val body = jsonBody.toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull())
        val r = app.post(url, headers = headers, requestBody = body)
        return DebridHttpResponse(r.code, r.text, r.url)
    }

    override suspend fun postMultipart(
        url: String,
        fields: Map<String, String>,
        fileField: String?,
        fileName: String?,
        fileBytes: ByteArray?,
        headers: Map<String, String>
    ): DebridHttpResponse {
        val builder = MultipartBody.Builder().setType(MultipartBody.FORM)
        for ((k, v) in fields) {
            builder.addFormDataPart(k, v)
        }
        if (fileField != null && fileBytes != null && fileName != null) {
            val fileBody = fileBytes.toRequestBody("application/x-bittorrent".toMediaTypeOrNull())
            builder.addFormDataPart(fileField, fileName, fileBody)
        }
        val r = app.post(url, headers = headers, requestBody = builder.build())
        return DebridHttpResponse(r.code, r.text, r.url)
    }

    override suspend fun downloadBytes(
        url: String,
        headers: Map<String, String>,
        referer: String?
    ): ByteArray? {
        return runCatching {
            val r = app.get(url, headers = headers, referer = referer)
            if (r.isSuccessful) r.okhttpResponse.body.bytes() else null
        }.getOrNull()
    }
}
