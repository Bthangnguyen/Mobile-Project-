package com.lttbdd.socialagent.data.imageinput

import com.lttbdd.socialagent.data.ai.LlmOutputCleaner
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Kiểm tra kết quả đọc ảnh `{"title": ..., "keyPoints": [...]}` (Issue #59) trước khi hiển thị.
 *
 * - Chấp nhận khối ```json bọc ngoài và chữ thừa quanh đối tượng JSON (model hay trả như vậy).
 * - Bỏ ký hiệu đầu dòng (`-`, `*`, `•`, `1.`) ở từng ý; gộp khoảng trắng; bỏ ý rỗng.
 * - Báo [ImageNotesFailure.INVALID_RESPONSE] khi JSON sai, thiếu trường, sai kiểu, có Markdown, quá dài
 *   hoặc có ý chính mà không có tiêu đề: không hiển thị kết quả thiếu.
 * - Không có chữ đọc được (rỗng, hoặc chỉ toàn [ImageNotesPrompt.UNREADABLE_MARKER]) thì báo
 *   [ImageNotesFailure.NO_TEXT], không bịa nội dung.
 * - Giữ nguyên dấu `[không rõ]` để người dùng thấy chỗ AI không đọc rõ.
 */
internal object ImageNotesParser {

    /** Rộng hơn giới hạn trong prompt một chút để model vượt nhẹ không làm hỏng cả lượt đọc. */
    const val MAX_TITLE_CHARS = 200
    const val MAX_POINT_CHARS = 400
    const val MAX_POINTS = 25

    /**
     * Độ dài tối đa của cả phần trích ([ImageNotes.toEditableText]); trùng `compose_image_notes_max_length`
     * (ô sửa không cắt mất nội dung) và giới hạn nội dung nguồn trong prompt viết bài.
     */
    const val MAX_TOTAL_CHARS = 8_000

    private val json = Json { ignoreUnknownKeys = true }
    private val whitespace = Regex("\\s+")
    private val controlChars = Regex("[\\p{Cc}\\p{Cf}&&[^\\n\\t]]")
    private val listMarker = Regex("^(?:[-*•+]|\\d{1,2}[.)])\\s+")
    private val markdown = listOf(
        Regex("\\*\\*[^*\\n]+\\*\\*"),
        Regex("__[^_\\n]+__"),
        Regex("`"),
        Regex("\\[[^\\]\\n]*]\\([^)\\n]*\\)"),
        Regex("^#{1,6}\\s"),
    )

    fun parse(raw: String): ImageNotes {
        val root = parseObject(raw)
        val title = (root["title"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(::normalize)
            ?: invalid()
        val points = (root["keyPoints"] as? JsonArray ?: invalid()).map { element ->
            val text = (element as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid()
            normalize(text).replace(listMarker, "").trim()
        }.filter { it.isNotEmpty() }

        if (!hasContent(title) && points.none(::hasContent)) {
            throw ImageNotesException(ImageNotesFailure.NO_TEXT)
        }
        if (title.isEmpty()) invalid()
        if (title.length > MAX_TITLE_CHARS || points.size > MAX_POINTS || points.any { it.length > MAX_POINT_CHARS }) {
            invalid()
        }
        if (isMarkdown(title) || points.any(::isMarkdown)) invalid()
        return ImageNotes(title = title, keyPoints = points).also { notes ->
            if (notes.toEditableText().length > MAX_TOTAL_CHARS) invalid()
        }
    }

    private fun parseObject(raw: String): JsonObject {
        val cleaned = LlmOutputCleaner.clean(raw)
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) invalid()
        return try {
            json.parseToJsonElement(cleaned.substring(start, end + 1)) as? JsonObject ?: invalid()
        } catch (_: SerializationException) {
            invalid()
        } catch (_: IllegalArgumentException) {
            invalid()
        }
    }

    private fun normalize(text: String): String = text.replace(controlChars, "").replace(whitespace, " ").trim()

    /** Có ít nhất một chữ hoặc số ngoài các dấu `[không rõ]`. */
    private fun hasContent(text: String): Boolean =
        text.replace(ImageNotesPrompt.UNREADABLE_MARKER, "").any { it.isLetterOrDigit() }

    private fun isMarkdown(text: String): Boolean = markdown.any { it.containsMatchIn(text) }

    private fun invalid(): Nothing = throw ImageNotesException(ImageNotesFailure.INVALID_RESPONSE)
}
