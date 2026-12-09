package com.maxx.common

import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.app

/**
 * Lightweight cached domain tracker using public CloudStream community domain mappings
 * so plugins keep working seamlessly across TLD rotations.
 */
object DomainTracker {
    private const val DOMAINS_URL = "https://raw.githubusercontent.com/phisher98/TVVVV/main/domains.json"
    private const val CACHE_TTL_MS = 30L * 60L * 1000L

    private val mapper = ObjectMapper()

    @Volatile
    private var cachedMap: Map<String, String> = emptyMap()

    @Volatile
    private var lastFetchMs: Long = 0L

    suspend fun getDomain(key: String, fallback: String): String {
        val now = System.currentTimeMillis()
        if (cachedMap.isEmpty() || now - lastFetchMs >= CACHE_TTL_MS) {
            runCatching {
                val res = app.get(DOMAINS_URL)
                if (res.isSuccessful && res.text.trimStart().startsWith("{")) {
                    val node = mapper.readTree(res.text)
                    val map = HashMap<String, String>()
                    val fields = node.fields()
                    while (fields.hasNext()) {
                        val e = fields.next()
                        val v = e.value.asText("").trim().trimEnd('/')
                        if (v.startsWith("http")) {
                            map[e.key] = v
                        }
                    }
                    if (map.isNotEmpty()) {
                        cachedMap = map
                        lastFetchMs = System.currentTimeMillis()
                    }
                }
            }
        }
        return cachedMap.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }
            ?.value?.trimEnd('/') ?: fallback.trimEnd('/')
    }
}
