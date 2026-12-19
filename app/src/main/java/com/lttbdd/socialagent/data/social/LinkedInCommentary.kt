package com.lttbdd.socialagent.data.social

// Nhận hashtag có ít nhất một chữ cái theo quy tắc viết bài của #27.
private val hashtagPattern = Regex("""(?<![\p{L}\p{M}\p{N}_&/#\\])#(?=[\p{N}_]*\p{L})([\p{L}\p{M}\p{N}_]+)""")

/**
 * Biểu diễn Little Text Format dùng chung khi POST và đối soát GET của Posts API.
 * Chỉ áp dụng cho bản nháp gốc; response GET đã ở định dạng này, không escape thêm lần nữa.
 */
internal fun formatLinkedInCommentary(text: String): String = buildString {
    var start = 0
    for (hashtag in hashtagPattern.findAll(text)) {
        appendEscapedLittleText(text.substring(start, hashtag.range.first))
        append("{hashtag|\\#|")
        appendEscapedLittleText(hashtag.groupValues[1])
        append('}')
        start = hashtag.range.last + 1
    }
    appendEscapedLittleText(text.substring(start))
}

private fun StringBuilder.appendEscapedLittleText(text: String) {
    for (character in text) {
        if (character in "|{}@[]()<>#\\*_~") append('\\')
        append(character)
    }
}
