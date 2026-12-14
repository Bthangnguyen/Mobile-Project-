package com.lttbdd.socialagent.data.comments

import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.model.ChannelAccount
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.ConnectionStatus
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.core.social.SocialChannelClient
import com.lttbdd.socialagent.data.fake.FakeSocialChannelClient
import com.lttbdd.socialagent.data.model.OAuthToken
import com.lttbdd.socialagent.data.social.CommentReplyApiFixture
import com.lttbdd.socialagent.feature.channel.CapabilityStatusType
import com.lttbdd.socialagent.feature.channel.ChannelCapabilityEvaluator
import java.lang.reflect.Proxy
import java.util.UUID
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** Kiểm tra adapter thật với DAO/kho token giả; không cần Room hoặc API thật để kiểm tra quyền trước POST. */
class BoundCommentReplyGatewayPermissionsTest {
    private val comment = Comment("456_7", ChannelType.FACEBOOK, "123_1", "Author", "Comment", 1)
    private val owner = ChannelAccount(ChannelType.FACEBOOK, "123", "Page", ConnectionStatus.CONNECTED, emptySet())
    private val requiredTasks = listOf("MODERATE", "CREATE_CONTENT")
    private var token = OAuthToken("fake-page-token", null, "pages_read_engagement pages_manage_engagement",
        pageTasks = requiredTasks, isFacebookProfile = false)
    private var connected = listOf(owner)
    private val nonce = UUID.randomUUID().toString()
    private val post = PostEntity("local-post", null, ChannelType.FACEBOOK, PostStatus.PUBLISHED,
        "v1:$nonce:${CommentSyncRepository.v1Fingerprint(owner.type, nonce, owner.accountId)}",
        comment.remotePostId, null, null, 0, 0, 0)
    private val accounts = object : CommentSyncAccounts {
        override suspend fun connected() = connected
        override suspend fun <T> withToken(account: ChannelAccount, action: suspend (OAuthToken) -> T): T? =
            if (account == owner && account in connected) action(token) else null
    }
    private val posts = requireNotNull(PostDao::class.java.cast(Proxy.newProxyInstance(
        PostDao::class.java.classLoader, arrayOf(PostDao::class.java),
    ) { _, method, args ->
        when (method.name) {
            "getByStatus" -> {
                assertEquals(listOf(PostStatus.PUBLISHED), args!![0])
                listOf(post)
            }
            else -> error("Unexpected DAO operation")
        }
    }))

    private fun gateway(fixture: CommentReplyApiFixture): BoundCommentReplyGateway {
        val base = object : SocialChannelClient by FakeSocialChannelClient(ChannelType.FACEBOOK) {
            override suspend fun reply(commentId: String, text: String): Unit = error("Không dùng reply giả của client nền")
        }
        return BoundCommentReplyGateway(posts, accounts, setOf(base), fixture.api)
    }

    private fun replyCapability() = ChannelCapabilityEvaluator.evaluateCapabilities(
        owner, token.scope, token.pageTasks, token.isFacebookProfile,
    ).single { it.capabilityNameRes == R.string.cap_reply }.statusType

    @Test fun bothKnownTasksAllowOnePostUsingTheBoundPageToken() = runTest {
        val fixture = CommentReplyApiFixture { """{"id":"reply"}""" }
        assertEquals(CapabilityStatusType.SUPPORTED, replyCapability())
        gateway(fixture).clientFor(comment).reply(comment.id, "User edited reply")
        val request = fixture.requests.single()
        assertEquals("POST", request.method)
        assertEquals("/v26.0/456_7/comments", request.url.encodedPath)
        assertEquals("Bearer fake-page-token", request.header("Authorization"))
    }

    @Test fun missingEitherKnownTaskBlocksPostAndMatchesCapabilityScreen() = runTest {
        val fixture = CommentReplyApiFixture { """{"id":"unexpected-reply"}""" }
        val client = gateway(fixture).clientFor(comment)
        for (tasks in listOf(emptyList(), listOf("MODERATE"), listOf("CREATE_CONTENT"), listOf("ANALYZE"))) {
            token = token.copy(pageTasks = tasks)
            assertEquals(CapabilityStatusType.REQUIRES_PERMISSION, replyCapability())
            val error = runCatching { client.reply(comment.id, "Keep draft") }.exceptionOrNull()
            assertEquals(ReplyFailure.PERMISSION, (error as? CommentReplyException)?.failure)
        }
        assertTrue(fixture.requests.isEmpty())
    }

    @Test fun unknownTasksPreserveLegacyScopeChecksAndApiPermissionEnforcement() = runTest {
        token = token.copy(pageTasks = null)
        val fixture = CommentReplyApiFixture(403) { """{"error":{"code":200}}""" }
        assertEquals(CapabilityStatusType.SUPPORTED, replyCapability())
        val error = runCatching { gateway(fixture).clientFor(comment).reply(comment.id, "Draft") }
            .exceptionOrNull() as CommentReplyException
        assertEquals(ReplyFailure.PERMISSION, error.failure)
        assertEquals(1, fixture.requests.size)
    }

    @Test fun missingScopeBlocksPostEvenWithBothTasks() = runTest {
        token = token.copy(scope = "pages_read_engagement")
        val fixture = CommentReplyApiFixture { error("Không gọi HTTP khi thiếu scope") }
        assertEquals(CapabilityStatusType.REQUIRES_PERMISSION, replyCapability())
        val error = runCatching { gateway(fixture).clientFor(comment).reply(comment.id, "Draft") }
            .exceptionOrNull() as CommentReplyException
        assertEquals(ReplyFailure.PERMISSION, error.failure)
        assertTrue(fixture.requests.isEmpty())
    }

    @Test fun tasksAreReadAgainWhenSendStartsRatherThanWhenAdapterWasCreated() = runTest {
        val fixture = CommentReplyApiFixture { """{"id":"unexpected-reply"}""" }
        val client = gateway(fixture).clientFor(comment)
        token = token.copy(pageTasks = listOf("MODERATE"))
        val error = runCatching { client.reply(comment.id, "Latest draft") }.exceptionOrNull()
        assertEquals(ReplyFailure.PERMISSION, (error as? CommentReplyException)?.failure)
        assertTrue(fixture.requests.isEmpty())
    }

    @Test fun readPostContextIsNotBlockedByMissingWriteTasks() = runTest {
        token = token.copy(scope = "pages_read_engagement", pageTasks = emptyList())
        val fixture = CommentReplyApiFixture { """{"message":"Full original post"}""" }
        assertEquals("Full original post", gateway(fixture).postText(comment))
        assertEquals(listOf("GET"), fixture.requests.map { it.method })
    }
}
