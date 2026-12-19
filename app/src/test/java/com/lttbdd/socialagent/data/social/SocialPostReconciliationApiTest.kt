package com.lttbdd.socialagent.data.social

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Draft
import com.lttbdd.socialagent.core.model.ReconcileResult
import com.lttbdd.socialagent.data.model.OAuthToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.time.Instant

/** HTTP được giả lập ở ranh giới transport; không gọi Graph/LinkedIn thật. */
class SocialPostReconciliationApiTest {
    private val now = 1_700_000_600_000L
    private val key = "v1:nonce:account-fingerprint"
    private val facebook = "https://graph.facebook.com/v26.0/".toHttpUrl()
    private val linkedin = "https://api.linkedin.com/rest/posts".toHttpUrl()
    private fun draft(channel: ChannelType = ChannelType.FACEBOOK) =
        Draft("draft", "topic", channel, "Nội dung đã duyệt", approved = true)

    private inner class Fixture(val channel: ChannelType = ChannelType.FACEBOOK, pages: Int = 20) {
        val requests = mutableListOf<Request>()
        val responses = ArrayDeque<ReconciliationResponse>()
        var account: String? = if (channel == ChannelType.FACEBOOK) "1234" else "member"
        var token = OAuthToken(
            "fake-token", now + 60_000,
            if (channel == ChannelType.FACEBOOK) "pages_read_engagement,pages_read_user_content" else "r_member_social",
            pageTasks = listOf("MODERATE"), isFacebookProfile = false,
        )
        var onRead: suspend () -> Unit = {}
        val api = SocialPostReconciliationApi(
            read = { request -> requests += request; onRead(); responses.removeFirst() },
            resolve = { type, actualKey ->
                assertEquals(channel, type)
                assertEquals(key, actualKey)
                account?.let { it to token }
            },
            clock = { now }, maxPages = pages,
        )
        fun respond(body: JsonObject, status: Int = 200) { responses += ReconciliationResponse(status, body) }
        suspend fun find(value: Draft = draft(channel), image: String? = null): ReconcileResult = api.find(
            channel, value, key, now - 60_000,
            if (channel == ChannelType.FACEBOOK) facebook else linkedin,
            linkedInVersion = "202610", imageUrn = image,
        )
    }

    private fun fbPost(id: String = "1234_42", author: String = "1234", published: Boolean = true) = buildJsonObject {
        put("id", id); put("message", draft().text)
        put("created_time", Instant.ofEpochMilli(now - 1_000).toString())
        put("is_published", published); putJsonObject("from") { put("id", author) }
    }
    private fun fb(vararg rows: JsonObject, next: String? = null) = buildJsonObject {
        put("data", buildJsonArray { rows.forEach { add(it) } })
        if (next != null) putJsonObject("paging") { put("next", next) }
    }
    private fun liPost(
        id: String = "urn:li:share:42",
        image: String? = null,
        commentary: String = draft().text,
    ) = buildJsonObject {
        put("id", id); put("commentary", commentary); put("createdAt", now - 1_000)
        put("author", "urn:li:person:member"); put("lifecycleState", "PUBLISHED")
        if (image != null) putJsonObject("content") { putJsonObject("media") { put("id", image) } }
    }
    private fun li(vararg rows: JsonObject, next: String? = null, start: Int = 0) = buildJsonObject {
        put("elements", buildJsonArray { rows.forEach { add(it) } })
        putJsonObject("paging") {
            put("start", start); put("count", 25)
            put("links", buildJsonArray {
                if (next != null) add(buildJsonObject { put("rel", "next"); put("href", next) })
            })
        }
    }
    private fun unavailable(reason: String, result: ReconcileResult) =
        assertEquals(ReconcileResult.Unavailable(reason), result)

    @Test fun facebookFindsPublishedPostAndOnlyUsesGetWithHeaderToken() = runTest {
        val f = Fixture(); f.respond(fb(fbPost()))
        assertEquals(ReconcileResult.Found("1234_42", "https://www.facebook.com/1234_42"), f.find())
        val request = f.requests.single()
        assertEquals("GET", request.method)
        assertEquals("/v26.0/1234/feed", request.url.encodedPath)
        assertEquals("Bearer fake-token", request.header("Authorization"))
        assertNull(request.url.queryParameter("access_token"))
        assertEquals(((now - 60_000) / 1000).toString(), request.url.queryParameter("since"))
        assertTrue(request.url.queryParameter("fields")!!.contains("is_published"))
    }

    @Test fun emptyFinalFacebookPageIsNotFound() = runTest {
        val f = Fixture(); f.respond(fb())
        assertEquals(ReconcileResult.NotFound, f.find())
    }

    @Test fun emptyPageWithNextMustContinueAndStripTokenFromNextUrl() = runTest {
        val f = Fixture()
        f.respond(fb(next = "https://graph.facebook.com/v26.0/1234/feed?after=cursor&access_token=do-not-forward"))
        f.respond(fb(fbPost()))
        assertTrue(f.find() is ReconcileResult.Found)
        assertEquals(2, f.requests.size)
        assertEquals("cursor", f.requests.last().url.queryParameter("after"))
        assertNull(f.requests.last().url.queryParameter("access_token"))
        assertEquals("Bearer fake-token", f.requests.last().header("Authorization"))
    }

    @Test fun duplicateCandidatesAcrossPagesAreAmbiguous() = runTest {
        val f = Fixture()
        f.respond(fb(fbPost(), next = "https://graph.facebook.com/v26.0/1234/feed?after=cursor"))
        f.respond(fb(fbPost(id = "1234_43")))
        unavailable("ambiguous", f.find())
    }

    @Test fun visitorsCannotBeFoundAndMatchingUnpublishedPostStaysManual() = runTest {
        val f = Fixture(); f.respond(fb(fbPost(author = "other")))
        assertEquals(ReconcileResult.NotFound, f.find())
        val g = Fixture(); g.respond(fb(fbPost(published = false)))
        unavailable("pending_publication", g.find())
    }

    @Test fun missingPublishedFlagCannotBecomeNotFound() = runTest {
        val f = Fixture(); f.respond(fb(JsonObject(fbPost().filterKeys { it != "is_published" })))
        unavailable("invalid_response", f.find())
    }

    @Test fun pageLimitDoesNotReturnNotFoundOrPartialFound() = runTest {
        val f = Fixture(pages = 1)
        f.respond(fb(fbPost(), next = "https://graph.facebook.com/v26.0/1234/feed?after=cursor"))
        unavailable("incomplete_feed", f.find())
    }

    @Test fun paginationCycleStopsInsteadOfClaimingNoPost() = runTest {
        val f = Fixture(); val next = "https://graph.facebook.com/v26.0/1234/feed?after=cursor"
        f.respond(fb(next = next)); f.respond(fb(next = next))
        unavailable("incomplete_feed", f.find())
        assertEquals(2, f.requests.size)
    }

    @Test fun nextPageCannotSendTokenToAnotherHostOrAccountOrHttp() = runTest {
        for (next in listOf(
            "https://attacker.example/v26.0/1234/feed?after=x",
            "https://graph.facebook.com/v26.0/other/feed?after=x",
            "http://graph.facebook.com/v26.0/1234/feed?after=x",
        )) {
            val f = Fixture(); f.respond(fb(next = next))
            unavailable("incomplete_feed", f.find())
            assertEquals(1, f.requests.size)
        }
    }

    @Test fun graphErrorsHaveStableReasonsEvenWithHttp200() = runTest {
        for ((code, reason) in listOf(190 to "token_expired", 3 to "permission_denied", 341 to "rate_limited", 368 to "temporarily_blocked", 1 to "server_error", 2 to "server_error")) {
            val f = Fixture()
            f.respond(buildJsonObject { putJsonObject("error") { put("code", code); put("message", "do-not-log") } })
            unavailable(reason, f.find())
        }
    }

    @Test fun pageRoleRevokedHasPermissionReason() = runTest {
        val f = Fixture()
        f.respond(buildJsonObject { putJsonObject("error") { put("code", 190); put("error_subcode", 492) } }, 400)
        unavailable("permission_denied", f.find())
    }

    @Test fun http429TakesPrecedenceOverGraphPermissionCodes() = runTest {
        for (code in listOf(3, 10, 200, 299)) {
            val f = Fixture()
            f.respond(buildJsonObject { putJsonObject("error") { put("code", code) } }, 429)

            unavailable("rate_limited", f.find())
            assertEquals(1, f.requests.size)
            assertEquals("GET", f.requests.single().method)
        }
    }

    @Test fun graphRateLimitCodesTakePrecedenceOverHttp403() = runTest {
        for (code in listOf(4, 17, 32, 341, 613, 80001)) {
            val f = Fixture()
            f.respond(buildJsonObject { putJsonObject("error") { put("code", code) } }, 403)

            unavailable("rate_limited", f.find())
        }
    }

    @Test fun permissionAndTokenErrorsKeepTheirClassificationOutsideRateLimit() = runTest {
        for (status in listOf(200, 403)) {
            for (code in listOf(3, 10, 200, 299)) {
                val f = Fixture()
                f.respond(buildJsonObject { putJsonObject("error") { put("code", code) } }, status)
                unavailable("permission_denied", f.find())
            }
        }
        val f = Fixture()
        f.respond(buildJsonObject { putJsonObject("error") { put("code", 341) } }, 401)
        unavailable("token_expired", f.find())
        val g = Fixture()
        g.respond(buildJsonObject { putJsonObject("error") { put("code", 190) } }, 429)
        unavailable("token_expired", g.find())
    }

    @Test fun missingReadPermissionExpiredTokenAndEmptyKnownTasksDoNotCallApi() = runTest {
        for (kind in 0..2) {
            val f = Fixture()
            f.token = when (kind) {
                0 -> f.token.copy(scope = "pages_manage_posts")
                1 -> f.token.copy(expiresAt = now)
                else -> f.token.copy(pageTasks = emptyList())
            }
            unavailable(if (kind == 1) "token_expired" else "permission_denied", f.find())
            assertTrue(f.requests.isEmpty())
        }
    }

    @Test fun disconnectOrPermissionLossAfterGetBlocksDecision() = runTest {
        for (disconnect in listOf(true, false)) {
            val f = Fixture(); f.respond(fb())
            f.onRead = { if (disconnect) f.account = null else f.token = f.token.copy(scope = "") }
            unavailable(if (disconnect) "account_unavailable" else "permission_denied", f.find())
        }
    }

    @Test fun switchingAccountAfterGetCannotProduceNotFound() = runTest {
        val f = Fixture(); f.respond(fb()); f.onRead = { f.account = "5678" }
        unavailable("account_changed", f.find())
    }

    @Test fun networkFailureAndHttpFailuresKeepManualState() = runTest {
        val f = Fixture(); f.onRead = { throw IOException("fake network") }
        unavailable("network_error", f.find())
        for ((status, reason) in listOf(401 to "token_expired", 403 to "permission_denied", 429 to "rate_limited", 503 to "server_error")) {
            val g = Fixture(); g.respond(fb(), status); unavailable(reason, g.find())
        }
    }

    @Test fun readTimeoutIsUnavailableAndExternalCancellationPropagates() = runTest {
        val f = Fixture(); f.onRead = { awaitCancellation() }
        unavailable("timeout", f.find())
        val cancellation = CancellationException("test cancellation")
        val g = Fixture(); g.onRead = { throw cancellation }
        val propagated = runCatching { g.find() }.exceptionOrNull()
        assertTrue(propagated is CancellationException)
        assertEquals(cancellation.message, propagated?.message)
    }

    @Test fun linkedinUsesAuthorFinderAndMatchesPublishedPost() = runTest {
        val f = Fixture(ChannelType.LINKEDIN); f.respond(li(liPost()))
        assertEquals(ReconcileResult.Found("urn:li:share:42", "https://www.linkedin.com/feed/update/urn:li:share:42/"), f.find())
        val request = f.requests.single()
        assertEquals("GET", request.method)
        assertEquals("author", request.url.queryParameter("q"))
        assertEquals("urn:li:person:member", request.url.queryParameter("author"))
        assertEquals("CREATED", request.url.queryParameter("sortBy"))
        assertEquals("FINDER", request.header("X-RestLi-Method"))
        assertEquals("202610", request.header("LinkedIn-Version"))
    }

    @Test fun linkedinTraversesEmptyPageAndRejectsChangedAuthorInNextLink() = runTest {
        val next = linkedin.newBuilder().addQueryParameter("q", "author")
            .addQueryParameter("author", "urn:li:person:member").addQueryParameter("sortBy", "CREATED")
            .addQueryParameter("start", "25").build()
        val f = Fixture(ChannelType.LINKEDIN); f.respond(li(next = next.toString())); f.respond(li(liPost(), start = 25))
        assertTrue(f.find() is ReconcileResult.Found)
        assertEquals("25", f.requests.last().url.queryParameter("start"))
        val g = Fixture(ChannelType.LINKEDIN)
        g.respond(li(next = next.newBuilder().setQueryParameter("author", "urn:li:person:other").build().toString()))
        unavailable("incomplete_feed", g.find()); assertEquals(1, g.requests.size)
    }

    @Test fun linkedinWriteScopeDoesNotGrantReadAccess() = runTest {
        val f = Fixture(ChannelType.LINKEDIN); f.token = f.token.copy(scope = "openid profile w_member_social")
        unavailable("permission_denied", f.find()); assertTrue(f.requests.isEmpty())
    }

    @Test fun linkedinFeedScopesNeverSubstituteForPostsReadPermission() = runTest {
        for (scopes in listOf(
            "r_member_social_feed",
            "openid profile w_member_social r_member_social_feed w_member_social_feed",
            "r_member_postAnalytics",
        )) {
            val f = Fixture(ChannelType.LINKEDIN)
            f.token = f.token.copy(scope = scopes)
            unavailable("permission_denied", f.find())
            assertTrue(f.requests.isEmpty())
        }
    }

    @Test fun linkedinFindsHashtagsReturnedAsLittleTextTemplates() = runTest {
        val f = Fixture(ChannelType.LINKEDIN)
        f.respond(li(liPost(commentary = """Học Kotlin {hashtag|\#|Android} {hashtag|\#|Tiếng\_Việt}""")))

        assertTrue(f.find(draft(ChannelType.LINKEDIN).copy(text = "Học Kotlin #Android #Tiếng_Việt")) is ReconcileResult.Found)
    }

    @Test fun linkedinFindsLiteralHashWithoutTurningItIntoAHashtag() = runTest {
        val f = Fixture(ChannelType.LINKEDIN)
        f.respond(li(liPost(commentary = """C\# \#1 url\#anchor & \#""")))

        assertTrue(f.find(draft(ChannelType.LINKEDIN).copy(text = "C# #1 url#anchor & #")) is ReconcileResult.Found)
    }

    @Test fun linkedinFindsAllEscapedLittleTextReservedCharacters() = runTest {
        val f = Fixture(ChannelType.LINKEDIN)
        f.respond(li(liPost(commentary = """\|\{\}\@\[\]\(\)\<\>\#\\\*\_\~""")))

        assertTrue(f.find(draft(ChannelType.LINKEDIN).copy(text = """|{}@[]()<>#\*_~""")) is ReconcileResult.Found)
    }

    @Test fun linkedinLiteralTemplateCannotMatchARealHashtag() = runTest {
        val f = Fixture(ChannelType.LINKEDIN)
        f.respond(li(liPost(commentary = """{hashtag|\#|Android}""")))

        assertEquals(
            ReconcileResult.NotFound,
            f.find(draft(ChannelType.LINKEDIN).copy(text = """{hashtag|\#|Android}""")),
        )
    }

    @Test fun linkedinFormattedCommentaryStillRequiresThePersistedImage() = runTest {
        val value = draft(ChannelType.LINKEDIN).copy(text = "Ảnh #Android", imageUri = "content://image")
        val commentary = """Ảnh {hashtag|\#|Android}"""
        val f = Fixture(ChannelType.LINKEDIN)
        f.respond(li(liPost(image = "urn:li:image:known", commentary = commentary)))
        assertTrue(f.find(value, "urn:li:image:known") is ReconcileResult.Found)
        val g = Fixture(ChannelType.LINKEDIN)
        g.respond(li(liPost(image = "urn:li:image:other", commentary = commentary)))
        assertEquals(ReconcileResult.NotFound, g.find(value, "urn:li:image:known"))
    }

    @Test fun linkedinFormattedPendingPostStaysManualInsteadOfNotFound() = runTest {
        val f = Fixture(ChannelType.LINKEDIN)
        val item = liPost(commentary = """Học {hashtag|\#|Android}""")
        f.respond(li(JsonObject(item + ("lifecycleState" to kotlinx.serialization.json.JsonPrimitive("PUBLISH_REQUESTED")))))

        unavailable("pending_publication", f.find(draft(ChannelType.LINKEDIN).copy(text = "Học #Android")))
    }

    @Test fun linkedinImageMustMatchPersistedUrnAndFacebookImageStaysManual() = runTest {
        val f = Fixture(ChannelType.LINKEDIN); f.respond(li(liPost(image = "urn:li:image:known")))
        assertTrue(f.find(draft(ChannelType.LINKEDIN).copy(imageUri = "content://image"), "urn:li:image:known") is ReconcileResult.Found)
        val g = Fixture(ChannelType.LINKEDIN); g.respond(li(liPost(image = "urn:li:image:other")))
        assertEquals(ReconcileResult.NotFound, g.find(draft(ChannelType.LINKEDIN).copy(imageUri = "content://image"), "urn:li:image:known"))
        val h = Fixture(); unavailable("media_unverifiable", h.find(draft().copy(imageUri = "content://image")))
        assertTrue(h.requests.isEmpty())
    }

    @Test fun missingSchemaAndMissingImageIdentityNeverBecomeNotFound() = runTest {
        val f = Fixture(ChannelType.LINKEDIN); f.respond(buildJsonObject { put("elements", buildJsonArray {}) })
        unavailable("invalid_response", f.find())
        val g = Fixture(ChannelType.LINKEDIN)
        unavailable("media_unverifiable", g.find(draft(ChannelType.LINKEDIN).copy(imageUri = "content://image")))
        assertTrue(g.requests.isEmpty())
    }

    @Test fun malformedMediaCannotBeAcceptedAsMatchingTextPost() = runTest {
        val f = Fixture()
        f.respond(fb(JsonObject(fbPost() + ("attachments" to kotlinx.serialization.json.JsonPrimitive("bad")))))
        unavailable("invalid_response", f.find())
        val g = Fixture(ChannelType.LINKEDIN)
        g.respond(li(JsonObject(liPost() + ("content" to kotlinx.serialization.json.JsonPrimitive("bad")))))
        unavailable("invalid_response", g.find())
    }

    @Test fun matchingPendingLinkedInPostPreventsAutomaticRetry() = runTest {
        val f = Fixture(ChannelType.LINKEDIN)
        f.respond(li(JsonObject(liPost() + ("lifecycleState" to kotlinx.serialization.json.JsonPrimitive("PUBLISH_REQUESTED")))))
        unavailable("pending_publication", f.find())
    }

    @Test fun facebookTimePaginationKeepsOpaqueCursorAndRejectsBadBoundary() = runTest {
        val f = Fixture()
        f.respond(fb(next = "https://graph.facebook.com/v26.0/1234/feed?until=${now / 1000}&__paging_token=cursor"))
        f.respond(fb(fbPost()))
        assertTrue(f.find() is ReconcileResult.Found)
        assertEquals("cursor", f.requests.last().url.queryParameter("__paging_token"))
        val g = Fixture(); g.respond(fb(next = "https://graph.facebook.com/v26.0/1234/feed?until=bad&after=cursor"))
        unavailable("incomplete_feed", g.find())
    }

    @Test fun linkedinNextLinkCannotSkipPages() = runTest {
        val next = linkedin.newBuilder().addQueryParameter("q", "author")
            .addQueryParameter("author", "urn:li:person:member").addQueryParameter("sortBy", "CREATED")
            .addQueryParameter("start", "50").build()
        val f = Fixture(ChannelType.LINKEDIN); f.respond(li(next = next.toString()))
        unavailable("incomplete_feed", f.find())
        assertEquals(1, f.requests.size)
    }

    @Test fun linkedinRelativeNextKeepsOriginalAuthorAndSort() = runTest {
        val f = Fixture(ChannelType.LINKEDIN)
        f.respond(li(next = "?start=25&count=25"))
        f.respond(li(liPost(), start = 25))
        assertTrue(f.find() is ReconcileResult.Found)
        assertEquals("urn:li:person:member", f.requests.last().url.queryParameter("author"))
        assertEquals("CREATED", f.requests.last().url.queryParameter("sortBy"))
        assertEquals("25", f.requests.last().url.queryParameter("start"))
    }

    @Test fun draftHashDetectsContentAndImageChangesWithoutStoringText() {
        val value = draft(); val hash = value.publishFingerprint()
        assertEquals(64, hash.length)
        assertEquals(hash, value.copy().publishFingerprint())
        assertNotEquals(hash, value.copy(text = "Nội dung khác").publishFingerprint())
        assertNotEquals(hash, value.copy(imageUri = "content://image").publishFingerprint())
    }
}
