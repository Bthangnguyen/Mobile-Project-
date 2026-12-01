package com.lttbdd.socialagent.feature.review

/**
 * Một đoạn văn trong nội dung bản nháp kèm vị trí ký tự chính xác để thay thế an toàn (F4, Issue #35).
 */
data class DraftParagraph(
    val index: Int,
    val text: String,
    val startOffset: Int,
    val endOffset: Int,
)

/**
 * Tách nội dung bài viết thành các đoạn văn (phân tách bởi dòng trống) và thay thế chính xác
 * đúng một đoạn đã chọn mà không làm thay đổi các đoạn còn lại hay định dạng phân tách xung quanh.
 */
object DraftParagraphEditor {

    private val BLANK_LINE_SEPARATOR = Regex("""\r?\n[ \t]*\r?\n+""")

    /** Tách [text] thành danh sách các đoạn không rỗng theo thứ tự xuất hiện. */
    fun splitParagraphs(text: String): List<DraftParagraph> {
        if (text.isBlank()) return emptyList()

        val result = mutableListOf<DraftParagraph>()
        var cursor = 0
        var paragraphIndex = 0

        fun addSegment(rawStart: Int, rawEnd: Int) {
            if (rawStart >= rawEnd) return
            var start = rawStart
            var end = rawEnd
            while (start < end && text[start].isWhitespace()) start++
            while (end > start && text[end - 1].isWhitespace()) end--
            if (start < end) {
                result.add(
                    DraftParagraph(
                        index = paragraphIndex++,
                        text = text.substring(start, end),
                        startOffset = start,
                        endOffset = end,
                    ),
                )
            }
        }

        for (match in BLANK_LINE_SEPARATOR.findAll(text)) {
            addSegment(cursor, match.range.first)
            cursor = match.range.last + 1
        }
        addSegment(cursor, text.length)
        return result
    }

    /**
     * Thay thế duy nhất đoạn [target] trong [originalText] bằng [rewrittenParagraph].
     * Trả về `null` nếu [rewrittenParagraph] rỗng hoặc vị trí của [target] không còn khớp [originalText].
     */
    fun replaceParagraph(
        originalText: String,
        target: DraftParagraph,
        rewrittenParagraph: String,
    ): String? {
        val replacement = rewrittenParagraph.trim()
        if (replacement.isEmpty()) return null
        if (target.startOffset < 0 || target.endOffset > originalText.length || target.startOffset > target.endOffset) {
            return null
        }
        if (originalText.substring(target.startOffset, target.endOffset) != target.text) {
            return null
        }
        return buildString(originalText.length - target.text.length + replacement.length) {
            append(originalText, 0, target.startOffset)
            append(replacement)
            append(originalText, target.endOffset, originalText.length)
        }
    }

    /** Tạo nhãn xem trước ngắn gọn cho chip chọn đoạn văn. */
    fun buildPreviewSnippet(text: String, maxChars: Int = 36): String {
        val singleLine = text.replace(Regex("""\s+"""), " ").trim()
        if (singleLine.length <= maxChars) return singleLine
        return singleLine.take(maxChars - 1).trimEnd() + "…"
    }
}
