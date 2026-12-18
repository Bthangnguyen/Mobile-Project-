package com.lttbdd.socialagent.data.analytics

import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Đọc và chuẩn hoá nhãn chủ đề AI trả về (#67). Hàm thuần để dễ test.
 */
object TopicLabels {

    const val MAX_WORDS = 4
    const val MAX_CHARS = 40

    private val json = Json { ignoreUnknownKeys = true }
    private val whitespace = Regex("\\s+")
    private const val EDGE_CHARS = "\"'`“”‘’#*.,;:!?()[]{}-–— "

    /**
     * Lấy nhãn từ phản hồi dạng `{"topic": "..."}` (có thể nằm trong khối ``` hoặc kèm câu dẫn).
     * Trả về null khi không đọc được JSON, thiếu `topic` hoặc nhãn không hợp lệ theo [normalize].
     */
    fun parse(raw: String): String? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val root = runCatching { json.parseToJsonElement(raw.substring(start, end + 1)) }.getOrNull()
            as? JsonObject ?: return null
        val topic = (root["topic"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return null
        return normalize(topic)
    }

    /**
     * Gộp khoảng trắng, bỏ dấu câu/ký hiệu ở hai đầu. Trả về null khi nhãn rỗng, nhiều hơn [MAX_WORDS] từ,
     * dài hơn [MAX_CHARS] ký tự hoặc có ký tự điều khiển.
     */
    fun normalize(label: String): String? {
        if (label.any { it.isISOControl() && !it.isWhitespace() }) return null
        val collapsed = label.replace(whitespace, " ").trim { it in EDGE_CHARS }
        if (collapsed.isEmpty() || collapsed.length > MAX_CHARS) return null
        if (collapsed.split(' ').size > MAX_WORDS) return null
        return collapsed
    }

    /** Dùng lại nhãn đã có khi chỉ khác chữ hoa/thường, để các nhóm chủ đề ổn định. */
    fun reuseExisting(label: String, existing: List<String>): String {
        val wanted = label.lowercase(Locale.ROOT)
        return existing.firstOrNull { it.lowercase(Locale.ROOT) == wanted } ?: label
    }
}
