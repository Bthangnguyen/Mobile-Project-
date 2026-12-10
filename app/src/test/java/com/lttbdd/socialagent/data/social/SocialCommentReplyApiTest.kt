package com.lttbdd.socialagent.data.social

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.data.comments.CommentReplyException
import com.lttbdd.socialagent.data.comments.ReplyFailure
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class SocialCommentReplyApiTest {
    private val facebook = Comment("456_7", ChannelType.FACEBOOK, "123_1", "Author", "Comment", 1)
    private val linkedin = facebook.copy(id = "7", channel = ChannelType.LINKEDIN, remotePostId = "urn:li:share:42")

    @Test fun automaticSendGuardRunsAfterLinkedInParentGetAndCanStopPost() = runTest {
        val fixture = CommentReplyApiFixture {
            """{"id":"7","object":"urn:li:activity:99","commentUrn":"urn:li:comment:(urn:li:activity:99,7)"}"""
        }
        val error = runCatching {
            fixture.api.reply(linkedin, "urn:li:person:owner", "fake", "Reply") {
                assertEquals(listOf("GET"), fixture.requests.map { it.method })
                throw IllegalStateException("Disabled before POST")
            }
        }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertEquals(listOf("GET"), fixture.requests.map { it.method })
    }

    @Test fun automaticFacebookGuardCanStopBeforeAnyRequest() = runTest {
        val fixture = CommentReplyApiFixture { error("Must not send") }
        assertTrue(runCatching {
            fixture.api.reply(facebook, "123", "fake", "Reply") { error("Disabled") }
        }.isFailure)
        assertTrue(fixture.requests.isEmpty())
    }

    @Test fun activityUrnIsUnavailableWithoutCallingPostsApi() = runTest {
        val fixture = CommentReplyApiFixture { error("Activity URN không được gửi tới Posts API") }
        val error = runCatching {
            fixture.api.postText(linkedin.copy(remotePostId = "urn:li:activity:99"), "fake")
        }.exceptionOrNull()
        assertEquals(ReplyFailure.POST_UNAVAILABLE, (error as CommentReplyException).failure)
        assertTrue(fixture.requests.isEmpty())
    }

    @Test fun postReadHttpFailureIsNotReportedAsSendFailure() = runTest {
        val fixture = CommentReplyApiFixture(404) { "{}" }
        val error = runCatching { fixture.api.postText(linkedin, "fake") }.exceptionOrNull()
        assertEquals(ReplyFailure.POST_UNAVAILABLE, (error as CommentReplyException).failure)
        assertEquals(listOf("GET"), fixture.requests.map { it.method })
    }

    @Test fun malformedPostResponseIsReportedAsPostUnavailable() = runTest {
        val fixture = CommentReplyApiFixture { "invalid json" }
        val error = runCatching { fixture.api.postText(linkedin, "fake") }.exceptionOrNull()
        assertEquals(ReplyFailure.POST_UNAVAILABLE, (error as CommentReplyException).failure)
    }

    @Test fun originalPostIsFetchedFromCorrectProviderAndNotFromAnExcerpt() = runTest {
        val fixture = CommentReplyApiFixture { request ->
            if (request.url.host == "graph.facebook.com") {
                assertEquals("/v26.0/123_1", request.url.encodedPath)
                assertEquals("message", request.url.queryParameter("fields"))
                """{"message":"Full Facebook post"}"""
            } else {
                assertEquals("/rest/posts/urn%3Ali%3Ashare%3A42", request.url.encodedPath)
                """{"commentary":"Full LinkedIn post"}"""
            }
        }
        assertEquals("Full Facebook post", fixture.api.postText(facebook, "fake"))
        assertEquals("Full LinkedIn post", fixture.api.postText(linkedin, "fake"))
    }

    @Test fun longUnicodePostIsReadWithoutTruncatingAt64KiB() = runTest {
        val text = "Nội dung bài viết gốc. ".repeat(4000)
        val fixture = CommentReplyApiFixture { """{"message":"$text"}""" }
        assertEquals(text, fixture.api.postText(facebook, "fake"))
    }

    @Test fun facebookReplyTargetsSelectedCommentAndUsesOneShotBody() = runTest {
        val fixture = CommentReplyApiFixture { """{"id":"reply-id"}""" }
        fixture.api.reply(facebook, "123", "page-token", "Edited + & reply")
        val request = fixture.requests.single()
        assertEquals("/v26.0/456_7/comments", request.url.encodedPath)
        assertEquals("Bearer page-token", request.header("Authorization"))
        assertNull(request.url.query)
        assertTrue(checkNotNull(request.body).isOneShot())
        val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        assertEquals("message=Edited + & reply", java.net.URLDecoder.decode(body, "UTF-8"))
    }

    @Test fun linkedinUsesRootPostObjectAndCanonicalParentWithDifferentActivityId() = runTest {
        val parent = "urn:li:comment:(urn:li:activity:99,7)"
        val fixture = CommentReplyApiFixture { request ->
            if (request.method == "GET") {
                assertEquals("/rest/socialActions/urn%3Ali%3Ashare%3A42/comments/7", request.url.encodedPath)
                """{"id":"7","object":"urn:li:activity:99","commentUrn":"$parent"}"""
            } else """{"id":"new-reply"}"""
        }
        fixture.api.reply(linkedin, "urn:li:person:owner", "member-token", "Latest edit")
        val request = fixture.requests.last()
        assertEquals("202610", request.header("LinkedIn-Version"))
        assertEquals("2.0.0", request.header("X-Restli-Protocol-Version"))
        assertEquals("Bearer member-token", request.header("Authorization"))
        assertEquals(parent, request.url.pathSegments[2])
        assertEquals(
            "/rest/socialActions/urn%3Ali%3Acomment%3A%28urn%3Ali%3Aactivity%3A99%2C7%29/comments",
            request.url.encodedPath,
        )
        assertFalse(request.url.encodedPath.contains("%253A"))
        val body = Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).jsonObject
        assertEquals(parent, body.getValue("parentComment").jsonPrimitive.content)
        assertEquals("urn:li:person:owner", body.getValue("actor").jsonPrimitive.content)
        assertEquals("urn:li:share:42", body.getValue("object").jsonPrimitive.content)
        assertEquals("Latest edit", body.getValue("message").jsonObject.getValue("text").jsonPrimitive.content)
        assertTrue(fixture.requests.all { it.url.queryParameter("access_token") == null })
    }

    @Test fun ugcPostRootIsPreservedInBodyAndEncodedOnceInGetPath() = runTest {
        val comment = linkedin.copy(remotePostId = "urn:li:ugcPost:43")
        val fixture = CommentReplyApiFixture { request ->
            if (request.method == "GET") {
                assertEquals("/rest/socialActions/urn%3Ali%3AugcPost%3A43/comments/7", request.url.encodedPath)
                """{"id":"7","object":"urn:li:activity:99","commentUrn":"urn:li:comment:(urn:li:activity:99,7)"}"""
            } else """{"id":"reply"}"""
        }
        fixture.api.reply(comment, "urn:li:person:owner", "fake", "Reply")
        val request = fixture.requests.last()
        val body = Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).jsonObject
        assertEquals(comment.remotePostId, body.getValue("object").jsonPrimitive.content)
        assertEquals("urn:li:comment:(urn:li:activity:99,7)", body.getValue("parentComment").jsonPrimitive.content)
    }

    @Test fun activityOrAlreadyEncodedRootIsRejectedBeforeAnyRequest() = runTest {
        val fixture = CommentReplyApiFixture { error("Không gửi nếu chưa biết root post URN thô") }
        for (root in listOf("urn:li:activity:99", "urn%3Ali%3Ashare%3A42")) {
            assertTrue(runCatching {
                fixture.api.reply(linkedin.copy(remotePostId = root), "urn:li:person:owner", "fake", "Reply")
            }.isFailure)
        }
        assertTrue(fixture.requests.isEmpty())
    }

    @Test fun inconsistentCompoundParentIsRejectedWithoutPosting() = runTest {
        val fixture = CommentReplyApiFixture {
            """{"id":"7","object":"urn:li:activity:99","commentUrn":"urn:li:comment:(urn:li:activity:100,7)"}"""
        }
        assertTrue(runCatching { fixture.api.reply(linkedin, "urn:li:person:owner", "fake", "Reply") }.isFailure)
        assertEquals(listOf("GET"), fixture.requests.map { it.method })
    }

    @Test fun malformedOrDifferentParentPreventsLinkedInPost() = runTest {
        val fixture = CommentReplyApiFixture {
            """{"id":"8","object":"urn:li:activity:99","commentUrn":"urn:li:comment:(urn:li:activity:99,8)"}"""
        }
        assertTrue(runCatching { fixture.api.reply(linkedin, "urn:li:person:owner", "fake", "Text") }.isFailure)
        assertEquals(listOf("GET"), fixture.requests.map { it.method })
    }

    @Test fun organizationActorCannotReachTheCommentApiInMemberOnlyScope() = runTest {
        val fixture = CommentReplyApiFixture { error("Chưa có luồng kết nối Organization") }
        val error = runCatching {
            fixture.api.reply(linkedin, "urn:li:organization:12", "fake", "Draft")
        }.exceptionOrNull()
        assertEquals(ReplyFailure.HANDED_OFF, (error as CommentReplyException).failure)
        assertTrue(fixture.requests.isEmpty())
    }

    @Test fun missingPostTextAndApiErrorsAreFailuresWithoutLeakingBody() = runTest {
        val missing = CommentReplyApiFixture { "{}" }
        assertEquals(ReplyFailure.POST_UNAVAILABLE,
            (runCatching { missing.api.postText(facebook, "fake") }.exceptionOrNull() as CommentReplyException).failure)
        val denied = CommentReplyApiFixture { """{"error":{"code":200,"message":"private data"}}""" }
        val error = runCatching { denied.api.reply(facebook, "123", "fake", "Text") }.exceptionOrNull()!!
        assertEquals(ReplyFailure.PERMISSION, (error as CommentReplyException).failure)
        assertFalse(error.toString().contains("private data"))
    }

    @Test fun httpErrorsAreReportedWithoutAutomaticPostRetries() = runTest {
        for ((status, expected) in listOf(
            401 to ReplyFailure.ACCOUNT, 403 to ReplyFailure.PERMISSION,
            429 to ReplyFailure.SEND, 503 to ReplyFailure.SEND,
        )) {
            val fixture = CommentReplyApiFixture(status) { "{}" }
            val error = runCatching { fixture.api.reply(facebook, "123", "fake", "Reply") }.exceptionOrNull()
            assertEquals(expected, (error as CommentReplyException).failure)
            assertEquals(1, fixture.requests.size)
        }
    }

    @Test fun facebook190With492IsPermissionLossForPostReadAndReply() = runTest {
        for (status in listOf(200, 400, 401, 403)) {
            val fixture = CommentReplyApiFixture(status) {
                """{"error":{"code":190,"error_subcode":492,"message":"private payload"}}"""
            }
            for (operation in listOf<suspend () -> Unit>(
                { fixture.api.postText(facebook, "fake") },
                { fixture.api.reply(facebook, "123", "fake", "Edited reply") },
            )) {
                val error = runCatching { operation() }.exceptionOrNull() as CommentReplyException
                assertEquals(ReplyFailure.PERMISSION, error.failure)
                assertEquals("PERMISSION", error.message)
                assertNull(error.cause)
                assertFalse(error.toString().contains("private payload"))
            }
            assertEquals(listOf("GET", "POST"), fixture.requests.map { it.method })
        }
    }

    @Test fun otherFacebookSessionErrorsStillRequireAccountReconnect() = runTest {
        for (payload in listOf(
            """{"error":{"code":190}}""",
            """{"error":{"code":190,"error_subcode":463}}""",
            """{"error":{"code":102}}""",
        )) {
            val fixture = CommentReplyApiFixture(400) { payload }
            val error = runCatching { fixture.api.reply(facebook, "123", "fake", "Reply") }.exceptionOrNull() as CommentReplyException
            assertEquals(ReplyFailure.ACCOUNT, error.failure)
            assertEquals(1, fixture.requests.size)
        }
    }

    @Test fun graphCodesDoNotReclassifyLinkedInPostOrParentReadFailures() = runTest {
        for (code in listOf(102, 190, 10, 200, 299)) {
            val fixture = CommentReplyApiFixture(400) {
                """{"error":{"code":$code,"error_subcode":492}}"""
            }
            val postError = runCatching { fixture.api.postText(linkedin, "fake") }.exceptionOrNull() as CommentReplyException
            assertEquals(ReplyFailure.POST_UNAVAILABLE, postError.failure)
            val replyError = runCatching {
                fixture.api.reply(linkedin, "urn:li:person:owner", "fake", "Reply")
            }.exceptionOrNull() as CommentReplyException
            assertEquals(ReplyFailure.SEND, replyError.failure)
            assertEquals(listOf("GET", "GET"), fixture.requests.map { it.method })
        }
    }

    @Test fun linkedInHttpStatusStillControlsAccountAndPermissionFailures() = runTest {
        for ((status, expected) in listOf(401 to ReplyFailure.ACCOUNT, 403 to ReplyFailure.PERMISSION)) {
            val fixture = CommentReplyApiFixture(status) { """{"error":{"code":190,"error_subcode":492}}""" }
            val error = runCatching { fixture.api.postText(linkedin, "fake") }.exceptionOrNull() as CommentReplyException
            assertEquals(expected, error.failure)
            assertEquals(1, fixture.requests.size)
        }
    }

}

internal class CommentReplyApiFixture(status: Int = 200, body: (Request) -> String) {
    val requests = mutableListOf<Request>()
    val api = SocialCommentReplyApi(PublishHttp(OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests += request
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("test")
            .body(body(request).toResponseBody("application/json".toMediaType())).build()
    }.build()))
}
