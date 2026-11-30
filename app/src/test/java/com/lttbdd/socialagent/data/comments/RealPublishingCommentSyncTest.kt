package com.lttbdd.socialagent.data.comments

import android.app.Application
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lttbdd.socialagent.core.database.AppDatabase
import com.lttbdd.socialagent.core.database.entity.DraftEntity
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.model.ChannelAccount
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.CommentCategory
import com.lttbdd.socialagent.core.model.CommentStatus
import com.lttbdd.socialagent.core.model.ConnectionStatus
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.core.publishing.EnqueueResult
import com.lttbdd.socialagent.core.social.SocialChannelClient
import com.lttbdd.socialagent.data.fake.FakeSocialChannelClient
import com.lttbdd.socialagent.data.model.OAuthToken
import com.lttbdd.socialagent.data.publishing.LinkedInPublishBindings
import com.lttbdd.socialagent.data.publishing.PublishQueueRepository
import com.lttbdd.socialagent.data.publishing.PublishScheduler
import com.lttbdd.socialagent.data.social.PublishDestinations
import com.lttbdd.socialagent.data.social.PublishHttp
import com.lttbdd.socialagent.data.social.PublishingAccounts
import com.lttbdd.socialagent.data.social.SocialCommentReader
import com.lttbdd.socialagent.di.SocialPublishingModule
import java.io.File
import java.lang.reflect.Proxy
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Timeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Chỉ giả HTTP; hàng đợi, client publish, parser comment, DataStore và Room đều chạy thật. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RealPublishingCommentSyncTest {
    @get:Rule val temporary = TemporaryFolder()

    private lateinit var db: AppDatabase
    private val accounts = Accounts()
    private val scopes = mutableListOf<CoroutineScope>()
    private val page = account(ChannelType.FACEBOOK, "123")
    private val member = account(ChannelType.LINKEDIN, "member")

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
    }

    @After
    fun tearDown() {
        db.close()
        scopes.forEach { it.cancel() }
    }

    @Test
    fun facebookFeedPublishesAfterBindingRestartAndItsRemoteIdReachesCommentReader() = runTest {
        accounts.connect(page, pageToken())
        val original = bindings()
        val calls = FakeCalls { request ->
            if (request.method == "POST") {
                assertEquals("/v26.0/123/feed", request.url.encodedPath)
                response(request, """{"id":"123_456"}""")
            } else {
                assertEquals("/v26.0/123_456/comments", request.url.encodedPath)
                response(request, facebookComments())
            }
        }
        saveDraft("facebook", page.type, text = "Đã duyệt https://example.com/story")
        val firstQueue = queue(original, calls)
        val id = (firstQueue.enqueue("facebook") as EnqueueResult.Queued).postId
        val key = db.postDao().getById(id)!!.idempotencyKey
        UUID.fromString(key)
        assertEquals(page.accountId, original.accountId(page.type, key))
        assertTrue(calls.requests.isEmpty())

        scopes.last().coroutineContext[Job]!!.cancelAndJoin()
        val reopened = bindings()
        assertEquals(1, queue(reopened, calls).processQueue().published)
        val post = db.postDao().getById(id)!!
        assertEquals(PostStatus.PUBLISHED, post.status)
        assertEquals("123_456", post.remotePostId)
        val form = Buffer().also { calls.requests.single().body!!.writeTo(it) }.readUtf8()
        assertTrue(form.contains("link=https%3A%2F%2Fexample.com%2Fstory"))
        assertFalse(form.contains("page-token-fixture"))

        val sync = sync(reopened, calls)
        assertEquals(CommentSyncResult(), sync.sync())
        val row = db.commentDao().observe().first().single()
        assertEquals("facebook-comment", row.id)
        assertEquals("123_456", row.remotePostId)
        assertEquals("Bình luận Facebook", row.text)
        assertEquals(CommentStatus.NEW, row.status)
        assertNull(row.category)
        assertEquals(listOf("POST", "GET"), calls.requests.map { it.method })
        assertTrue(calls.requests.all { it.header("Authorization") == "Bearer page-token-fixture" })
        assertTrue(calls.requests.all { it.url.queryParameter("access_token") == null })

        db.commentDao().updateStatus(page.type, row.id, CommentStatus.REPLIED)
        db.commentDao().updateCategory(page.type, row.id, CommentCategory.QUESTION)
        assertEquals(CommentSyncResult(), sync.sync())
        val refreshed = db.commentDao().observe().first().single()
        assertEquals(CommentStatus.REPLIED, refreshed.status)
        assertEquals(CommentCategory.QUESTION, refreshed.category)
    }

    @Test
    fun facebookPhotoUsesReturnedPostIdForCommentSyncInsteadOfPhotoId() = runTest {
        accounts.connect(page, pageToken())
        val bindings = bindings()
        val image = File(temporary.root, "fixture.jpg").apply { writeText("fixture-image") }
        val calls = FakeCalls { request ->
            if (request.method == "POST") {
                assertEquals("/v26.0/123/photos", request.url.encodedPath)
                val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                assertTrue(body.contains("fixture-image"))
                response(request, """{"id":"999","post_id":"123_789"}""")
            } else {
                assertEquals("/v26.0/123_789/comments", request.url.encodedPath)
                response(request, facebookComments())
            }
        }
        saveDraft("photo", page.type, imageUri = image.toURI().toString())
        val queue = queue(bindings, calls)
        val id = (queue.enqueue("photo") as EnqueueResult.Queued).postId

        assertEquals(1, queue.processQueue().published)
        assertEquals("123_789", db.postDao().getById(id)!!.remotePostId)
        assertEquals(CommentSyncResult(), sync(bindings, calls).sync())
        assertEquals("123_789", db.commentDao().observe().first().single().remotePostId)
        assertEquals(2, calls.requests.size)
    }

    @Test
    fun facebookBareNumericPostIdUsesSavedPageBindingAfterAnotherPageConnects() = runTest {
        accounts.connect(page, pageToken())
        val bindings = bindings()
        val calls = FakeCalls { request ->
            if (request.method == "POST") {
                response(request, """{"id":"456"}""")
            } else {
                assertEquals("/v26.0/456/comments", request.url.encodedPath)
                response(request, facebookComments())
            }
        }
        saveDraft("facebook", page.type)
        val queue = queue(bindings, calls)
        val id = (queue.enqueue("facebook") as EnqueueResult.Queued).postId
        assertEquals(1, queue.processQueue().published)
        assertEquals("456", db.postDao().getById(id)!!.remotePostId)
        accounts.connect(account(ChannelType.FACEBOOK, "999"),
            OAuthToken("other-page-fixture", null, isFacebookProfile = false))

        assertEquals(CommentSyncResult(), sync(bindings, calls).sync())
        assertEquals(2, calls.requests.size)
        assertTrue(calls.requests.all { it.header("Authorization") == "Bearer page-token-fixture" })
        assertEquals("456", db.commentDao().observe().first().single().remotePostId)
    }

    @Test
    fun unboundNumericFacebookIdWithTwoPagesNeverCallsCommentApiAndRequiresManualCheck() = runTest {
        accounts.connect(page, pageToken())
        accounts.connect(account(ChannelType.FACEBOOK, "999"),
            OAuthToken("other-page-fixture", null, isFacebookProfile = false))
        val bindings = bindings()
        val key = UUID.randomUUID().toString()
        db.postDao().insertIfAbsent(PostEntity("legacy-facebook", null, page.type, PostStatus.PUBLISHED,
            key, "456", null, null, 0, 0, 0))
        assertNull(bindings.accountId(page.type, key))
        val calls = FakeCalls { error("Không được thử token của Page nào cho bài thiếu binding") }

        assertEquals(CommentSyncResult(handedOff = true), sync(bindings, calls).sync())
        assertTrue(calls.requests.isEmpty())
        assertTrue(db.commentDao().observe().first().isEmpty())
    }

    @Test
    fun unboundPageQualifiedFacebookIdWithTwoPagesUsesOnlyPageFromPrefix() = runTest {
        accounts.connect(page, pageToken())
        accounts.connect(account(ChannelType.FACEBOOK, "999"),
            OAuthToken("other-page-fixture", null, isFacebookProfile = false))
        val bindings = bindings()
        val key = UUID.randomUUID().toString()
        db.postDao().insertIfAbsent(PostEntity("legacy-facebook", null, page.type, PostStatus.PUBLISHED,
            key, "123_456", null, null, 0, 0, 0))
        assertNull(bindings.accountId(page.type, key))
        val calls = FakeCalls { request ->
            assertEquals("GET", request.method)
            assertEquals("/v26.0/123_456/comments", request.url.encodedPath)
            response(request, facebookComments())
        }

        assertEquals(CommentSyncResult(), sync(bindings, calls).sync())
        assertEquals(1, calls.requests.size)
        assertEquals("Bearer page-token-fixture", calls.requests.single().header("Authorization"))
        assertEquals("123_456", db.commentDao().observe().first().single().remotePostId)
    }

    @Test
    fun linkedInPublishesWithRealClientAndSyncsOriginalAccountAfterDataStoreRestart() = runTest {
        accounts.connect(member, memberToken("member-token-fixture"))
        val original = bindings()
        val calls = FakeCalls { request ->
            if (request.method == "POST") {
                assertEquals("https://api.linkedin.com/rest/posts", request.url.toString())
                response(request, "", 201, mapOf("x-restli-id" to "urn:li:ugcPost:42"))
            } else if (request.url.encodedPath.endsWith("/comments")) {
                assertEquals("/rest/socialActions/urn%3Ali%3AugcPost%3A42/comments", request.url.encodedPath)
                response(request, """
                    {"elements":[{"id":"li-comment","actor":"urn:li:person:reader",
                     "message":{"text":"Bình luận LinkedIn"},"created":{"time":123}}],
                     "paging":{"links":[]}}
                """)
            } else {
                assertEquals("/rest/socialActions/urn%3Ali%3AugcPost%3A42", request.url.encodedPath)
                response(request, """{"commentsSummary":{"totalFirstLevelComments":1}}""")
            }
        }
        saveDraft("linkedin", member.type)
        val queue = queue(original, calls)
        val id = (queue.enqueue("linkedin") as EnqueueResult.Queued).postId
        val key = db.postDao().getById(id)!!.idempotencyKey
        UUID.fromString(key)
        assertEquals(member.accountId, original.accountId(key))
        assertEquals(1, queue.processQueue().published)
        assertEquals("urn:li:ugcPost:42", db.postDao().getById(id)!!.remotePostId)

        scopes.last().coroutineContext[Job]!!.cancelAndJoin()
        val reopened = bindings()
        assertEquals(member.accountId, reopened.accountId(key))
        assertFalse(File(temporary.root, "bindings.preferences_pb").readBytes().toString(Charsets.UTF_8)
            .contains("member-token-fixture"))
        accounts.connect(account(ChannelType.LINKEDIN, "other"), memberToken("other-token-fixture"))

        val sync = sync(reopened, calls)
        assertEquals(CommentSyncResult(), sync.sync())
        assertEquals(3, calls.requests.size)
        assertTrue(calls.requests.all { it.header("Authorization") == "Bearer member-token-fixture" })
        assertTrue(calls.requests.all { it.header("LinkedIn-Version") == "202610" })
        assertTrue(calls.requests.all { it.url.queryParameter("access_token") == null })
        val row = db.commentDao().observe().first().single()
        assertEquals("li-comment", row.id)
        assertEquals("urn:li:ugcPost:42", row.remotePostId)
        assertEquals("Bình luận LinkedIn", row.text)

        accounts.tokens.remove(member)
        assertEquals(CommentSyncResult(handedOff = true), sync.sync())
        assertEquals(3, calls.requests.size)
    }

    @Test
    fun replacingDestinationBeforeWorkerDoesNotCallRealPublishingTransport() = runTest {
        accounts.connect(member, memberToken("original-fixture"))
        val bindings = bindings()
        val calls = FakeCalls { error("Không được gọi HTTP sau khi đổi tài khoản") }
        saveDraft("linkedin", member.type)
        val queue = queue(bindings, calls)
        val id = (queue.enqueue("linkedin") as EnqueueResult.Queued).postId
        accounts.tokens.clear()
        accounts.connect(account(ChannelType.LINKEDIN, "replacement"), memberToken("replacement-fixture"))

        assertEquals(1, queue.processQueue().failed)
        assertEquals(PostStatus.FAILED, db.postDao().getById(id)!!.status)
        assertTrue(calls.requests.isEmpty())
    }

    @Test
    fun fakePublicationIdsNeverReachRealCommentApi() = runTest {
        accounts.connect(page, pageToken())
        accounts.connect(member, memberToken("member-token-fixture"))
        val bindings = bindings()
        val calls = FakeCalls { error("ID giả không được gửi lên API thật") }
        val queue = queue(bindings, calls, setOf(
            FakeSocialChannelClient(ChannelType.FACEBOOK, 0),
            FakeSocialChannelClient(ChannelType.LINKEDIN, 0),
        ))
        saveDraft("facebook", page.type)
        saveDraft("linkedin", member.type)
        queue.enqueue("facebook")
        queue.enqueue("linkedin")
        assertEquals(2, queue.processQueue().published)
        assertEquals(setOf("facebook-1", "linkedin-1"),
            db.postDao().getByStatus(listOf(PostStatus.PUBLISHED)).map { it.remotePostId }.toSet())

        assertEquals(CommentSyncResult(), sync(bindings, calls).sync())
        assertTrue(calls.requests.isEmpty())
        assertTrue(db.commentDao().observe().first().isEmpty())
    }

    private fun bindings(): LinkedInPublishBindings {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scopes += scope
        return LinkedInPublishBindings(
            PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(temporary.root, "bindings.preferences_pb") }),
            accounts::connected,
        )
    }

    private fun queue(
        bindings: LinkedInPublishBindings,
        calls: FakeCalls,
        clients: Set<SocialChannelClient>? = null,
    ): PublishQueueRepository {
        val destinations = PublishDestinations(
            PublishingAccounts(accounts::publishing),
            { channel, key -> bindings.accountId(channel, key) },
            { channel, key, account -> bindings.capture(channel, key, account) },
        )
        val http = PublishHttp(calls)
        val actualClients = clients ?: setOf(
            SocialPublishingModule.facebookClient(ApplicationProvider.getApplicationContext(), destinations, http),
            SocialPublishingModule.linkedInClient(destinations, http),
        )
        return PublishQueueRepository(
            db, db.postDao(), db.draftDao(), actualClients,
            object : PublishScheduler {
                override fun schedule() = Unit
                override fun scheduleStaleCheck(delayMillis: Long) = Unit
            },
            keyFactory = SocialPublishingModule.publishKeyFactory(destinations),
            clock = { 1000L },
        )
    }

    private fun sync(bindings: LinkedInPublishBindings, calls: FakeCalls): CommentSyncRepository {
        val reader = SocialCommentReader(calls)
        return CommentSyncRepository(db.postDao(), db.commentDao(), accounts,
            { channel, key -> bindings.accountId(channel, key) }, reader::fetchPage)
    }

    private suspend fun saveDraft(
        id: String,
        channel: ChannelType,
        text: String = "Bài đã được duyệt",
        imageUri: String? = null,
    ) {
        db.draftDao().upsert(DraftEntity(id, "topic-$id", channel, text, imageUri, null, true, 0))
    }

    private fun account(channel: ChannelType, id: String) =
        ChannelAccount(channel, id, id, ConnectionStatus.CONNECTED, emptySet())

    private fun pageToken() = OAuthToken("page-token-fixture", null, isFacebookProfile = false)

    private fun memberToken(value: String) = OAuthToken(value, null, "w_member_social r_member_social_feed")

    private fun facebookComments() = """
        {"data":[{"id":"facebook-comment","from":{"name":"Reader"},"message":"Bình luận Facebook",
         "created_time":"2026-11-29T00:00:00+0000"}]}
    """

    private class Accounts : CommentSyncAccounts {
        val tokens = linkedMapOf<ChannelAccount, OAuthToken>()

        fun connect(account: ChannelAccount, token: OAuthToken) { tokens[account] = token }

        override suspend fun connected(): List<ChannelAccount> = tokens.keys.toList()

        override suspend fun <T> withToken(account: ChannelAccount, action: suspend (OAuthToken) -> T): T? =
            tokens[account]?.let { action(it) }

        suspend fun publishing(channel: ChannelType): List<Pair<String, OAuthToken>> = tokens.entries
            .filter { it.key.type == channel && it.key.status == ConnectionStatus.CONNECTED }
            .map { it.key.accountId to it.value }
    }

    /** Callback đồng bộ để không mở socket hoặc phụ thuộc lịch chạy HTTP của máy thật. */
    private class FakeCalls(private val respond: (Request) -> Response) : Call.Factory {
        val requests = mutableListOf<Request>()

        override fun newCall(request: Request): Call {
            requests += request
            return Proxy.newProxyInstance(Call::class.java.classLoader, arrayOf(Call::class.java)) { proxy, method, args ->
                when (method.name) {
                    "enqueue" -> { (args!![0] as Callback).onResponse(proxy as Call, respond(request)); null }
                    "request" -> request
                    "cancel" -> null
                    "isExecuted" -> true
                    "isCanceled" -> false
                    "timeout" -> Timeout.NONE
                    "toString" -> "CommentSyncFixtureCall"
                    else -> error("Unexpected Call method: ${method.name}")
                }
            } as Call
        }
    }

    private fun response(request: Request, body: String, code: Int = 200, headers: Map<String, String> = emptyMap()) =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
            .body(body.toResponseBody()).apply { headers.forEach { (name, value) -> header(name, value) } }.build()
}
