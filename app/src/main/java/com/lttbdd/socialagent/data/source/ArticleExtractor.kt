package com.lttbdd.socialagent.data.source

import com.lttbdd.socialagent.core.model.SourceArticle
import java.io.ByteArrayInputStream
import java.nio.charset.Charset
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * Trích nội dung chính của một trang bài viết bằng Jsoup (Issue #58). Hàm thuần, không gọi mạng, không chạy JavaScript.
 *
 * Các bước:
 * 1. Lấy tiêu đề (`og:title` → `twitter:title` → `<title>` → `<h1>`), tên trang (`og:site_name` → domain)
 *    và link ghi nguồn (`canonical` cùng site → URL sau chuyển hướng).
 * 2. Bỏ script, style, menu, header/footer, form, quảng cáo và các khối có class/id kiểu quảng cáo, chia sẻ, bình luận.
 * 3. Chọn khối chính: `article`/`main` dài nhất, nếu không đủ thì khối cha chứa nhiều chữ trong `<p>` nhất.
 * 4. Ghép các đoạn (p, tiêu đề phụ, li, blockquote) thành văn bản; dưới [minChars] ký tự thì báo
 *    [ArticleFetchFailure.NO_CONTENT].
 */
class ArticleExtractor(
    private val minChars: Int = MIN_CONTENT_CHARS,
    private val maxChars: Int = MAX_TEXT_CHARS,
) {

    /** Parse [html] (bytes); [charset] lấy từ header, `null` thì Jsoup tự nhận từ BOM/thẻ meta. */
    fun extract(html: ByteArray, charset: Charset?, pageUrl: HttpUrl): SourceArticle {
        val document = Jsoup.parse(ByteArrayInputStream(html), charset?.name(), pageUrl.toString())
        return extract(document, pageUrl)
    }

    fun extract(html: String, pageUrl: HttpUrl): SourceArticle =
        extract(Jsoup.parse(html, pageUrl.toString()), pageUrl)

    private fun extract(document: Document, pageUrl: HttpUrl): SourceArticle {
        val siteName = meta(document, "meta[property=og:site_name]") ?: displayHost(pageUrl)
        val title = meta(document, "meta[property=og:title]")
            ?: meta(document, "meta[name=twitter:title]")
            ?: document.title().normalizeSpace().ifEmpty { null }
            ?: document.selectFirst("h1")?.text()?.normalizeSpace()?.ifEmpty { null }
            ?: siteName
        val citationUrl = canonicalUrl(document, pageUrl) ?: SourceUrl.withoutFragment(pageUrl)

        removeBoilerplate(document)
        val text = mainText(document)
        if (text.length < minChars) throw ArticleFetchException(ArticleFetchFailure.NO_CONTENT)

        return SourceArticle(
            url = citationUrl.toString(),
            title = title.take(MAX_TITLE_CHARS),
            siteName = siteName.take(MAX_SITE_CHARS),
            text = text.take(maxChars),
        )
    }

    private fun meta(document: Document, query: String): String? =
        document.selectFirst(query)?.attr("content")?.normalizeSpace()?.ifEmpty { null }

    /**
     * Chỉ nhận `canonical` cùng site với trang đã tải: nội dung trang không tin cậy,
     * không để trang tự trỏ link ghi nguồn sang domain khác.
     * Canonical không đạt [SourceUrl.isAcceptable] (vd. `https://user:pass@example.com/...`) bị bỏ, dùng URL trang:
     * thông tin đăng nhập nhúng trong link không được lọt vào dòng ghi nguồn, prompt hay bản nháp.
     */
    private fun canonicalUrl(document: Document, pageUrl: HttpUrl): HttpUrl? {
        val href = document.selectFirst("link[rel=canonical][href]")?.absUrl("href")?.ifEmpty { null } ?: return null
        val url = href.toHttpUrlOrNull() ?: return null
        if (!SourceUrl.isAcceptable(url)) return null
        if (!isSameSite(url.host, pageUrl.host)) return null
        return SourceUrl.withoutFragment(url)
    }

    private fun isSameSite(first: String, second: String): Boolean {
        val a = first.lowercase().removePrefix("www.")
        val b = second.lowercase().removePrefix("www.")
        return a == b || a.endsWith(".$b") || b.endsWith(".$a")
    }

    private fun displayHost(url: HttpUrl): String = url.host.removePrefix("www.")

    private fun removeBoilerplate(document: Document) {
        document.select(BOILERPLATE_QUERY).remove()
        document.allElements
            .filter { it.tagName() !in PROTECTED_TAGS && JUNK_NAME.containsMatchIn("${it.className()} ${it.id()}") }
            .forEach { it.remove() }
    }

    private fun mainText(document: Document): String {
        val body = document.body() ?: return ""
        val container = document.select(MAIN_QUERY)
            .map { it to blocks(it).sumOf(String::length) }
            .filter { (_, length) -> length >= minChars }
            .maxByOrNull { (_, length) -> length }
            ?.first
            ?: densestParagraphParent(body)
            ?: body
        return blocks(container).joinToString("\n\n")
    }

    /** Khối cha có tổng độ dài các đoạn `<p>` lớn nhất (đoạn con trực tiếp tính đủ, cấp ông tính một nửa). */
    private fun densestParagraphParent(body: Element): Element? {
        val scores = HashMap<Element, Int>()
        for (paragraph in body.select("p")) {
            val length = paragraph.text().normalizeSpace().length
            if (length < MIN_PARAGRAPH_CHARS) continue
            val parent = paragraph.parent() ?: continue
            scores[parent] = (scores[parent] ?: 0) + length
            parent.parent()?.let { grandParent -> scores[grandParent] = (scores[grandParent] ?: 0) + length / 2 }
        }
        return scores.maxByOrNull { it.value }?.key
    }

    /** Các đoạn văn "lá" (không chứa đoạn khác bên trong) để không lặp chữ; bỏ đoạn trống và đoạn trùng liền kề. */
    private fun blocks(container: Element): List<String> {
        val texts = container.select(BLOCK_QUERY)
            .filter { it.select(BLOCK_QUERY).size == 1 }
            .map { it.text().normalizeSpace() }
            .filter { it.isNotEmpty() }
        val result = if (texts.isEmpty()) {
            listOfNotNull(container.text().normalizeSpace().ifEmpty { null })
        } else {
            texts
        }
        return result.filterIndexed { index, text -> index == 0 || text != result[index - 1] }
    }

    private fun String.normalizeSpace(): String = replace(WHITESPACE, " ").trim()

    companion object {
        /** Ít hơn số ký tự này thì coi như không đọc được bài (trang cần đăng nhập, paywall, trang trống). */
        const val MIN_CONTENT_CHARS = 200

        /** Giới hạn nội dung giữ lại; prompt còn cắt ngắn hơn nữa. */
        const val MAX_TEXT_CHARS = 20_000

        private const val MAX_TITLE_CHARS = 300
        private const val MAX_SITE_CHARS = 100
        private const val MIN_PARAGRAPH_CHARS = 25

        private val WHITESPACE = Regex("[\\s\\u00A0]+")

        private const val BOILERPLATE_QUERY =
            "script, style, noscript, template, iframe, object, embed, svg, canvas, form, button, input, " +
                "select, textarea, nav, header, footer, aside, dialog, [hidden], [aria-hidden=true], " +
                "[role=navigation], [role=banner], [role=contentinfo], [role=complementary], [role=dialog]"

        private const val MAIN_QUERY = "article, main, [role=main], [itemprop=articleBody]"

        private const val BLOCK_QUERY = "h2, h3, h4, h5, h6, p, li, blockquote, pre"

        /** Không xoá các thẻ khung trang dù class có từ khoá (ví dụ `<body class="has-sidebar">`). */
        private val PROTECTED_TAGS = setOf("html", "body", "main", "article")

        /**
         * Từ khoá trong class/id của quảng cáo, chia sẻ, bình luận, paywall...
         * (so theo từng từ tách bởi `-`, `_`, khoảng trắng).
         */
        private val JUNK_NAME = Regex(
            "(?i)(?:^|[\\s_-])(?:ads?|advert\\w*|adsense|banner|sponsor\\w*|promo\\w*|cookie\\w*|consent|" +
                "newsletter|subscribe|subscription|paywall|share|sharing|social|related|recommend\\w*|" +
                "comments?|sidebar|breadcrumbs?|menu|navbar|nav|footer|popup|modal|outbrain|taboola)(?:$|[\\s_-])",
        )
    }
}
