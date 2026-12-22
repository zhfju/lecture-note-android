package com.lecturenote.app.local

import com.github.houbb.opencc4j.util.ZhTwConverterUtil

/**
 * Offline Simplified -> Traditional Chinese (Taiwan usage) converter powered by OpenCC4J.
 * Safe fallback returns original text if dictionary loading fails unexpectedly.
 */
object ChineseConverter {

    fun toTraditionalTw(text: String): String {
        if (text.isBlank()) return text
        return runCatching {
            ZhTwConverterUtil.toTraditional(text)
        }.getOrDefault(text)
    }
}
