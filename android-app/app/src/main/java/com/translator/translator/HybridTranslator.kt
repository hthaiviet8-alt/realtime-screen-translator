package com.translator.translator

import android.util.LruCache

/**
 * Coordinates fast LRU cache, Online LLM/API translation (>90% accuracy),
 * and automatic Offline ML Kit fallback when disconnected or timed out.
 */
class HybridTranslator(
    maxCacheEntries: Int = 2048,
    private val offlineTranslate: suspend (text: String, targetLang: String) -> String,
    private val onlineTranslate: suspend (text: String, targetLang: String) -> String?
) {
    private val cache = LruCache<String, String>(maxCacheEntries)

    private fun normalizeKey(text: String, targetLang: String): String {
        val clean = text.trim().replace(Regex("\\s+"), " ").lowercase()
        return "$targetLang:$clean"
    }

    suspend fun translate(
        text: String,
        targetLang: String = "vi",
        preferOnline: Boolean = true
    ): String {
        val key = normalizeKey(text, targetLang)
        cache.get(key)?.let { return it }

        if (preferOnline) {
            try {
                val online = onlineTranslate(text, targetLang)
                if (!online.isNullOrBlank()) {
                    cache.put(key, online)
                    return online
                }
            } catch (_: Exception) {
                // Fall through to offline engine silently
            }
        }

        val offline = offlineTranslate(text, targetLang)
        cache.put(key, offline)
        return offline
    }
}
