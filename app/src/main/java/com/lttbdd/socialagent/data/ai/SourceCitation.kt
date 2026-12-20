package com.lttbdd.socialagent.data.ai

import com.lttbdd.socialagent.core.model.ContentLanguage
import com.lttbdd.socialagent.core.model.SourceArticle
import com.lttbdd.socialagent.core.model.SourceKind
import java.text.Normalizer
import java.util.Locale
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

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

    private val whitespace = Regex("[\\s\\u00A0]+")
    private val sentenceBreak = Regex("(?<=[.!?…])\\s+|\\n+")
    private val quoteChars = Regex("[\"“”„«»‘’'`]")
    private val urlToken = Regex("(?i)https?://[^\\s<>\"“”‘’]+")
    private val urlTrailingPunctuation = charArrayOf('.', ',', ';', ':', '!', '?', ')', ']', '}', '»', '…', '\'')

    /** Dòng bắt đầu bằng nhãn nguồn ("Nguồn:", "Source:"), cho phép ký hiệu đứng trước như "🔗 " hay "- ". */
    private val citationLabel = Regex("^[^\\p{L}\\p{N}]*(nguồn|source)\\s*[:：]", RegexOption.IGNORE_CASE)
    private val extraBlankLines = Regex("\\n{3,}")

    /** Dòng nguồn ở cuối bài, ví dụ `Nguồn: Tên bài (Tên trang) - https://...`. */
    fun line(source: SourceArticle, language: ContentLanguage): String {
        val label = when (language) {
            ContentLanguage.VI -> "Nguồn"
            ContentLanguage.EN -> "Source"
        }
        val name = displayName(source)
        return if (name.isEmpty()) "$label: ${source.url}" else "$label: $name - ${source.url}"
    }

    /**
     * Bài đã KẾT THÚC bằng dòng nguồn hoàn chỉnh chưa: dòng cuối (không tính dòng trống) có link trùng đúng link nguồn
     * ([isSameUrl]) và có tên bài/tên trang như trong [line]. Link chỉ nằm giữa bài, hay dòng cuối chỉ có link mà thiếu
     * tên bài/tên trang, đều chưa tính là đã ghi nguồn.
     */
    fun hasCitation(text: String, source: SourceArticle): Boolean {
        val last = text.lineSequence().lastOrNull { it.isNotBlank() } ?: return false
        if (!mentionsUrl(last, source.url)) return false
        val name = normalize(displayName(source))
        return name.isEmpty() || normalize(last).contains(name)
    }

    /**
     * Đảm bảo bài kết thúc bằng dòng nguồn hoàn chỉnh ([line]); đã có thì giữ nguyên để không thêm trùng.
     * Dòng nguồn LLM tự viết cho đúng link này nhưng chưa đủ (ví dụ chỉ `Source: <link>`) hoặc không nằm cuối bài thì
     * được bỏ đi và thay bằng dòng chuẩn ở cuối, để bài không có hai dòng nguồn.
     * Nội dung trích từ ảnh (#59) không có link nên không thêm dòng nguồn.
     */
    fun ensure(text: String, source: SourceArticle?, language: ContentLanguage): String {
        if (source == null || source.kind != SourceKind.WEB_ARTICLE || hasCitation(text, source)) return text
        val lines = text.lines()
        val kept = lines.filterNot { isCitationLineFor(it, source) }
        val body = if (kept.size == lines.size) text else kept.joinToString("\n").replace(extraBlankLines, "\n\n")
        val trimmed = body.trimEnd()
        val citation = line(source, language)
        return if (trimmed.isEmpty()) citation else trimmed + "\n\n" + citation
    }

    /**
     * Hai link có cùng là một trang không. So sánh sau khi parse: host (không phân biệt hoa thường, bỏ `www.`), cổng,
     * thông tin đăng nhập, đường dẫn (bỏ `/` cuối) và query phải trùng; bỏ qua `http`/`https` và phần `#...`.
     * Vì vậy `.../blog/ai` khác `.../blog/ai-agent`, và `notexample.com` khác `example.com`.
     */
    fun isSameUrl(first: String, second: String): Boolean {
        val a = first.trim().toHttpUrlOrNull() ?: return false
        val b = second.trim().toHttpUrlOrNull() ?: return false
        return a.comparableHost() == b.comparableHost() &&
            a.explicitPort() == b.explicitPort() &&
            a.encodedUsername == b.encodedUsername &&
            a.encodedPassword == b.encodedPassword &&
            a.encodedPath.trimEnd('/') == b.encodedPath.trimEnd('/') &&
            a.encodedQuery.orEmpty() == b.encodedQuery.orEmpty()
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
     * Số câu liên tiếp dài nhất của bài nguồn được chép nguyên văn vào [post] (bỏ qua hoa/thường, ngoặc kép,
     * khoảng trắng).
     *
     * Chuỗi được tính theo VỊ TRÍ trong bài: câu thứ i+1 của bài nguồn chỉ nối tiếp chuỗi khi nó nằm ngay sau câu thứ i
     * trong [post] (giữa hai câu chỉ có khoảng trắng hoặc ngoặc kép). Vì vậy các câu bị đảo thứ tự hoặc có câu tự viết
     * xen giữa không bị tính là liên tiếp. Câu ngắn cũng được tính: câu ngắn của bài nguồn mà bài không chép đúng vị trí
     * sẽ ngắt chuỗi, còn ba câu ngắn chép liền nhau theo đúng thứ tự vẫn bị phát hiện. Một câu ngắn trùng ngẫu nhiên
     * ở chỗ khác không làm chuỗi dài thêm vì không nằm sát câu trước.
     */
    fun longestCopiedRun(post: String, sourceText: String): Int {
        val normalizedPost = normalize(post)
        if (normalizedPost.isEmpty()) return 0
        val sentences = sourceText.split(sentenceBreak)
            .map(::normalize)
            .filter { sentence -> sentence.any(Char::isLetterOrDigit) }
        var longest = 0
        // Vị trí kết thúc của từng lần xuất hiện câu trước trong bài -> độ dài chuỗi câu liên tiếp kết thúc ở đó.
        var previous = emptyMap<Int, Int>()
        for (sentence in sentences) {
            val current = HashMap<Int, Int>()
            for (start in occurrences(normalizedPost, sentence)) {
                // normalize gộp khoảng trắng nên giữa hai câu liền nhau có nhiều nhất một dấu cách.
                val chained = previous[start]
                    ?: previous[start - 1]?.takeIf { normalizedPost[start - 1] == ' ' }
                    ?: 0
                val run = chained + 1
                val end = start + sentence.length
                current[end] = maxOf(current[end] ?: 0, run)
                longest = maxOf(longest, run)
            }
            previous = current
        }
        return longest
    }

    /** Tên hiển thị trong dòng nguồn: tiêu đề (cắt nếu quá dài) kèm tên trang, không lặp tên trang. */
    private fun displayName(source: SourceArticle): String {
        val title = source.title.replace(whitespace, " ").trim().let { title ->
            if (title.length > TITLE_MAX_CHARS) title.take(TITLE_MAX_CHARS - 1).trimEnd() + "…" else title
        }
        val site = source.siteName.replace(whitespace, " ").trim()
        return when {
            title.isEmpty() -> site
            site.isEmpty() || title.contains(site, ignoreCase = true) -> title
            else -> "$title ($site)"
        }
    }

    /** Dòng nguồn LLM tự viết cho đúng bài này: có nhãn nguồn và có link trùng link nguồn. */
    private fun isCitationLineFor(line: String, source: SourceArticle): Boolean =
        citationLabel.containsMatchIn(line) && mentionsUrl(line, source.url)

    /** Dòng có chứa link trùng đúng [url] (theo [isSameUrl]); dấu câu dính ở cuối link được bỏ khi so. */
    private fun mentionsUrl(line: String, url: String): Boolean = urlToken.findAll(line).any { match ->
        val token = match.value
        isSameUrl(token, url) || isSameUrl(token.trimEnd(*urlTrailingPunctuation), url)
    }

    /** Vị trí các lần [needle] xuất hiện trong [text] như một cụm riêng, không nằm giữa một từ. */
    private fun occurrences(text: String, needle: String): List<Int> {
        if (needle.isEmpty()) return emptyList()
        val checkStart = needle.first().isLetterOrDigit()
        val checkEnd = needle.last().isLetterOrDigit()
        val result = mutableListOf<Int>()
        var index = text.indexOf(needle)
        while (index >= 0) {
            val end = index + needle.length
            val startOk = !checkStart || index == 0 || !text[index - 1].isLetterOrDigit()
            val endOk = !checkEnd || end == text.length || !text[end].isLetterOrDigit()
            if (startOk && endOk) result += index
            index = text.indexOf(needle, index + 1)
        }
        return result
    }

    private fun HttpUrl.comparableHost(): String = host.lowercase(Locale.ROOT).removePrefix("www.")

    /** Cổng ghi rõ trong link; cổng mặc định của scheme coi như không ghi, để `http`/`https` so được với nhau. */
    private fun HttpUrl.explicitPort(): Int? = port.takeIf { it != HttpUrl.defaultPort(scheme) }

    private fun normalize(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFC)
        .replace(quoteChars, "")
        .replace(whitespace, " ")
        .trim()
        .lowercase(Locale.ROOT)
}
