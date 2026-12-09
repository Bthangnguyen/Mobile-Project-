package com.lttbdd.socialagent.data.social

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.data.model.OAuthToken
import com.lttbdd.socialagent.data.repository.ChannelRepositoryImpl.Companion.FACEBOOK_GRAPH_API_VERSION
import java.io.IOException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class SocialPostMetricsApiTest {
    private val fb = ChannelType.FACEBOOK
    private val li = ChannelType.LINKEDIN
    private val post = "urn:li:share:42"
    private fun token(scopes: String = "pages_read_engagement") = OAuthToken("fake-token", null, scopes, isFacebookProfile = false)

    private fun api(handler: (Request) -> Pair<Int, String>) = SocialPostMetricsApi(PublishHttp(
        OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals("GET", chain.request().method)
            assertEquals("Bearer fake-token", chain.request().header("Authorization"))
            assertNull(chain.request().url.queryParameter("access_token"))
            val (code, body) = handler(chain.request())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("fake")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build(), { 1234L },
    ))

    private suspend fun fails(reason: MetricsFailure, block: suspend () -> Unit) {
        try { block(); fail("Expected metrics failure") } catch (e: MetricsException) { assertEquals(reason, e.failure) }
    }

    @Test fun facebookReadsRealSummaryFieldsAndExplicitZero() = runTest {
        val value = api { request ->
            assertEquals("/$FACEBOOK_GRAPH_API_VERSION/7_42", request.url.encodedPath)
            assertTrue(request.url.queryParameter("fields")!!.contains("reactions.limit(0)"))
            200 to """{"id":"7_42","from":{"id":"7"},"reactions":{"summary":{"total_count":0}},"comments":{"summary":{"total_count":0}},"shares":{"count":0}}"""
        }.read(fb, "7_42", "7", token())
        assertEquals(0L, value.interactions)
        assertEquals(0L, value.comments)
        assertEquals(0L, value.shares)
        assertNull(value.impressions)
        assertEquals(InteractionKind.REACTIONS, value.interactionKind)
        assertEquals(1234, value.capturedAtMillis)
    }

    @Test fun missingShareDoesNotBecomeZero() = runTest {
        val value = api { 200 to """{"id":"7_42","from":{"id":"7"},"reactions":{"summary":{"total_count":4}}}""" }
            .read(fb, "7_42", "7", token())
        assertEquals(4L, value.interactions)
        assertNull(value.comments)
        assertNull(value.shares)
        assertNull(value.toCompatibleSnapshot())
    }

    @Test fun wrongPostOrOwnerCannotReturnMetrics() = runTest {
        for (body in listOf("""{"id":"7_99","from":{"id":"7"}}""", """{"id":"7_42","from":{"id":"8"}}""")) {
            fails(MetricsFailure.ACCOUNT) { api { 200 to body }.read(fb, "7_42", "7", token()) }
        }
    }

    @Test fun invalidCountsAreRejected() = runTest {
        for (raw in listOf("-1", "1.5", "\"2\"", "true", "9223372036854775808")) {
            fails(MetricsFailure.INVALID_RESPONSE) {
                api { 200 to """{"id":"7_42","from":{"id":"7"},"shares":{"count":$raw}}""" }.read(fb, "7_42", "7", token())
            }
        }
    }

    @Test fun permissionAndExpiredTokenBlockNetwork() = runTest {
        val sut = api { error("Network must not be called") }
        fails(MetricsFailure.PERMISSION) { sut.read(fb, "7_42", "7", token("pages_manage_posts")) }
        fails(MetricsFailure.AUTH) { sut.read(fb, "7_42", "7", token().copy(expiresAt = 0)) }
        fails(MetricsFailure.PERMISSION) { sut.read(li, post, "member", token("w_member_social")) }
    }

    @Test fun httpErrorsRemainDistinct() = runTest {
        for ((code, reason) in listOf(401 to MetricsFailure.AUTH, 403 to MetricsFailure.PERMISSION,
            404 to MetricsFailure.NOT_FOUND, 429 to MetricsFailure.RATE_LIMIT, 503 to MetricsFailure.NETWORK)) {
            fails(reason) { api { code to "{}" }.read(fb, "7_42", "7", token()) }
        }
        fails(MetricsFailure.AUTH) { api { 200 to """{"error":{"code":190}}""" }.read(fb, "7_42", "7", token()) }
        fails(MetricsFailure.INVALID_RESPONSE) { api { 200 to "not json" }.read(fb, "7_42", "7", token()) }
        fails(MetricsFailure.NETWORK) { api { throw IOException("fake") }.read(fb, "7_42", "7", token()) }
    }

    @Test fun memberAnalyticsRequestsOnePostLifetimeAndProperlyEncodedUrn() = runTest {
        val seen = mutableListOf<String>()
        val value = api { request ->
            assertEquals("/rest/memberCreatorPostAnalytics", request.url.encodedPath)
            assertEquals("202610", request.header("LinkedIn-Version"))
            assertEquals("TOTAL", request.url.queryParameter("aggregation"))
            assertEquals("(share:$post)", request.url.queryParameter("entity"))
            assertFalse(request.url.toString().contains("%253A"))
            val metric = request.url.queryParameter("queryType")!!
            seen += metric
            200 to """{"elements":[{"targetEntity":{"share":"$post"},"metricType":"$metric","count":10}]}"""
        }.read(li, post, "member", token("r_member_postAnalytics"))
        assertEquals(listOf("REACTION", "COMMENT", "RESHARE", "IMPRESSION"), seen)
        assertEquals(10L, value.interactions)
        assertEquals(10L, value.impressions)
        assertEquals("300.00", value.engagementPercent.toString())
    }

    @Test fun emptyMemberResultIsUnknownAndWrongScopeIsRejected() = runTest {
        assertNull(SocialPostMetricsApi.memberCount(Json.parseToJsonElement("""{"elements":[]}""") as kotlinx.serialization.json.JsonObject, post, "REACTION"))
        for (element in listOf(
            """{"targetEntity":{"share":"urn:li:share:99"},"metricType":"REACTION","count":1}""",
            """{"targetEntity":{"share":"$post"},"metricType":"COMMENT","count":1}""",
            """{"targetEntity":{"share":"$post"},"metricType":"REACTION","count":1,"dateRange":{}}""",
        )) {
            fails(MetricsFailure.INVALID_RESPONSE) {
                api { 200 to """{"elements":[$element]}""" }.read(li, post, "member", token("r_member_postAnalytics"))
            }
        }
    }

    @Test fun organizationCountsKeepTheirOwnScopeAndLabel() = runTest {
        val value = api { request ->
            assertEquals("List($post)", request.url.queryParameter("shares"))
            200 to """{"elements":[{"organizationalEntity":"urn:li:organization:7","share":"$post","totalShareStatistics":{"likeCount":1,"commentCount":2,"shareCount":3,"impressionCount":100}}]}"""
        }.read(li, post, "urn:li:organization:7", token("rw_organization_admin"))
        assertEquals(MetricsScope.ORGANIC_ROLLING_YEAR, value.scope)
        assertEquals(InteractionKind.LIKES, value.interactionKind)
        assertNull(value.toCompatibleSnapshot())
    }

    private fun organizationBody(postId: String = post, owner: String = "urn:li:organization:7", values: String = "\"likeCount\":1,\"commentCount\":2,\"shareCount\":3,\"impressionCount\":100"): String {
        val field = if (postId.startsWith("urn:li:ugcPost:")) "ugcPost" else "share"
        return """{"elements":[{"organizationalEntity":"$owner","$field":"$postId","totalShareStatistics":{$values}}]}"""
    }

    @Test fun emptyFilteredOrganizationResultMeansZeroForShareAndUgcPost() = runTest {
        for (postId in listOf(post, "urn:li:ugcPost:42")) {
            val value = api { request ->
                assertEquals("/rest/organizationalEntityShareStatistics", request.url.encodedPath)
                assertEquals("organizationalEntity", request.url.queryParameter("q"))
                assertEquals("urn:li:organization:7", request.url.queryParameter("organizationalEntity"))
                val field = if (postId == post) "shares" else "ugcPosts"
                assertEquals("List($postId)", request.url.queryParameter(field))
                assertNull(request.url.queryParameter("timeIntervals"))
                200 to """{"elements":[]}"""
            }.read(li, postId, "urn:li:organization:7", token("rw_organization_admin"))
            assertEquals(listOf(0L, 0L, 0L, 0L), listOf(value.interactions, value.comments, value.shares, value.impressions))
            assertEquals(postId, value.remotePostId)
            assertEquals(1234L, value.capturedAtMillis)
            assertEquals(MetricsScope.ORGANIC_ROLLING_YEAR, value.scope)
            assertEquals(InteractionKind.LIKES, value.interactionKind)
            assertNull(value.engagementPercent)
            assertNull(value.toCompatibleSnapshot())
        }
    }

    @Test fun malformedOrganizationListsAndWrongIdentityNeverBecomeZero() = runTest {
        val valid = organizationBody()
        val element = (Json.parseToJsonElement(valid) as kotlinx.serialization.json.JsonObject)["elements"] as kotlinx.serialization.json.JsonArray
        for (body in listOf("{}", """{"elements":null}""", """{"elements":{}}""", """{"elements":[null]}""",
            """{"elements":[${element[0]},${element[0]}]}""",
            organizationBody(owner = "urn:li:organization:8"), organizationBody(postId = "urn:li:share:99"),
            organizationBody(postId = "urn:li:ugcPost:42"))) {
            fails(MetricsFailure.INVALID_RESPONSE) {
                api { 200 to body }.read(li, post, "urn:li:organization:7", token("rw_organization_admin"))
            }
        }
    }

    @Test fun organizationSignedLikesArePreservedWithoutPublishingLegacySnapshotOrRate() = runTest {
        for (likes in listOf(-1L, Long.MIN_VALUE)) {
            val value = api { 200 to organizationBody(values = "\"likeCount\":$likes,\"commentCount\":2,\"shareCount\":3,\"impressionCount\":100") }
                .read(li, post, "urn:li:organization:7", token("rw_organization_admin"))
            assertEquals(likes, value.interactions)
            assertEquals(2L, value.comments)
            assertEquals(100L, value.impressions)
            assertTrue(value.hasOrganicLikeAdjustment)
            assertNull(value.engagementPercent)
            assertNull(value.toCompatibleSnapshot())
        }
    }

    @Test fun organizationOnlyLikesMayBeSignedAndStillRequireAnInteger() = runTest {
        for (values in listOf("\"commentCount\":-1", "\"shareCount\":-1", "\"impressionCount\":-1",
            "\"likeCount\":1.5", "\"likeCount\":\"-1\"", "\"likeCount\":true", "\"likeCount\":-9223372036854775809")) {
            fails(MetricsFailure.INVALID_RESPONSE) {
                api { 200 to organizationBody(values = values) }.read(li, post, "urn:li:organization:7", token("rw_organization_admin"))
            }
        }
    }

    @Test fun missingOrganizationLikesStayUnknownRatherThanZero() = runTest {
        val value = api { 200 to organizationBody(values = "\"commentCount\":2") }
            .read(li, post, "urn:li:organization:7", token("rw_organization_admin"))
        assertNull(value.interactions)
        assertEquals(2L, value.comments)
        assertNull(value.engagementPercent)
        assertFalse(value.hasOrganicLikeAdjustment)
    }

    @Test fun facebookPostCountersDoNotRequireAnalyzeTaskAndStillHonorServerPermissionErrors() = runTest {
        val pageToken = token().copy(pageTasks = listOf("CREATE_CONTENT"))
        val value = api { request ->
            assertFalse(request.url.encodedPath.contains("insights"))
            200 to """{"id":"7_42","from":{"id":"7"},"reactions":{"summary":{"total_count":5}}}"""
        }.read(fb, "7_42", "7", pageToken)
        assertEquals(5L, value.interactions)
        fails(MetricsFailure.PERMISSION) { api { 403 to """{"error":{"code":200}}""" }.read(fb, "7_42", "7", pageToken) }
    }

    @Test fun meta341IsRateLimitEvenWhenTransportReturnsSuccess() = runTest {
        for (status in listOf(200, 400)) fails(MetricsFailure.RATE_LIMIT) {
            api { status to """{"error":{"code":341}}""" }.read(fb, "7_42", "7", token())
        }
    }

    @Test fun meta1And2AreTemporaryNetworkErrorsEvenWhenTransportReturnsSuccess() = runTest {
        for (code in listOf(1, 2)) for (status in listOf(200, 400)) fails(MetricsFailure.NETWORK) {
            api { status to """{"error":{"code":$code}}""" }.read(fb, "7_42", "7", token())
        }
    }

    @Test fun meta3AndPermissionRangeArePermissionErrorsEvenWhenTransportReturnsSuccess() = runTest {
        for (code in listOf(3, 200, 299)) for (status in listOf(200, 400)) fails(MetricsFailure.PERMISSION) {
            api { status to """{"error":{"code":$code}}""" }.read(fb, "7_42", "7", token())
        }
    }


    @Test fun meta368IsAPolicyBlockRatherThanInvalidDataOrThrottling() = runTest {
        for (status in listOf(200, 400, 403, 429)) fails(MetricsFailure.TEMPORARILY_BLOCKED) {
            api { status to """{"error":{"code":368}}""" }.read(fb, "7_42", "7", token())
        }
    }

    @Test fun metaPolicyCodeIsNotAppliedToLinkedInErrors() = runTest {
        fails(MetricsFailure.INVALID_RESPONSE) {
            api { 400 to """{"error":{"code":368}}""" }.read(li, post, "member", token("r_member_postAnalytics"))
        }
    }

}
