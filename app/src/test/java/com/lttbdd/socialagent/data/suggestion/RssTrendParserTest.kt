package com.lttbdd.socialagent.data.suggestion

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Parser RSS/Atom của nguồn xu hướng (#61). Chạy Robolectric để có XmlPullParser của Android. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RssTrendParserTest {

    private fun parse(xml: String) = RssTrendParser.parse(xml.byteInputStream(), "UTF-8")

    @Test
    fun `reads google trends rss items with first news headline and link`() {
        val trends = parse(googleTrendsRss(count = 2))

        assertEquals(2, trends.size)
        assertEquals("trend 1", trends[0].title)
        assertEquals("Headline 1 & more", trends[0].headline)
        assertEquals("https://news.example.com/1", trends[0].link)
        assertEquals("trend 2", trends[1].title)
    }

    @Test
    fun `falls back to item link when there is no news item`() {
        val xml = """
            <rss version="2.0"><channel><title>Feed</title>
            <item><title> Chủ đề   một </title><link>https://example.com/a</link></item>
            </channel></rss>
        """.trimIndent()

        val trend = parse(xml).single()

        assertEquals("Chủ đề một", trend.title)
        assertNull(trend.headline)
        assertEquals("https://example.com/a", trend.link)
    }

    @Test
    fun `reads atom entries`() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>Atom feed</title>
              <link href="https://example.com/"/>
              <entry><title>Atom trend</title><link href="https://example.com/atom-1"/></entry>
            </feed>
        """.trimIndent()

        val trend = parse(xml).single()

        assertEquals("Atom trend", trend.title)
        assertEquals("https://example.com/atom-1", trend.link)
    }

    @Test
    fun `keeps at most twenty items`() {
        assertEquals(RssTrendParser.MAX_ITEMS, parse(googleTrendsRss(count = 25)).size)
    }

    @Test
    fun `drops items without title, duplicate titles and unsafe links`() {
        val xml = """
            <rss version="2.0"><channel>
            <item><title>   </title><link>https://example.com/empty</link></item>
            <item><title>Same</title><link>javascript:alert(1)</link></item>
            <item><title>same</title><link>https://example.com/dup</link></item>
            <item><title>Other</title><link>ftp://example.com/file</link></item>
            </channel></rss>
        """.trimIndent()

        val trends = parse(xml)

        assertEquals(listOf("Same", "Other"), trends.map { it.title })
        assertNull(trends[0].link)
        assertNull(trends[1].link)
    }

    @Test
    fun `cuts very long titles`() {
        val xml = """<rss version="2.0"><channel><item><title>${"a".repeat(300)}</title></item></channel></rss>"""

        val title = parse(xml).single().title

        assertEquals(RssTrendParser.MAX_TITLE_CHARS, title.length)
        assertTrue(title.endsWith("…"))
    }

    @Test
    fun `empty feed gives empty list`() {
        assertTrue(parse("""<rss version="2.0"><channel><title>Empty</title></channel></rss>""").isEmpty())
    }

    @Test
    fun `broken xml is an invalid feed`() {
        assertInvalid("""<rss version="2.0"><channel><item><title>Broken</item></channel>""")
    }

    @Test
    fun `html page is an invalid feed`() {
        assertInvalid("<html><body><p>404 Not Found</p></body></html>")
    }

    @Test
    fun `empty body is an invalid feed`() {
        assertInvalid("")
    }

    private fun assertInvalid(xml: String) {
        try {
            parse(xml)
            fail("Expected TrendFetchException")
        } catch (error: TrendFetchException) {
            assertEquals(TrendFetchFailure.INVALID_FEED, error.failure)
        }
    }
}

/** RSS giống định dạng Google Trends "Trending now" (có namespace `ht`). */
internal fun googleTrendsRss(count: Int): String = buildString {
    append("""<?xml version="1.0" encoding="UTF-8"?>""")
    append(
        """<rss xmlns:atom="http://www.w3.org/2005/Atom" xmlns:ht="https://trends.google.com/trending/rss" """ +
            """version="2.0"><channel><title>Daily Search Trends</title>""",
    )
    append("""<link>https://trends.google.com/trending/rss?geo=VN</link>""")
    for (i in 1..count) {
        append("<item><title>trend $i</title><ht:approx_traffic>100+</ht:approx_traffic>")
        append("<link>https://trends.google.com/trending/rss?geo=VN</link>")
        append("<ht:news_item><ht:news_item_title>Headline $i &amp; more</ht:news_item_title>")
        append("<ht:news_item_url>https://news.example.com/$i</ht:news_item_url></ht:news_item>")
        append("<ht:news_item><ht:news_item_title>Second $i</ht:news_item_title>")
        append("<ht:news_item_url>https://news.example.com/second-$i</ht:news_item_url></ht:news_item>")
        append("</item>")
    }
    append("</channel></rss>")
}
