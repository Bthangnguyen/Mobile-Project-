package com.lttbdd.socialagent.data.suggestion

import android.util.Xml
import java.io.IOException
import java.io.InputStream
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException

/** Lỗi tải/đọc nguồn xu hướng (#61). Không chứa URL hay nội dung phản hồi. */
enum class TrendFetchFailure { NETWORK, HTTP, TOO_LARGE, INVALID_FEED }

class TrendFetchException(val failure: TrendFetchFailure) : Exception(failure.name)

/** Một mục xu hướng vừa đọc từ feed, chưa gán id. [link] luôn mở được (`http`/`https`). */
data class ParsedTrend(val title: String, val headline: String?, val link: String)

/**
 * Đọc feed RSS 2.0 hoặc Atom bằng [XmlPullParser] có sẵn của Android (không thêm thư viện).
 *
 * - RSS: mỗi `<item>` lấy `<title>`, `<link>`; với Google Trends lấy thêm tiêu đề và link của
 *   `<ht:news_item>` đầu tiên (link bài báo hữu ích hơn link về trang Trends).
 * - Atom: mỗi `<entry>` lấy `<title>` và `href` của `<link>` đầu tiên.
 * - Gọn khoảng trắng, bỏ ký tự điều khiển, cắt độ dài; bỏ mục không có tiêu đề hoặc trùng tiêu đề.
 * - Bỏ mục không có link mở được ([safeHttpUrl]): người dùng phải luôn mở được nguồn của gợi ý.
 * - Tối đa [MAX_ITEMS] mục (chỉ đếm mục được giữ).
 *
 * Không xử lý DOCTYPE/entity ngoài (mặc định của parser Android), nên feed không thể kéo tệp hay URL khác vào.
 * Feed hỏng hoặc không phải RSS/Atom: ném [TrendFetchException] với [TrendFetchFailure.INVALID_FEED].
 */
object RssTrendParser {

    const val MAX_ITEMS = 20
    const val MAX_TITLE_CHARS = 120
    const val MAX_HEADLINE_CHARS = 200

    private val FEED_ROOTS = setOf("rss", "feed", "RDF")
    private val ITEM_TAGS = setOf("item", "entry")

    fun parse(input: InputStream, charset: String? = null): List<ParsedTrend> = try {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(input, charset)
        readFeed(parser)
    } catch (_: XmlPullParserException) {
        throw TrendFetchException(TrendFetchFailure.INVALID_FEED)
    } catch (_: IOException) {
        throw TrendFetchException(TrendFetchFailure.INVALID_FEED)
    }

    private fun readFeed(parser: XmlPullParser): List<ParsedTrend> {
        val results = mutableListOf<ParsedTrend>()
        val seenTitles = HashSet<String>()
        var rootSeen = false
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT && results.size < MAX_ITEMS) {
            if (event == XmlPullParser.START_TAG) {
                if (!rootSeen) {
                    if (parser.name !in FEED_ROOTS) throw TrendFetchException(TrendFetchFailure.INVALID_FEED)
                    rootSeen = true
                } else if (parser.name in ITEM_TAGS) {
                    val item = readItem(parser)
                    if (item != null && seenTitles.add(item.title.lowercase())) results += item
                }
            }
            event = parser.next()
        }
        if (!rootSeen) throw TrendFetchException(TrendFetchFailure.INVALID_FEED)
        return results
    }

    /** Đọc tới thẻ đóng của mục hiện tại; trả null khi mục không có tiêu đề dùng được hoặc không có link mở được. */
    private fun readItem(parser: XmlPullParser): ParsedTrend? {
        val itemDepth = parser.depth
        var title: String? = null
        var link: String? = null
        var headline: String? = null
        var newsLink: String? = null
        while (true) {
            val event = parser.next()
            if (event == XmlPullParser.END_DOCUMENT) throw TrendFetchException(TrendFetchFailure.INVALID_FEED)
            if (event == XmlPullParser.END_TAG && parser.depth == itemDepth) break
            if (event != XmlPullParser.START_TAG) continue
            val direct = parser.depth == itemDepth + 1
            when (parser.name) {
                "title" -> if (direct && title == null) title = parser.nextText()
                "link" -> if (direct && link == null) {
                    link = parser.getAttributeValue(null, "href") ?: parser.nextText()
                }
                "news_item_title" -> if (headline == null) headline = parser.nextText()
                "news_item_url" -> if (newsLink == null) newsLink = parser.nextText()
            }
        }
        val cleanTitle = clean(title, MAX_TITLE_CHARS) ?: return null
        val openableLink = safeHttpUrl(newsLink) ?: safeHttpUrl(link) ?: return null
        return ParsedTrend(
            title = cleanTitle,
            headline = clean(headline, MAX_HEADLINE_CHARS),
            link = openableLink,
        )
    }

    /** Gọn khoảng trắng, bỏ ký tự điều khiển, cắt theo [maxChars]; rỗng thì trả null. */
    internal fun clean(raw: String?, maxChars: Int): String? {
        if (raw == null) return null
        val collapsed = raw
            .filterNot { it.isISOControl() && !it.isWhitespace() }
            .replace(WHITESPACE, " ")
            .trim()
        if (collapsed.isEmpty()) return null
        return truncate(collapsed, maxChars)
    }

    private val WHITESPACE = Regex("\\s+")
}

/**
 * Link nguồn mở được cho gợi ý topic: URL `http`/`https` hợp lệ theo OkHttp, đã chuẩn hoá; ngược lại trả null.
 * Từ chối link có userinfo (`https://facebook.com@evil.example`) vì dễ giả mạo tên miền khi người dùng bấm mở.
 */
internal fun safeHttpUrl(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    val url = trimmed.toHttpUrlOrNull() ?: return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
    return url.toString()
}

/** Cắt chuỗi không làm vỡ cặp surrogate (emoji), thêm dấu "…" khi bị cắt. */
internal fun truncate(text: String, maxChars: Int): String {
    if (text.length <= maxChars) return text
    var end = maxChars - 1
    if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
    return text.substring(0, end).trimEnd() + "…"
}
