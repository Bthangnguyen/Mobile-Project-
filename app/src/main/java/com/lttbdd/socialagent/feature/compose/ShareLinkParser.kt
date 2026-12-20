package com.lttbdd.socialagent.feature.compose

import android.content.Intent
import java.net.URI
import java.net.URISyntaxException

/**
 * Tiện ích thuần trích xuất liên kết/chủ đề từ `Intent.ACTION_SEND` của app khác (F3, Issue #60).
 */
object ShareLinkParser {

    private val URL_REGEX = Regex("""https?://[^\s<>"]+""", RegexOption.IGNORE_CASE)
    private val TRAILING_PUNCTUATION = charArrayOf('.', ',', ';', ')', ']', '!', '?')

    /**
     * Trả về chuỗi chủ đề an toàn từ [intent] `ACTION_SEND` (`text/plain`), hoặc `null` nếu không hợp lệ/rỗng.
     * Ưu tiên URL `http`/`https` hợp lệ; nếu chỉ có văn bản thường thì giữ nguyên nội dung đã trim.
     */
    fun extractTopic(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_SEND) return null
        if (intent.type != null && !intent.type!!.startsWith("text/")) return null

        val rawText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
        val rawSubject = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim().orEmpty()
        if (rawText.isEmpty() && rawSubject.isEmpty()) return null

        val extractedUrl = extractWebUrl(rawText) ?: extractWebUrl(rawSubject)
        if (extractedUrl != null) {
            return if (rawSubject.isNotEmpty() && !rawSubject.contains(extractedUrl)) {
                "$rawSubject — $extractedUrl"
            } else {
                extractedUrl
            }
        }

        val fallback = rawText.ifEmpty { rawSubject }
        return fallback.takeIf { it.isNotBlank() && !isUnsafeScheme(it) }
    }

    internal fun extractWebUrl(text: String): String? {
        val match = URL_REGEX.find(text)?.value ?: return null
        val cleaned = match.trimEnd(*TRAILING_PUNCTUATION)
        return cleaned.takeIf { isValidWebUrl(it) }
    }

    private fun isValidWebUrl(url: String): Boolean {
        val uri = try {
            URI(url)
        } catch (_: URISyntaxException) {
            return false
        }
        val scheme = uri.scheme?.lowercase()
        return (scheme == "https" || scheme == "http") && !uri.host.isNullOrBlank()
    }

    private fun isUnsafeScheme(text: String): Boolean {
        val lower = text.trim().lowercase()
        return lower.startsWith("javascript:") ||
            lower.startsWith("file:") ||
            lower.startsWith("intent:") ||
            lower.startsWith("content:")
    }
}
