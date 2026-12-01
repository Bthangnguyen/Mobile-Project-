package com.lttbdd.socialagent.data.social

import com.lttbdd.socialagent.core.model.ChannelType
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SocialCommentReaderTest {
    @Test
    fun facebookKeepsGraphHostAndUsesOnlyTheReturnedCursor() = runTest {
        val reader = reader { request ->
            assertEquals("graph.facebook.com", request.url.host)
            assertEquals("/v26.0/123_1/comments", request.url.encodedPath)
            assertEquals("Bearer fake-token", request.header("Authorization"))
            assertNull(request.url.queryParameter("access_token"))
            val after = request.url.queryParameter("after")
            if (after == null) {
                response(request, """
                    {"data":[{"id":"1","from":{"name":"Lan"},"message":"Chào","created_time":"2026-11-29T00:00:00+0000"}],
                     "paging":{"cursors":{"after":"a+b="},"next":"https://elsewhere.test/?access_token=never-use"}}
                """)
            } else {
                assertEquals("a+b=", after)
                response(request, """{"data":[],"paging":{"cursors":{"after":"unused"}}}""")
            }
        }

        val first = reader.fetchPage(ChannelType.FACEBOOK, "123_1", "fake-token", null)
        assertEquals("Lan", first.comments.single().authorName)
        assertEquals("Chào", first.comments.single().text)
        assertEquals(1795910400000L, first.comments.single().createdAtMillis)
        assertEquals("a+b=", first.next)
        assertNull(reader.fetchPage(ChannelType.FACEBOOK, "123_1", "fake-token", first.next).next)
    }

    @Test
    fun linkedInUsesNextOffsetAndRestliHeaders() = runTest {
        val reader = reader { request ->
            assertEquals("api.linkedin.com", request.url.host)
            if (!request.url.encodedPath.endsWith("/comments")) {
                return@reader response(request, """{"commentsSummary":{"totalFirstLevelComments":1}}""")
            }
            assertEquals("/rest/socialActions/urn%3Ali%3AugcPost%3A42/comments", request.url.encodedPath)
            assertEquals("2.0.0", request.header("X-Restli-Protocol-Version"))
            assertEquals("202610", request.header("LinkedIn-Version"))
            assertEquals("Bearer fake-token", request.header("Authorization"))
            when (request.url.queryParameter("start")) {
                "0" -> response(request, """
                    {"elements":[{"id":"7","actor":"urn:li:person:author","message":{"text":"Hello"},"created":{"time":123}}],
                     "paging":{"links":[{"rel":"next","href":"/rest/socialActions/ignored/comments?start=20&count=20"}]}}
                """)
                "20" -> response(request, """{"elements":[],"paging":{"links":[]}}""")
                else -> error("Unexpected offset")
            }
        }

        val first = reader.fetchPage(ChannelType.LINKEDIN, "urn:li:ugcPost:42", "fake-token", null)
        assertEquals("7", first.comments.single().id)
        assertEquals("Hello", first.comments.single().text)
        assertEquals("20", first.next)
        assertNull(reader.fetchPage(ChannelType.LINKEDIN, "urn:li:ugcPost:42", "fake-token", first.next).next)
    }

    @Test
    fun classifiesRateLimitAndServerErrorsAsRetryable() = runTest {
        val codes = mapOf(403 to false, 429 to true, 503 to true)
        for ((status, expected) in codes) {
            val reader = reader { response(it, "{}", status) }
            val error = runCatching { reader.fetchPage(ChannelType.FACEBOOK, "123_1", "fake-token", null) }
                .exceptionOrNull() as CommentApiException
            if (expected) assertTrue(error.retryable) else assertFalse(error.retryable)
        }
    }

    @Test
    fun graphRateLimitCodesOnHttp400AreRetryable() = runTest {
        for (code in listOf(4, 17, 32, 613, 80001)) {
            val reader = reader { response(it, """{"error":{"code":$code}}""", 400) }
            val error = runCatching { reader.fetchPage(ChannelType.FACEBOOK, "123_1", "token", null) }
                .exceptionOrNull() as CommentApiException
            assertTrue(error.retryable)
        }
    }

    @Test
    fun zeroCommentSummarySkipsCommentsEndpoint() = runTest {
        val reader = reader {
            assertFalse(it.url.encodedPath.endsWith("/comments"))
            response(it, """{"commentsSummary":{"totalFirstLevelComments":0}}""")
        }
        assertTrue(reader.fetchPage(ChannelType.LINKEDIN, "urn:li:share:42", "token", null).comments.isEmpty())
    }

    @Test
    fun emptySummarySkipsCommentsEndpoint() = runTest {
        assertSummaryWithoutComments("{}")
    }

    @Test
    fun likesOnlySummarySkipsCommentsEndpoint() = runTest {
        assertSummaryWithoutComments("""{"likesSummary":{"totalLikes":3}}""")
    }

    private suspend fun assertSummaryWithoutComments(summary: String) {
        var requests = 0
        val reader = reader {
            requests++
            assertFalse(it.url.encodedPath.endsWith("/comments"))
            response(it, summary)
        }
        val page = reader.fetchPage(ChannelType.LINKEDIN, "urn:li:share:42", "token", null)
        assertTrue(page.comments.isEmpty())
        assertNull(page.next)
        assertEquals(1, requests)
    }

    @Test
    fun permissionAndIdentityFailuresAreNotEmptySummaries() = runTest {
        for (status in listOf(401, 403, 404)) {
            var requests = 0
            val reader = reader {
                requests++
                assertFalse(it.url.encodedPath.endsWith("/comments"))
                response(it, "{}", status)
            }
            val error = runCatching {
                reader.fetchPage(ChannelType.LINKEDIN, "urn:li:share:42", "token", null)
            }.exceptionOrNull() as CommentApiException
            assertEquals(status, error.status)
            assertEquals(if (status == 404) 2 else 1, requests)
        }
    }

    @Test
    fun missingSocialActionsAreEmptyOnlyIfPostStillExists() = runTest {
        var postStatus = 200
        val reader = reader {
            if (it.url.encodedPath.startsWith("/rest/posts/")) {
                response(it, """{"author":"urn:li:person:member"}""", postStatus)
            } else response(it, "{}", 404)
        }
        assertTrue(reader.fetchPage(ChannelType.LINKEDIN, "urn:li:share:42", "token", null).comments.isEmpty())
        postStatus = 404
        assertTrue(runCatching {
            reader.fetchPage(ChannelType.LINKEDIN, "urn:li:share:42", "token", null)
        }.exceptionOrNull() is CommentApiException)
    }

    @Test
    fun oversizedResponseBodyFailsWithoutRetry() = runTest {
        val hugePayload = "{\"data\":[\"" + "a".repeat(4 * 1024 * 1024 + 64) + "\"]}"
        val reader = reader { response(it, hugePayload) }
        val error = runCatching {
            reader.fetchPage(ChannelType.FACEBOOK, "123_1", "token", null)
        }.exceptionOrNull() as? CommentApiException
        assertTrue(error != null && !error.retryable)
    }

    private fun reader(response: (Request) -> Response) =
        SocialCommentReader(OkHttpClient.Builder().addInterceptor { response(it.request()) }.build())

    private fun response(request: Request, body: String, code: Int = 200) =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("test")
            .body(body.toResponseBody("application/json".toMediaType())).build()
}
