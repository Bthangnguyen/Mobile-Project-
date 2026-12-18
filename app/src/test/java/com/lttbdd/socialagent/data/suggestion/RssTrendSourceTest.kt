package com.lttbdd.socialagent.data.suggestion

import android.app.Application
import com.lttbdd.socialagent.core.model.ContentLanguage
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Tải xu hướng qua HTTP thật tới [MockWebServer] (#61); không gọi Google Trends. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RssTrendSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: RssTrendSource
    private val requestedLanguages = mutableListOf<ContentLanguage>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        source = RssTrendSource(
            client = OkHttpClient(),
            feedFor = { language ->
                requestedLanguages += language
                val geo = if (language == ContentLanguage.VI) "VN" else "US"
                TrendFeed(server.url("/trending/rss?geo=$geo").toString(), "Test Trends ($geo)")
            },
        )
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun respond(code: Int = 200, body: String, contentType: String = "text/xml; charset=utf-8") {
        server.enqueue(MockResponse.Builder().code(code).addHeader("Content-Type", contentType).body(body).build())
    }

    @Test
    fun `fetches trends for the selected language and assigns ids`() = runBlocking {
        respond(body = googleTrendsRss(count = 3))

        val trends = source.fetch(ContentLanguage.VI)

        assertEquals(listOf("t1", "t2", "t3"), trends.map { it.id })
        assertEquals("trend 1", trends[0].title)
        assertEquals("https://news.example.com/1", trends[0].link)
        assertEquals("Test Trends (VN)", trends[0].sourceName)
        assertEquals(listOf(ContentLanguage.VI), requestedLanguages)
    }

    @Test
    fun `request carries no user data`() = runBlocking {
        respond(body = googleTrendsRss(count = 1))

        source.fetch(ContentLanguage.EN)
        val request = server.takeRequest()

        assertEquals("GET", request.method)
        assertEquals("/trending/rss?geo=US", request.target)
        assertEquals(0L, request.bodySize)
        assertNull(request.headers["Cookie"])
        assertNull(request.headers["Authorization"])
        assertTrue(request.headers["User-Agent"].orEmpty().startsWith("Mozilla/5.0 (Linux; Android) SocialAgent"))
    }

    @Test
    fun `http error is reported without parsing`() = runBlocking {
        respond(code = 500, body = "oops", contentType = "text/plain")

        assertFailure(TrendFetchFailure.HTTP)
    }

    @Test
    fun `broken feed is reported as invalid`() = runBlocking {
        respond(body = "<rss><channel><item><title>x</channel>")

        assertFailure(TrendFetchFailure.INVALID_FEED)
    }

    @Test
    fun `empty feed gives no trends`() = runBlocking {
        respond(body = """<rss version="2.0"><channel><title>Empty</title></channel></rss>""")

        assertTrue(source.fetch(ContentLanguage.VI).isEmpty())
    }

    @Test
    fun `too large feed is rejected`() = runBlocking {
        respond(body = "<rss>" + " ".repeat((RssTrendSource.MAX_BYTES + 10).toInt()) + "</rss>")

        assertFailure(TrendFetchFailure.TOO_LARGE)
    }

    @Test
    fun `default client refuses redirects that switch between https and http`() {
        val client = RssTrendSource.defaultClient()

        assertFalse(client.followSslRedirects)
        assertTrue(client.cookieJar === CookieJar.NO_COOKIES)
        assertNull(client.cache)
    }

    @Test
    fun `redirect that is not followed is reported as an http failure`() = runBlocking {
        server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "http://example.invalid/rss").build())
        val noRedirects = RssTrendSource(
            client = OkHttpClient.Builder().followRedirects(false).build(),
            feedFor = { TrendFeed(server.url("/trending/rss").toString(), "Test") },
        )

        try {
            noRedirects.fetch(ContentLanguage.VI)
            fail("Expected TrendFetchException")
        } catch (error: TrendFetchException) {
            assertEquals(TrendFetchFailure.HTTP, error.failure)
        }
    }

    @Test
    fun `unreachable server is a network failure`() = runBlocking {
        val url = server.url("/trending/rss").toString()
        server.close()
        val offline = RssTrendSource(client = OkHttpClient(), feedFor = { TrendFeed(url, "Test") })

        try {
            offline.fetch(ContentLanguage.VI)
            fail("Expected TrendFetchException")
        } catch (error: TrendFetchException) {
            assertEquals(TrendFetchFailure.NETWORK, error.failure)
        }
    }

    private suspend fun assertFailure(expected: TrendFetchFailure) {
        try {
            source.fetch(ContentLanguage.VI)
            fail("Expected TrendFetchException")
        } catch (error: TrendFetchException) {
            assertEquals(expected, error.failure)
        }
    }
}
