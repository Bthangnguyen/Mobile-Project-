package com.lttbdd.socialagent.data.ai

import com.lttbdd.socialagent.core.model.ContentLanguage
import com.lttbdd.socialagent.core.model.SourceArticle
import com.lttbdd.socialagent.core.model.SourceKind
import java.text.Normalizer
import java.util.Locale

/**
 * Ghi nguồn và kiểm tra bài chia sẻ viết từ bài nguồn (F3, Issue #58). Hàm thuần, không gọi LLM.
 *
 * Dòng nguồn là một phần nội dung bài đăng, viết theo ngôn ngữ của bài ([ContentLanguage]) chứ không theo ngôn ngữ app,
 * nên không đặt trong `strings.xml` (giống quy tắc kênh trong [ChannelWritingRules]).
 */
object SourceCitation {

    /** Số ký tự nội dung nguồn tối đa đưa vào prompt. */
    const val PROMPT_CONTENT_MAX_CHARS = 8_000

    /** Số câu liên tiếp tối đa được chép nguyên văn từ bài nguồn. */
    const val MAX_COPIED_SENTENCES = 2

    private const val TITLE_MAX_CHARS = 150

    /** Câu ngắn hơn ngưỡng này (ví dụ "Xin chào.") dễ trùng ngẫu nhiên nên không tính là chép. */
    private const val MIN_SENTENCE_CHARS = 20

    private val whitespace = Regex("[\\s\\u00A0]+")
    private val sentenceBreak = Regex("(?<=[.!?…])\\s+|\\n+")
    private val quoteChars = Regex("[\"“”„«»‘’'`]")

    /** Dòng nguồn ở cuối bài, ví dụ `Nguồn: Tên bài (Tên trang) - https://...`. */
    fun line(source: SourceArticle, language: ContentLanguage): String {
        val label = when (language) {
            ContentLanguage.VI -> "Nguồn"
            ContentLanguage.EN -> "Source"
        }
        val title = source.title.replace(whitespace, " ").trim().let { title ->
            if (title.length > TITLE_MAX_CHARS) title.take(TITLE_MAX_CHARS - 1).trimEnd() + "…" else title
        }
        val site = source.siteName.replace(whitespace, " ").trim()
        val name = when {
            title.isEmpty() -> site
            site.isEmpty() || title.contains(site, ignoreCase = true) -> title
            else -> "$title ($site)"
        }
        return if (name.isEmpty()) "$label: ${source.url}" else "$label: $name - ${source.url}"
    }

    /** Bài đã có link nguồn chưa (so phần host + đường dẫn, bỏ qua `http(s)://`, `www.` và `/` cuối). */
    fun hasCitation(text: String, source: SourceArticle): Boolean {
        val core = source.url.trim()
            .replace(Regex("^(?i)https?://"), "")
            .replace(Regex("^(?i)www\\."), "")
            .trimEnd('/')
        if (core.isEmpty()) return false
        return text.contains(core, ignoreCase = true)
    }

    /**
     * Thêm dòng nguồn vào cuối bài nếu LLM quên; đã có link nguồn thì giữ nguyên để không thêm trùng.
     * Nội dung trích từ ảnh (#59) không có link nên không thêm dòng nguồn.
     */
    fun ensure(text: String, source: SourceArticle?, language: ContentLanguage): String {
        if (source == null || source.kind != SourceKind.WEB_ARTICLE || hasCitation(text, source)) return text
        return text.trimEnd() + "\n\n" + line(source, language)
    }

    /**
     * Nhãn ảnh trong nhật ký agent (#59): `[ảnh 1]` hoặc `[ảnh 1..n]`. Chỉ ghi số thứ tự, không ghi dữ liệu ảnh.
     */
    fun imageLabel(imageCount: Int): String = if (imageCount <= 1) "[ảnh 1]" else "[ảnh 1..$imageCount]"

    /** Cắt nội dung nguồn cho prompt, ưu tiên cắt ở ranh giới đoạn. */
    fun promptContent(text: String, maxChars: Int = PROMPT_CONTENT_MAX_CHARS): String {
        if (text.length <= maxChars) return text
        val cut = text.lastIndexOf("\n\n", startIndex = maxChars).takeIf { it >= maxChars / 2 } ?: maxChars
        return text.take(cut).trimEnd() + "\n…"
    }

    /**
     * Số câu liên tiếp dài nhất của bài nguồn xuất hiện nguyên văn trong [post] (bỏ qua hoa/thường, ngoặc kép,
     * khoảng trắng). Câu ngắn không làm tăng hay ngắt chuỗi.
     */
    fun longestCopiedRun(post: String, sourceText: String): Int {
        val normalizedPost = normalize(post)
        var longest = 0
        var run = 0
        for (sentence in sourceText.split(sentenceBreak)) {
            val normalized = normalize(sentence)
            if (normalized.length < MIN_SENTENCE_CHARS) continue
            if (normalizedPost.contains(normalized)) {
                run++
                longest = maxOf(longest, run)
            } else {
                run = 0
            }
        }
        return longest
    }

    private fun normalize(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFC)
        .replace(quoteChars, "")
        .replace(whitespace, " ")
        .trim()
        .lowercase(Locale.ROOT)
}
