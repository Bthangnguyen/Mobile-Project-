package com.lttbdd.socialagent.data.social

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Draft
import com.lttbdd.socialagent.core.model.PublishResult
import com.lttbdd.socialagent.core.social.SocialChannelClient
import com.lttbdd.socialagent.core.publishing.PublishErrorReason
import com.lttbdd.socialagent.data.model.OAuthToken
import com.lttbdd.socialagent.data.publishing.PublishQueueRepository
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.URLDecoder
import java.time.Instant
import javax.net.ssl.SSLHandshakeException

class SocialPublishClientsTest {
    private var pages = listOf("123" to OAuthToken("test-page", null, "pages_manage_posts", isFacebookProfile = false))
    private var members = listOf("member" to OAuthToken("test-member", null, "w_member_social"))
    private var accountsFailure: Exception? = null
    private val destinations = PublishDestinations(PublishingAccounts {
        accountsFailure?.let { failure -> throw failure }
        if (it == ChannelType.FACEBOOK) pages else members
    })

    @Test
    fun liveClientsCannotReportMissingPostsFromFakeHistory() = runTest {
        val fixture = FakeHttp(200)
        for (client in listOf(facebook(fixture), linkedIn(fixture))) {
            assertEquals(
                com.lttbdd.socialagent.core.model.ReconcileResult.Unavailable("account_context_required"),
                client.findPublishedPost(draft(client.type), 0),
            )
        }
        assertTrue(fixture.requests.isEmpty())
    }

    @Test
    fun destinationStorageErrorIsRetryableAndSendsNoRequest() = runTest {
        val fixture = FakeHttp(body = """{"id":"123_456"}""")
        for (client in listOf(facebook(fixture), linkedIn(fixture))) {
            val key = client.requirePublishKey()
            accountsFailure = IllegalStateException("kho token lỗi")

            assertEquals(
                PublishResult.RetryableError(PublishQueueRepository.REASON_STORAGE),
                client.publish(draft(client.type), key),
            )
            accountsFailure = null
        }
        assertTrue(fixture.requests.isEmpty())
    }

    @Test
    fun facebookFeedSendsFormEncodedMessageAndLinkWithTokenOnlyInHeader() = runTest {
        val fixture = FakeHttp(body = """{"id":"123_456"}""")
        val client = facebook(fixture)
        val link = "https://example.com/story?q=a+b&lang=vi%20VN"
        val message = "Tiếng Việt + ký tự & dấu =\nXem $link."

        val result = client.publish(draft(client.type).copy(text = message), client.requirePublishKey())

        assertEquals(PublishResult.Success("123_456", "https://www.facebook.com/permalink.php?story_fbid=456&id=123"), result)
        val request = fixture.requests.single()
        assertEquals("POST", request.method)
        assertEquals("graph.facebook.com", request.url.host)
        assertEquals("/v26.0/123/feed", request.url.encodedPath)
        assertEquals("Bearer test-page", request.header("Authorization"))
        assertNull(request.url.query)
        assertFalse(request.url.toString().contains("test-page"))
        val body = requireNotNull(request.body)
        assertEquals("application/x-www-form-urlencoded", body.contentType().toString())
        val encoded = request.bodyText()
        val fields = encoded.split('&').map { field ->
            val (name, value) = field.split('=', limit = 2)
            name to URLDecoder.decode(value, Charsets.UTF_8.name())
        }
        assertEquals(listOf("message" to message, "link" to link), fields)
        assertFalse(encoded.contains("test-page"))
        assertTrue(body.isOneShot())
    }

    @Test
    fun facebookPhotoSendsMultipartAndUsesPostId() = runTest {
        val fixture = FakeHttp(body = """{"id":"99","post_id":"123_456"}""")
        val client = facebook(fixture)
        val result = client.publish(draft(client.type).copy(imageUri = "content://test/image"), client.requirePublishKey())

        assertEquals(PublishResult.Success("123_456", "https://www.facebook.com/permalink.php?story_fbid=456&id=123"), result)
        val request = fixture.requests.single()
        assertEquals("/v26.0/123/photos", request.url.encodedPath)
        assertEquals("multipart", request.body?.contentType()?.type)
        assertEquals("form-data", request.body?.contentType()?.subtype)
        assertTrue(request.bodyText().contains("name=\"caption\""))
        assertTrue(request.bodyText().contains("name=\"source\""))
        assertTrue(request.bodyText().contains("image-bytes"))
    }

    @Test
    fun facebookPhotoWithoutValidPostIdLeavesOutcomeUnknown() = runTest {
        for (body in listOf("""{"id":"123"}""", """{"id":"123","post_id":"invalid"}""")) {
            val fixture = FakeHttp(body = body)
            val client = facebook(fixture)
            val imageDraft = draft(client.type).copy(imageUri = "content://test/image")

            val error = runCatching { client.publish(imageDraft, client.requirePublishKey()) }.exceptionOrNull()

            assertTrue(error is IOException)
            assertEquals(1, fixture.requests.size)
        }
    }

    @Test
    fun linkedInUsesMemberUrnAndReturnsRestLiId() = runTest {
        val fixture = FakeHttp(201, headers = mapOf("x-restli-id" to "urn:li:ugcPost:123"))
        val client = linkedIn(fixture)
        val result = client.publish(draft(client.type), client.requirePublishKey())

        assertEquals(PublishResult.Success("urn:li:ugcPost:123", "https://www.linkedin.com/feed/update/urn:li:ugcPost:123/"), result)
        val request = fixture.requests.single()
        assertEquals("https://api.linkedin.com/rest/posts", request.url.toString())
        assertEquals("Bearer test-member", request.header("Authorization"))
        assertEquals("202610", request.header("LinkedIn-Version"))
        assertEquals("2.0.0", request.header("X-Restli-Protocol-Version"))
        assertTrue(request.bodyText().contains("\"author\":\"urn:li:person:member\""))
        assertFalse(Json.parseToJsonElement(request.bodyText()).jsonObject.containsKey("content"))
    }

    @Test
    fun linkedInImagePostUploadsImageThenAttachesImageUrn() = runTest {
        val fixture = linkedInImageHttp()
        val client = linkedIn(fixture)

        val result = client.publish(linkedInImageDraft(), client.requirePublishKey())

        assertEquals(PublishResult.Success("urn:li:share:7", "https://www.linkedin.com/feed/update/urn:li:share:7/"), result)
        assertEquals(4, fixture.requests.size)
        val (initialize, upload, status, post) = fixture.requests
        assertEquals("POST", initialize.method)
        assertEquals("https://api.linkedin.com/rest/images?action=initializeUpload", initialize.url.toString())
        assertEquals("Bearer test-member", initialize.header("Authorization"))
        assertEquals("202610", initialize.header("LinkedIn-Version"))
        assertEquals("2.0.0", initialize.header("X-Restli-Protocol-Version"))
        val owner = Json.parseToJsonElement(initialize.bodyText()).jsonObject
            .getValue("initializeUploadRequest").jsonObject.getValue("owner").jsonPrimitive.content
        assertEquals("urn:li:person:member", owner)

        assertEquals("PUT", upload.method)
        assertEquals(UPLOAD_URL, upload.url.toString())
        assertEquals("Bearer test-member", upload.header("Authorization"))
        assertEquals("image-bytes", upload.bodyText())
        assertTrue(requireNotNull(upload.body).isOneShot())

        assertEquals("GET", status.method)
        assertEquals("/rest/images/urn%3Ali%3Aimage%3AC4E10AQFoyyAjHPMQuQ", status.url.encodedPath)

        assertEquals("https://api.linkedin.com/rest/posts", post.url.toString())
        val media = Json.parseToJsonElement(post.bodyText()).jsonObject
            .getValue("content").jsonObject.getValue("media").jsonObject
        assertEquals(IMAGE_URN, media.getValue("id").jsonPrimitive.content)
        assertEquals("Ảnh minh họa", media.getValue("altText").jsonPrimitive.content)
        fixture.requests.forEach { assertFalse(it.url.toString().contains("test-member")) }
    }

    @Test
    fun linkedInWaitsUntilImageIsAvailableBeforePosting() = runTest {
        val fixture = linkedInImageHttp(
            statuses = listOf(imageStatus("WAITING_UPLOAD"), imageStatus("PROCESSING"), Reply(404), imageStatus("AVAILABLE")),
        )
        val client = linkedIn(fixture)

        val result = client.publish(linkedInImageDraft(), client.requirePublishKey())

        assertTrue(result is PublishResult.Success)
        assertEquals(4, fixture.requests.count { it.method == "GET" })
        assertEquals(1, fixture.postRequests().size)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun linkedInStopsWaitingForImageAfterLimitWithoutPosting() = runTest {
        val fixture = linkedInImageHttp(statuses = listOf(imageStatus("PROCESSING")))
        val client = linkedIn(fixture)
        val key = client.requirePublishKey()
        val startedAt = testScheduler.currentTime

        val result = client.publish(linkedInImageDraft(), key)

        assertEquals(PublishResult.RetryableError(PublishErrorReason.SERVER_ERROR), result)
        assertEquals(5, fixture.requests.count { it.method == "GET" })
        assertEquals(4 * 1_500L, testScheduler.currentTime - startedAt)
        assertTrue(fixture.postRequests().isEmpty())
    }

    @Test
    fun linkedInPostsWhenImageStatusIsNotReadable() = runTest {
        val fixture = linkedInImageHttp(statuses = listOf(Reply(403)))
        val client = linkedIn(fixture)

        val result = client.publish(linkedInImageDraft(), client.requirePublishKey())

        assertTrue(result is PublishResult.Success)
        assertEquals(1, fixture.requests.count { it.method == "GET" })
        assertEquals(1, fixture.postRequests().size)
    }

    @Test
    fun linkedInImageUploadFailuresNeverFallBackToTextPost() = runTest {
        val cases = listOf(
            linkedInImageHttp(init = Reply(500)) to PublishResult.RetryableError(PublishErrorReason.SERVER_ERROR),
            linkedInImageHttp(init = Reply(429, headers = mapOf("Retry-After" to "3"))) to
                PublishResult.RetryableError(PublishErrorReason.RATE_LIMITED, 3_000),
            linkedInImageHttp(init = Reply(401)) to PublishResult.PermanentError(PublishErrorReason.AUTH_EXPIRED),
            linkedInImageHttp(init = Reply(403)) to PublishResult.PermanentError(PublishErrorReason.PERMISSION_DENIED),
            linkedInImageHttp(init = Reply(body = "{}")) to PublishResult.RetryableError(PublishErrorReason.SERVER_ERROR),
            linkedInImageHttp(init = Reply(body = initializeBody(image = "urn:li:digitalmediaAsset:1"))) to
                PublishResult.RetryableError(PublishErrorReason.SERVER_ERROR),
            linkedInImageHttp(upload = Reply(400)) to PublishResult.PermanentError(PublishErrorReason.CONTENT_REJECTED),
            linkedInImageHttp(upload = Reply(413)) to PublishResult.PermanentError(PublishErrorReason.CONTENT_REJECTED),
            linkedInImageHttp(upload = Reply(503, headers = mapOf("Retry-After" to "7"))) to
                PublishResult.RetryableError(PublishErrorReason.SERVER_ERROR, 7_000),
            linkedInImageHttp(upload = Reply(failure = SocketTimeoutException())) to
                PublishResult.RetryableError(PublishErrorReason.NETWORK_UNAVAILABLE),
            linkedInImageHttp(statuses = listOf(imageStatus("PROCESSING_FAILED"))) to
                PublishResult.PermanentError(PublishErrorReason.CONTENT_REJECTED),
            linkedInImageHttp(statuses = listOf(Reply(500))) to PublishResult.RetryableError(PublishErrorReason.SERVER_ERROR),
        )
        for ((fixture, expected) in cases) {
            val client = linkedIn(fixture)

            assertEquals(expected, client.publish(linkedInImageDraft(), client.requirePublishKey()))
            assertTrue(fixture.postRequests().isEmpty())
        }
    }

    @Test
    fun linkedInUploadConnectionFailuresKeepTheirOriginalExceptionType() = runTest {
        for (failure in listOf(UnknownHostException(), ConnectException(), SSLHandshakeException("test"))) {
            for (fixture in listOf(linkedInImageHttp(init = Reply(failure = failure)), linkedInImageHttp(upload = Reply(failure = failure)))) {
                val client = linkedIn(fixture)

                val error = runCatching { client.publish(linkedInImageDraft(), client.requirePublishKey()) }.exceptionOrNull()

                assertEquals(failure.javaClass, error?.javaClass)
                assertTrue(fixture.postRequests().isEmpty())
            }
        }
    }

    @Test
    fun linkedInNeverSendsTokenToUntrustedUploadUrl() = runTest {
        for (url in listOf(
            "https://evil.example/upload",
            "http://www.linkedin.com/dms-uploads/1",
            "https://linkedin.com.evil.example/upload",
        )) {
            val fixture = linkedInImageHttp(init = Reply(body = initializeBody(uploadUrl = url)))
            val client = linkedIn(fixture)

            assertEquals(
                PublishResult.RetryableError(PublishErrorReason.SERVER_ERROR),
                client.publish(linkedInImageDraft(), client.requirePublishKey()),
            )
            assertEquals(1, fixture.requests.size)
        }
    }

    @Test
    fun linkedInUnreadableImageIsRejectedWithoutRequests() = runTest {
        val fixture = linkedInImageHttp()
        val client = linkedIn(fixture) { null }

        assertEquals(
            PublishResult.PermanentError(PublishErrorReason.CONTENT_REJECTED),
            client.publish(linkedInImageDraft(), client.requirePublishKey()),
        )
        assertTrue(fixture.requests.isEmpty())
    }

    @Test
    fun linkedInImageDraftWithoutPublishingScopeDoesNotUpload() = runTest {
        val fixture = linkedInImageHttp()
        val client = linkedIn(fixture)
        val key = client.requirePublishKey()
        members = listOf("member" to OAuthToken("test-member", null, "openid profile"))

        assertEquals(
            PublishResult.PermanentError(PublishErrorReason.PERMISSION_DENIED),
            client.publish(linkedInImageDraft(), key),
        )
        assertTrue(fixture.requests.isEmpty())
    }

    @Test
    fun publishClientUsesLongerTimeoutsWithoutAutomaticRetries() {
        val client = publishOkHttpClient()

        assertEquals(15_000, client.connectTimeoutMillis)
        assertEquals(30_000, client.writeTimeoutMillis)
        assertEquals(30_000, client.readTimeoutMillis)
        assertFalse(client.retryOnConnectionFailure)
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
    }

    @Test
    fun linkedInEncodesHashtagsAndEscapesPlainText() = runTest {
        val fixture = FakeHttp(201, headers = mapOf("x-restli-id" to "urn:li:ugcPost:123"))
        val client = linkedIn(fixture)
        val text = "#Kotlin #Tiếng_Việt\nC# (#Android), #1, url#anchor và {x|y}."

        client.publish(draft(client.type).copy(text = text), client.requirePublishKey())

        val commentary = Json.parseToJsonElement(fixture.requests.single().bodyText())
            .jsonObject.getValue("commentary").jsonPrimitive.content
        assertEquals(
            """{hashtag|\#|Kotlin} {hashtag|\#|Tiếng\_Việt}""" + "\n" +
                """C\# \({hashtag|\#|Android}\), \#1, url\#anchor và \{x\|y\}.""",
            commentary,
        )
    }

    @Test
    fun linkedInWithoutPublishingScopeDoesNotSendRequest() = runTest {
        val fixture = FakeHttp()
        val client = linkedIn(fixture)
        val key = client.requirePublishKey()
        for (scope in listOf(null, "openid profile")) {
            members = listOf("member" to OAuthToken("test-member", null, scope))

            assertEquals(
                PublishResult.PermanentError(PublishErrorReason.PERMISSION_DENIED),
                client.publish(draft(client.type), key),
            )
        }
        assertTrue(fixture.requests.isEmpty())
    }

    @Test
    fun bothClientsReturnRetryAfterAndDoNotRepeatRequests() = runTest {
        val cases = listOf(
            Triple(429, "3", PublishResult.RetryableError(PublishErrorReason.RATE_LIMITED, 3000)),
            Triple(429, "Sun, 06 Nov 1994 08:49:42 GMT", PublishResult.RetryableError(PublishErrorReason.RATE_LIMITED, 5000)),
            Triple(429, null, PublishResult.RetryableError(PublishErrorReason.RATE_LIMITED)),
        )
        for ((status, header, expected) in cases) {
            val fixture = FakeHttp(status, headers = if (header == null) emptyMap() else mapOf("Retry-After" to header))
            for (client in listOf(facebook(fixture), linkedIn(fixture))) {
                assertEquals(expected, client.publish(draft(client.type), client.requirePublishKey()))
            }
            assertEquals(2, fixture.requests.size)
        }
    }

    @Test
    fun serverErrorsKeepUnknownAttemptAndNeverRepeatPostWithSameKey() = runTest {
        for (status in listOf(500, 502, 503, 504, 599)) {
            for (header in listOf("0", "3", "Sun, 06 Nov 1994 08:49:42 GMT", null)) {
                for (type in ChannelType.entries) {
                    val fixture = FakeHttp(status, headers = if (header == null) emptyMap() else mapOf("Retry-After" to header))
                    assertUnknownAttemptBlocksRepeatedPost(type, fixture)
                }
            }
        }
    }

    @Test
    fun facebookServiceErrorsKeepUnknownAttemptRegardlessOfHttpStatus() = runTest {
        for (code in listOf(1, 2)) {
            for (status in listOf(200, 400, 500)) {
                val fixture = FakeHttp(status, """{"error":{"code":$code}}""", mapOf("Retry-After" to "0"))
                assertUnknownAttemptBlocksRepeatedPost(ChannelType.FACEBOOK, fixture)
            }
        }
    }

    private suspend fun assertUnknownAttemptBlocksRepeatedPost(type: ChannelType, fixture: FakeHttp) {
        val store = MemoryPublishReceiptStore()
        fun client(): SocialChannelClient = if (type == ChannelType.FACEBOOK) {
            FacebookClient(destinations, fixture.http, PublishJournal(store)) { null }
        } else LinkedInClient(destinations, fixture.http, { null }, PublishJournal(store))
        val original = client()
        val key = requireNotNull(destinations.newKey(type))

        assertTrue(runCatching { original.publish(draft(type), key) }.exceptionOrNull() is PublishOutcomeUnknownException)
        // Cả gọi lại trong tiến trình hiện tại và worker mới sau restart đều không được POST lại.
        assertTrue(runCatching { original.publish(draft(type), key) }.exceptionOrNull() is PublishOutcomeUnknownException)
        assertTrue(runCatching { client().publish(draft(type), key) }.exceptionOrNull() is PublishOutcomeUnknownException)
        assertEquals(1, fixture.requests.size)
    }

    @Test
    fun rateLimitStillAllowsRetryOfSameKeyAfterClientRestart() = runTest {
        for (type in ChannelType.entries) {
            val store = MemoryPublishReceiptStore()
            var attempts = 0
            val fixture = FakeHttp {
                attempts++
                when {
                    attempts == 1 -> Reply(429, headers = mapOf("Retry-After" to "0"))
                    type == ChannelType.FACEBOOK -> Reply(body = """{"id":"123_456"}""")
                    else -> Reply(201, headers = mapOf("x-restli-id" to "urn:li:share:7"))
                }
            }
            fun client(): SocialChannelClient = if (type == ChannelType.FACEBOOK) {
                FacebookClient(destinations, fixture.http, PublishJournal(store)) { null }
            } else LinkedInClient(destinations, fixture.http, { null }, PublishJournal(store))
            val key = requireNotNull(destinations.newKey(type))

            assertEquals(PublishResult.RetryableError(PublishErrorReason.RATE_LIMITED, 0), client().publish(draft(type), key))
            val result = client().publish(draft(type), key)
            assertTrue(result is PublishResult.Success)
            assertEquals(result, client().publish(draft(type), key))
            assertEquals(2, fixture.requests.size)
        }
    }

    @Test
    fun linkedInWriteConflictIsRetryableAndPreservesRetryAfter() = runTest {
        val cases = listOf(
            Triple(emptyMap(), """{"code":"CONFLICT","message":"Write conflict"}""", null),
            Triple(mapOf("Retry-After" to "7"), """{"code":"CONFLICT"}""", 7_000L),
            Triple(mapOf("Retry-After" to "Sun, 06 Nov 1994 08:49:42 GMT"), "", 5_000L),
        )
        for ((headers, body, retryAfter) in cases) {
            val fixture = FakeHttp(409, body, headers)
            val client = linkedIn(fixture)

            assertEquals(
                PublishResult.RetryableError(PublishErrorReason.SERVER_ERROR, retryAfter),
                client.publish(draft(client.type), client.requirePublishKey()),
            )
            assertEquals(1, fixture.requests.size)
        }
    }

    @Test
    fun linkedInDuplicateConflictRemainsPermanentDespiteRetryAfter() = runTest {
        for (body in listOf(
            """{"code":"DUPLICATE_CONTENT"}""",
            """{"message":"Content is a duplicate of urn:li:share:42"}""",
        )) {
            val fixture = FakeHttp(409, body, mapOf("Retry-After" to "7"))
            val client = linkedIn(fixture)

            assertEquals(
                PublishResult.PermanentError(PublishErrorReason.DUPLICATE_CONTENT),
                client.publish(draft(client.type), client.requirePublishKey()),
            )
            assertEquals(1, fixture.requests.size)
        }
    }

    @Test
    fun facebookPolicyBlockIsRetryableAndPreservesRetryAfter() = runTest {
        val cases = listOf(
            Triple(400, emptyMap(), null),
            Triple(403, mapOf("Retry-After" to "7"), 7000L),
        )
        for ((status, headers, retryAfterMillis) in cases) {
            val fixture = FakeHttp(status, """{"error":{"code":368}}""", headers)
            val client = facebook(fixture)

            assertEquals(
                PublishResult.RetryableError(PublishErrorReason.SERVER_ERROR, retryAfterMillis),
                client.publish(draft(client.type), client.requirePublishKey()),
            )
            assertEquals(1, fixture.requests.size)
        }
    }

    @Test
    fun providerErrorsMapToStableReasons() = runTest {
        val graph = listOf(190 to PublishErrorReason.AUTH_EXPIRED, 200 to PublishErrorReason.PERMISSION_DENIED,
            100 to PublishErrorReason.CONTENT_REJECTED, 506 to PublishErrorReason.DUPLICATE_CONTENT)
        for ((code, reason) in graph) {
            val fixture = FakeHttp(400, """{"error":{"code":$code,"message":"private payload"}}""")
            val client = facebook(fixture)
            assertEquals(PublishResult.PermanentError(reason), client.publish(draft(client.type), client.requirePublishKey()))
        }
        val linkedIn = listOf(401 to PublishErrorReason.AUTH_EXPIRED, 403 to PublishErrorReason.PERMISSION_DENIED,
            422 to PublishErrorReason.CONTENT_REJECTED, 409 to PublishErrorReason.DUPLICATE_CONTENT)
        for ((code, reason) in linkedIn) {
            val message = if (code == 409) "Content is a duplicate of urn:li:share:42" else "private payload"
            val client = linkedIn(FakeHttp(code, """{"message":"$message"}"""))
            assertEquals(PublishResult.PermanentError(reason), client.publish(draft(client.type), client.requirePublishKey()))
        }
    }

    @Test
    fun connectionFailuresKeepTheirOriginalExceptionType() = runTest {
        for (failure in listOf(UnknownHostException(), ConnectException(), SSLHandshakeException("test"), SocketTimeoutException())) {
            val fixture = FakeHttp(failure = failure)
            for (client in listOf(facebook(fixture), linkedIn(fixture))) {
                val error = runCatching { client.publish(draft(client.type), client.requirePublishKey()) }.exceptionOrNull()
                assertEquals(failure.javaClass, error?.javaClass)
            }
            assertEquals(2, fixture.requests.size)
        }
    }

    @Test
    fun expiredCredentialAndUnapprovedDraftNeverSend() = runTest {
        val fixture = FakeHttp()
        val client = facebook(fixture)
        val key = client.requirePublishKey()
        pages = listOf("123" to OAuthToken("expired", 0, isFacebookProfile = false))
        assertEquals(PublishResult.PermanentError(PublishErrorReason.AUTH_EXPIRED), client.publish(draft(client.type), key))
        assertEquals(
            PublishResult.PermanentError(PublishErrorReason.CONTENT_REJECTED),
            client.publish(draft(client.type).copy(approved = false), key),
        )
        assertTrue(fixture.requests.isEmpty())
    }

    @Test
    fun boundKeyDoesNotSwitchPagesAndAmbiguousDestinationHasNoKey() = runTest {
        val fixture = FakeHttp(body = """{"id":"123_456"}""")
        val client = facebook(fixture)
        val key = client.requirePublishKey()
        val unpublishedKeyForRemovedPage = client.requirePublishKey()
        pages = pages + ("999" to OAuthToken("other-page", null, "pages_manage_posts", isFacebookProfile = false))
        assertNull(destinations.newKey(client.type))
        assertTrue(client.publish(draft(client.type), key) is PublishResult.Success)
        assertEquals("/v26.0/123/feed", fixture.requests.single().url.encodedPath)

        pages = pages.drop(1)
        assertTrue(client.publish(draft(client.type), key) is PublishResult.Success)
        for (blocked in listOf("legacy", unpublishedKeyForRemovedPage)) {
            assertEquals(PublishResult.PermanentError(PublishErrorReason.PERMISSION_DENIED), client.publish(draft(client.type), blocked))
        }
        assertEquals(1, fixture.requests.size)
    }

    @Test
    fun malformedSuccessDoesNotScheduleAnotherPost() = runTest {
        val fixture = FakeHttp(201, "{}")
        for (client in listOf(facebook(fixture), linkedIn(fixture))) {
            assertTrue(runCatching { client.publish(draft(client.type), client.requirePublishKey()) }.exceptionOrNull() is IOException)
        }
        assertEquals(2, fixture.requests.size)
    }

    @Test
    fun successfulKeysReturnSameResultAfterClientRecreationWithoutReadingAccounts() = runTest {
        for (type in ChannelType.entries) {
            val store = MemoryPublishReceiptStore()
            val fixture = if (type == ChannelType.FACEBOOK) FakeHttp(body = """{"id":"123_456"}""")
                else FakeHttp(201, headers = mapOf("x-restli-id" to "urn:li:share:7"))
            fun client(): SocialChannelClient = if (type == ChannelType.FACEBOOK) {
                FacebookClient(destinations, fixture.http, PublishJournal(store)) { null }
            } else LinkedInClient(destinations, fixture.http, { null }, PublishJournal(store))
            val key = requireNotNull(destinations.newKey(type))
            val first = client().publish(draft(type), key)
            assertTrue(first is PublishResult.Success)
            accountsFailure = IllegalStateException("Không đọc token sau thành công")
            assertEquals(first, client().publish(draft(type), key))
            accountsFailure = null
            assertEquals(1, fixture.requests.size)
        }
    }

    @Test
    fun concurrentCallsWithSameKeySendOnlyOnePost() = runTest {
        for (clientAndHttp in listOf(
            FakeHttp(body = """{"id":"123_456"}""").let { facebook(it) to it },
            FakeHttp(201, headers = mapOf("x-restli-id" to "urn:li:share:7")).let { linkedIn(it) to it },
        )) {
            val (client, fixture) = clientAndHttp
            val key = client.requirePublishKey()
            val results = List(4) { async { client.publish(draft(client.type), key) } }
                .map { it.await() }
            assertTrue(results.first() is PublishResult.Success)
            assertEquals(1, results.distinct().size)
            assertEquals(1, fixture.requests.size)
        }
    }

    @Test
    fun linkedInResumesSlowImageFromPersistedUrnAfterClientRestart() = runTest {
        val store = MemoryPublishReceiptStore()
        val pending = linkedInImageHttp(statuses = listOf(imageStatus("PROCESSING")))
        val key = requireNotNull(destinations.newKey(ChannelType.LINKEDIN))
        val first = LinkedInClient(destinations, pending.http, { "image".toRequestBody() }, PublishJournal(store))
        assertTrue(first.publish(linkedInImageDraft(), key) is PublishResult.RetryableError)
        val ready = linkedInImageHttp()
        val restarted = LinkedInClient(destinations, ready.http, { error("Không tải ảnh lần nữa") }, PublishJournal(store))

        assertTrue(restarted.publish(linkedInImageDraft(), key) is PublishResult.Success)
        assertEquals(listOf("GET", "POST"), ready.requests.map { it.method })
        assertEquals(1, pending.requests.count { it.method == "PUT" })
        assertTrue(ready.postRequests().single().bodyText().contains(IMAGE_URN))
    }

    @Test
    fun destinationSelectionFiltersPermissionsExpiryBlankTokensAndPageTasksBeforeCounting() = runTest {
        val validPage = pages.single()
        val validMember = members.single()
        pages = listOf(
            "321" to validPage.second.copy(expiresAt = 0),
            "456" to validPage.second.copy(scope = "pages_read_engagement"),
            "789" to validPage.second.copy(pageTasks = listOf("ANALYZE")),
            "999" to validPage.second.copy(accessToken = ""),
            validPage,
        )
        members = listOf(
            "expired" to validMember.second.copy(expiresAt = 0),
            "no-scope" to validMember.second.copy(scope = "openid profile"),
            "blank" to validMember.second.copy(accessToken = ""),
            validMember,
        )
        for (type in ChannelType.entries) {
            val key = requireNotNull(destinations.newKey(type))
            assertEquals(if (type == ChannelType.FACEBOOK) validPage else validMember, destinations.resolve(type, key))
        }
        pages = pages.dropLast(1)
        members = members.dropLast(1)
        for (type in ChannelType.entries) assertNull(destinations.newKey(type))
    }

    @Test
    fun unknownPostOutcomeSurvivesClientRestartAndDoesNotSendAnotherPost() = runTest {
        for (type in ChannelType.entries) {
            val store = MemoryPublishReceiptStore()
            val fixture = FakeHttp(failure = SocketTimeoutException())
            fun client(): SocialChannelClient = if (type == ChannelType.FACEBOOK) {
                FacebookClient(destinations, fixture.http, PublishJournal(store)) { null }
            } else LinkedInClient(destinations, fixture.http, { null }, PublishJournal(store))
            val key = requireNotNull(destinations.newKey(type))

            assertTrue(runCatching { client().publish(draft(type), key) }.exceptionOrNull() is SocketTimeoutException)
            assertTrue(runCatching { client().publish(draft(type), key) }.exceptionOrNull() is IOException)
            assertEquals(1, fixture.requests.size)
        }
    }

    @Test
    fun facebookBoundReconciliationUsesOriginalKeyAndRealGetAfterTimeout() = runBlocking {
        pages = listOf("123" to OAuthToken("test-page", null,
            "pages_manage_posts,pages_read_engagement,pages_read_user_content", isFacebookProfile = false))
        val fixture = FakeHttp { request ->
            if (request.method == "POST") Reply(failure = SocketTimeoutException())
            else Reply(body = """{"data":[{"id":"123_456","from":{"id":"123"},"message":"Bài đã duyệt","is_published":true,"created_time":"${Instant.now().minusSeconds(1)}"}]}""")
        }
        val client = facebook(fixture)
        val key = client.requirePublishKey()
        assertTrue(runCatching { client.publish(draft(client.type), key) }.exceptionOrNull() is SocketTimeoutException)
        assertEquals(
            com.lttbdd.socialagent.core.model.ReconcileResult.Found("123_456", "https://www.facebook.com/123_456"),
            client.forPublishKey(key).findPublishedPost(draft(client.type), 0),
        )
        assertEquals(listOf("POST", "GET"), fixture.requests.map { it.method })
    }

    @Test
    fun editedDraftDisconnectedOwnerAndLegacyReceiptCannotProduceNotFound() = runBlocking {
        pages = listOf("123" to OAuthToken("test-page", null,
            "pages_manage_posts,pages_read_engagement,pages_read_user_content", isFacebookProfile = false))
        val fixture = FakeHttp(failure = SocketTimeoutException())
        val client = facebook(fixture)
        val key = client.requirePublishKey()
        runCatching { client.publish(draft(client.type), key) }
        val bound = client.forPublishKey(key)
        assertEquals(
            com.lttbdd.socialagent.core.model.ReconcileResult.Unavailable("context_unverifiable"),
            bound.findPublishedPost(draft(client.type).copy(text = "Đã sửa sau khi gửi"), 0),
        )
        pages = emptyList()
        assertEquals(
            com.lttbdd.socialagent.core.model.ReconcileResult.Unavailable("account_unavailable"),
            bound.findPublishedPost(draft(client.type), 0),
        )
        assertEquals(
            com.lttbdd.socialagent.core.model.ReconcileResult.Unavailable("context_unverifiable"),
            facebook(fixture).forPublishKey(key).findPublishedPost(draft(client.type), 0),
        )
        assertEquals(1, fixture.requests.size)
    }

    @Test
    fun linkedInBoundReconciliationReadsAuthorFeedAfterUnknownPost() = runBlocking {
        members = listOf("member" to OAuthToken("test-member", null, "w_member_social r_member_social"))
        val fixture = FakeHttp { request ->
            if (request.method == "POST") Reply(failure = SocketTimeoutException())
            else Reply(body = """{"elements":[{"id":"urn:li:share:7","author":"urn:li:person:member","commentary":"Bài đã duyệt","createdAt":${System.currentTimeMillis() - 1000},"lifecycleState":"PUBLISHED"}],"paging":{"start":0,"count":25,"links":[]}}""")
        }
        val client = linkedIn(fixture)
        val key = client.requirePublishKey()
        runCatching { client.publish(draft(client.type), key) }
        assertTrue(client.forPublishKey(key).findPublishedPost(draft(client.type), 0)
            is com.lttbdd.socialagent.core.model.ReconcileResult.Found)
        assertEquals(listOf("POST", "GET"), fixture.requests.map { it.method })
        assertEquals("urn:li:person:member", fixture.requests.last().url.queryParameter("author"))
    }

    @Test
    fun linkedInTimeoutReconcilesTheExactCommentarySentByTheRealClient() = runBlocking {
        members = listOf("member" to OAuthToken("test-member", null, "w_member_social r_member_social"))
        for (text in listOf(
            "Học Kotlin #Android",
            "#Tiếng_Việt #Kotlin",
            "C# #1 url#anchor & #",
            """|{}@[]()<>#\*_~""",
        )) {
            var sentCommentary: String? = null
            val fixture = FakeHttp { request ->
                if (request.method == "POST") {
                    sentCommentary = Json.parseToJsonElement(request.bodyText())
                        .jsonObject.getValue("commentary").jsonPrimitive.content
                    Reply(failure = SocketTimeoutException())
                } else {
                    val item = buildJsonObject {
                        put("id", "urn:li:share:7")
                        put("author", "urn:li:person:member")
                        put("commentary", requireNotNull(sentCommentary))
                        put("createdAt", System.currentTimeMillis() - 1_000)
                        put("lifecycleState", "PUBLISHED")
                    }
                    Reply(body = buildJsonObject {
                        put("elements", buildJsonArray { add(item) })
                        putJsonObject("paging") {
                            put("start", 0)
                            put("count", 25)
                            put("links", buildJsonArray {})
                        }
                    }.toString())
                }
            }
            val client = linkedIn(fixture)
            val value = draft(client.type).copy(text = text)
            val key = client.requirePublishKey()
            assertTrue(runCatching { client.publish(value, key) }.exceptionOrNull() is SocketTimeoutException)

            assertEquals(
                com.lttbdd.socialagent.core.model.ReconcileResult.Found(
                    "urn:li:share:7", "https://www.linkedin.com/feed/update/urn:li:share:7/",
                ),
                client.forPublishKey(key).findPublishedPost(value, 0),
            )
            // Biên nhận UNKNOWN vẫn chặn POST trực tiếp; hàng đợi xử lý Found để lưu bài đã đăng.
            assertTrue(runCatching { client.publish(value, key) }.exceptionOrNull() is IOException)
            assertEquals(listOf("POST", "GET"), fixture.requests.map { it.method })
        }
    }

    @Test
    fun linkedInUnknownPostWithoutPostsReadScopeRemainsManualWithoutAnotherPost() = runBlocking {
        for (scopes in listOf(
            "openid profile w_member_social",
            "openid profile w_member_social r_member_social_feed w_member_social_feed",
        )) {
            members = listOf("member" to OAuthToken("test-member", null, scopes))
            val fixture = FakeHttp(failure = SocketTimeoutException())
            val client = linkedIn(fixture)
            val value = draft(client.type)
            val key = client.requirePublishKey()
            assertTrue(runCatching { client.publish(value, key) }.exceptionOrNull() is SocketTimeoutException)

            assertEquals(
                com.lttbdd.socialagent.core.model.ReconcileResult.Unavailable("permission_denied"),
                client.forPublishKey(key).findPublishedPost(value, 0),
            )
            assertTrue(runCatching { client.publish(value, key) }.exceptionOrNull() is IOException)
            assertEquals(listOf("POST"), fixture.requests.map { it.method })
        }
    }

    private fun facebook(fixture: FakeHttp) =
        FacebookClient(destinations, fixture.http) { "image-bytes".toRequestBody("image/jpeg".toMediaType()) }

    @Test
    fun savedSuccessfulReceiptSurvivesRestartAndSkipsAccountResolutionAndFeed() = runTest {
        for (type in ChannelType.entries) {
            val store = MemoryPublishReceiptStore()
            val fixture = FakeHttp(201, body = """{"id":"123_456"}""",
                headers = mapOf("x-restli-id" to "urn:li:share:7"))
            fun client(): SocialChannelClient = if (type == ChannelType.FACEBOOK) {
                FacebookClient(destinations, fixture.http, PublishJournal(store)) { null }
            } else LinkedInClient(destinations, fixture.http, { null }, PublishJournal(store))
            val initial = client()
            val key = initial.requirePublishKey()
            val value = draft(type)
            val success = initial.publish(value, key) as PublishResult.Success
            val restarted = client() as com.lttbdd.socialagent.data.publishing.PublishKeyBinding
            accountsFailure = IllegalStateException("Không được resolve khi đã có receipt thành công")
            assertEquals(
                com.lttbdd.socialagent.core.model.ReconcileResult.Found(success.remotePostId, success.url),
                restarted.forPublishKey(key).findPublishedPost(value, 0),
            )
            assertEquals(1, fixture.requests.size)
            assertEquals("POST", fixture.requests.single().method)
            accountsFailure = null
        }
    }

    @Test
    fun incompleteOrConflictingSuccessfulReceiptNeverFallsBackToFeed() = runTest {
        for (type in ChannelType.entries) {
            val value = draft(type)
            val id = if (type == ChannelType.FACEBOOK) "123_456" else "urn:li:share:7"
            val url = if (type == ChannelType.FACEBOOK) "https://www.facebook.com/123_456"
                else "https://www.linkedin.com/feed/update/urn:li:share:7/"
            val complete = PublishReceipt(id, url, draftFingerprint = value.publishFingerprint())
            for (receipt in listOf(
                complete.copy(url = null), complete.copy(remotePostId = null),
                complete.copy(outcomeUnknown = true), complete.copy(url = "https://attacker.example/post"),
                complete.copy(draftFingerprint = "wrong"),
            )) {
                val store = object : PublishReceiptStore by MemoryPublishReceiptStore() {
                    override suspend fun read(key: String) = receipt
                }
                val fixture = FakeHttp()
                val client = if (type == ChannelType.FACEBOOK) {
                    FacebookClient(destinations, fixture.http, PublishJournal(store)) { null }
                } else LinkedInClient(destinations, fixture.http, { null }, PublishJournal(store))
                accountsFailure = IllegalStateException("Không được resolve receipt sai")
                assertEquals(
                    com.lttbdd.socialagent.core.model.ReconcileResult.Unavailable("context_unverifiable"),
                    (client as com.lttbdd.socialagent.data.publishing.PublishKeyBinding)
                        .forPublishKey("v1:test:account").findPublishedPost(value, 0),
                )
                assertTrue(fixture.requests.isEmpty())
                accountsFailure = null
            }
        }
    }

    @Test
    fun receiptCannotBypassApprovalOrChannelContext() = runTest {
        val value = draft(ChannelType.FACEBOOK)
        val receipt = PublishReceipt("123_456", "https://www.facebook.com/123_456",
            draftFingerprint = value.publishFingerprint())
        val store = object : PublishReceiptStore by MemoryPublishReceiptStore() {
            override suspend fun read(key: String) = receipt
        }
        val fixture = FakeHttp()
        val client = FacebookClient(destinations, fixture.http, PublishJournal(store)) { null }
        for (invalid in listOf(value.copy(approved = false), value.copy(channel = ChannelType.LINKEDIN))) {
            assertEquals(
                com.lttbdd.socialagent.core.model.ReconcileResult.Unavailable("account_context_required"),
                client.forPublishKey("v1:test:account").findPublishedPost(invalid, 0),
            )
        }
        assertTrue(fixture.requests.isEmpty())
    }

    private fun linkedIn(
        fixture: FakeHttp,
        readImage: suspend (String) -> RequestBody? = { "image-bytes".toRequestBody("image/png".toMediaType()) },
    ) = LinkedInClient(destinations, fixture.http, readImage)

    private fun linkedInImageDraft() =
        draft(ChannelType.LINKEDIN).copy(imageUri = "content://test/image", imageAltText = "Ảnh minh họa")

    private fun initializeBody(uploadUrl: String = UPLOAD_URL, image: String = IMAGE_URN) =
        """{"value":{"uploadUrlExpiresAt":1700000000000,"uploadUrl":"$uploadUrl","image":"$image"}}"""

    private fun imageStatus(status: String) = Reply(body = """{"id":"$IMAGE_URN","status":"$status"}""")

    /** Trả lời theo từng bước của luồng ảnh LinkedIn; trạng thái ảnh lấy lần lượt, giữ phần tử cuối. */
    private fun linkedInImageHttp(
        init: Reply = Reply(body = initializeBody()),
        upload: Reply = Reply(201),
        statuses: List<Reply> = listOf(imageStatus("AVAILABLE")),
        post: Reply = Reply(201, headers = mapOf("x-restli-id" to "urn:li:share:7")),
    ): FakeHttp {
        val pending = ArrayDeque(statuses)
        return FakeHttp { request ->
            when {
                request.method == "PUT" -> upload
                request.url.encodedPath == "/rest/images" -> init
                request.url.encodedPath.startsWith("/rest/images/") ->
                    if (pending.size > 1) pending.removeFirst() else pending.first()
                else -> post
            }
        }
    }

    private fun FakeHttp.postRequests() = requests.filter { it.url.encodedPath == "/rest/posts" }

    private suspend fun SocialChannelClient.requirePublishKey(): String = requireNotNull(destinations.newKey(type))

    private fun draft(type: ChannelType) = Draft("draft", "topic", type, "Bài đã duyệt", approved = true)

    private fun Request.bodyText(): String = Buffer().also { requireNotNull(body).writeTo(it) }.readUtf8()

    private class Reply(
        val code: Int = 200,
        val body: String = "",
        val headers: Map<String, String> = emptyMap(),
        val failure: IOException? = null,
    )

    private class FakeHttp(private val reply: (Request) -> Reply) {
        constructor(
            code: Int = 200,
            body: String = "",
            headers: Map<String, String> = emptyMap(),
            failure: IOException? = null,
        ) : this({ Reply(code, body, headers, failure) })

        val requests = mutableListOf<Request>()
        private val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request()
            val next = reply(chain.request())
            next.failure?.let { throw it }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(next.code).message("fixture").body(next.body.toResponseBody())
                .apply { next.headers.forEach { (name, value) -> header(name, value) } }
                .build()
        }.build()
        val http = PublishHttp(client) { Instant.parse("1994-11-06T08:49:37Z").toEpochMilli() }
    }

    private companion object {
        const val IMAGE_URN = "urn:li:image:C4E10AQFoyyAjHPMQuQ"
        const val UPLOAD_URL = "https://www.linkedin.com/dms-uploads/sp/v2/C4E10AQFoyyAjHPMQuQ/uploaded-image/0?ca=vector_feedshare&cn=uploads&v=beta"
    }
}
