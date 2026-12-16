package com.lttbdd.socialagent.data.comments

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lttbdd.socialagent.core.database.AppDatabase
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
import java.util.UUID
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class BoundCommentReplyGatewayTest {
    private lateinit var db: AppDatabase
    private val accounts = FakeAccounts()
    private val facebook = Comment("456_7", ChannelType.FACEBOOK, "123_1", "Author", "Question?", 1)

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
    }
    @After fun tearDown() { db.close() }

    @Test fun multipleFacebookPagesStillUseOnlyThePageBoundToPublishedPost() = runTest {
        val owner = accounts.connect(ChannelType.FACEBOOK, "123")
        accounts.connect(ChannelType.FACEBOOK, "999")
        post(facebook, key(owner))
        val fixture = CommentReplyApiFixture { """{"id":"reply"}""" }
        gateway(fixture).clientFor(facebook).reply(facebook.id, "Reviewed")
        assertEquals("Bearer token-123", fixture.requests.single().header("Authorization"))
        assertEquals(listOf(owner), accounts.used)
    }

    @Test fun unknownOrConflictingOwnerNeverFallsBackToAnotherConnectedAccount() = runTest {
        val wrong = accounts.connect(ChannelType.FACEBOOK, "999")
        post(facebook, key(wrong))
        val fixture = CommentReplyApiFixture { error("Không được gọi HTTP") }
        val gateway = gateway(fixture)
        assertTrue(runCatching { gateway.clientFor(facebook).reply(facebook.id, "Reply") }.isFailure)
        assertTrue(fixture.requests.isEmpty())
        assertTrue(accounts.used.isEmpty())
    }

    @Test fun expiredDisconnectedOrMissingPermissionKeepsRequestOffTheNetwork() = runTest {
        val owner = accounts.connect(ChannelType.FACEBOOK, "123")
        post(facebook, key(owner))
        val fixture = CommentReplyApiFixture { error("Không được gọi HTTP") }
        val client = gateway(fixture).clientFor(facebook)
        val token = accounts.tokens.getValue(owner)
        for (invalid in listOf(
            token.copy(expiresAt = 1),
            token.copy(scope = "pages_read_engagement"),
            token.copy(isFacebookProfile = true),
            token.copy(pageTasks = listOf("CREATE_CONTENT")),
            token.copy(pageTasks = listOf("MODERATE")),
            token.copy(pageTasks = emptyList()),
        )) {
            accounts.tokens[owner] = invalid
            assertTrue(runCatching { client.reply(facebook.id, "Reply") }.isFailure)
        }
        accounts.tokens.clear()
        assertTrue(runCatching { client.reply(facebook.id, "Reply") }.isFailure)
        assertTrue(fixture.requests.isEmpty())
    }

    @Test fun boundClientRejectsDifferentCommentIdAndWhitespace() = runTest {
        val owner = accounts.connect(ChannelType.FACEBOOK, "123")
        post(facebook, key(owner))
        val fixture = CommentReplyApiFixture { error("Không được gọi HTTP") }
        val client = gateway(fixture).clientFor(facebook)
        assertTrue(runCatching { client.reply("another", "Text") }.isFailure)
        assertTrue(runCatching { client.reply(facebook.id, "\n ") }.isFailure)
        assertTrue(fixture.requests.isEmpty())
    }

    @Test fun numericLegacyPostOrDemoReceiptCannotGuessAnAccount() = runTest {
        accounts.connect(ChannelType.FACEBOOK, "123")
        val fixture = CommentReplyApiFixture { error("Không được gọi HTTP") }
        val numeric = facebook.copy(remotePostId = "123")
        post(numeric, "legacy")
        assertTrue(runCatching { gateway(fixture).postText(numeric) }.isFailure)
        post(facebook, "demo:v1:${UUID.randomUUID()}")
        assertTrue(runCatching { gateway(fixture).postText(facebook) }.isFailure)
        assertTrue(fixture.requests.isEmpty())
    }

    @Test fun linkedinUsesReceiptOwnerAndCanonicalThreadEvenWhenAnotherMemberIsConnected() = runTest {
        val owner = accounts.connect(ChannelType.LINKEDIN, "owner")
        accounts.connect(ChannelType.LINKEDIN, "other")
        val comment = facebook.copy(id = "7", channel = ChannelType.LINKEDIN, remotePostId = "urn:li:share:42")
        post(comment, key(owner))
        val fixture = CommentReplyApiFixture {
            if (it.method == "GET") {
                """{"id":"7","object":"urn:li:activity:99","commentUrn":"urn:li:comment:(urn:li:activity:99,7)"}"""
            } else """{"id":"reply"}"""
        }
        gateway(fixture).clientFor(comment).reply(comment.id, "Edited")
        assertTrue(fixture.requests.all { it.header("Authorization") == "Bearer token-owner" })
        val request = fixture.requests.last()
        val json = Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).jsonObject
        assertEquals("urn:li:person:owner", json.getValue("actor").jsonPrimitive.content)
        assertEquals(comment.remotePostId, json.getValue("object").jsonPrimitive.content)
    }

    @Test fun currentMemberOAuthScopesHandOffWithoutCallingCommentApi() = runTest {
        val owner = accounts.connect(ChannelType.LINKEDIN, "owner")
        accounts.tokens[owner] = accounts.tokens.getValue(owner).copy(scope = "openid profile w_member_social")
        val comment = facebook.copy(id = "7", channel = ChannelType.LINKEDIN, remotePostId = "urn:li:share:42")
        post(comment, key(owner))
        val fixture = CommentReplyApiFixture { error("Không gọi HTTP khi phải bàn giao") }
        val gateway = gateway(fixture)
        assertEquals(ReplyDelivery.HANDED_OFF, gateway.delivery(comment))
        val error = runCatching { gateway.clientFor(comment).reply(comment.id, "Draft") }.exceptionOrNull()
        assertEquals(ReplyFailure.HANDED_OFF, (error as CommentReplyException).failure)
        assertTrue(fixture.requests.isEmpty())
    }

    @Test fun linkedInReadAndWritePermissionsAreBothRequiredForApiDelivery() = runTest {
        val owner = accounts.connect(ChannelType.LINKEDIN, "owner")
        val comment = facebook.copy(id = "7", channel = ChannelType.LINKEDIN, remotePostId = "urn:li:share:42")
        post(comment, key(owner))
        val fixture = CommentReplyApiFixture { error("Kiểm tra quyền không gọi HTTP") }
        val gateway = gateway(fixture)
        for (scope in listOf("w_member_social_feed", "r_member_social_feed", "w_organization_social_feed r_organization_social_feed")) {
            accounts.tokens[owner] = accounts.tokens.getValue(owner).copy(scope = scope)
            assertEquals(ReplyDelivery.HANDED_OFF, gateway.delivery(comment))
        }
        accounts.tokens[owner] = accounts.tokens.getValue(owner).copy(scope = "r_member_social_feed w_member_social_feed")
        assertEquals(ReplyDelivery.API, gateway.delivery(comment))
        assertTrue(fixture.requests.isEmpty())
    }

    @Test fun organizationAlwaysHandsOffEvenWithOrganizationFeedScopes() = runTest {
        val owner = accounts.connect(ChannelType.LINKEDIN, "urn:li:organization:12")
        val comment = facebook.copy(id = "7", channel = ChannelType.LINKEDIN, remotePostId = "urn:li:ugcPost:42")
        post(comment, key(owner))
        val fixture = CommentReplyApiFixture { error("Kiểm tra quyền không gọi HTTP") }
        val gateway = gateway(fixture)
        assertEquals(ReplyDelivery.HANDED_OFF, gateway.delivery(comment))
        accounts.tokens[owner] = accounts.tokens.getValue(owner)
            .copy(scope = "r_organization_social_feed w_organization_social_feed")
        assertEquals(ReplyDelivery.HANDED_OFF, gateway.delivery(comment))
        val error = runCatching { gateway.clientFor(comment).reply(comment.id, "Draft") }.exceptionOrNull()
        assertEquals(ReplyFailure.HANDED_OFF, (error as CommentReplyException).failure)
        assertTrue(fixture.requests.isEmpty())
        val legacy = comment.copy(remotePostId = "urn:li:activity:99")
        post(legacy, key(owner))
        assertEquals(ReplyDelivery.HANDED_OFF, gateway.delivery(legacy))
    }

    @Test fun automaticClientChecksAccountExpiryAndPermissionsBeforePost() = runTest {
        val owner = accounts.connect(ChannelType.FACEBOOK, "123")
        post(facebook, key(owner))
        val fixture = CommentReplyApiFixture { error("Không được POST") }
        val gateway = gateway(fixture)
        assertTrue(runCatching { gateway.clientForAutomatic(facebook, "999") {}.reply(facebook.id, "Reply") }.isFailure)
        val valid = accounts.tokens.getValue(owner)
        for (invalid in listOf(valid.copy(expiresAt = 1), valid.copy(scope = "pages_read_engagement"), valid.copy(pageTasks = listOf("CREATE_CONTENT")))) {
            accounts.tokens[owner] = invalid
            assertTrue(runCatching { gateway.clientForAutomatic(facebook, "123") {}.reply(facebook.id, "Reply") }.isFailure)
        }
        assertTrue(fixture.requests.isEmpty())
    }

    @Test fun automaticLinkedInMissingReadOrWriteNeverPosts() = runTest {
        val owner = accounts.connect(ChannelType.LINKEDIN, "owner")
        val comment = facebook.copy(id = "7", channel = ChannelType.LINKEDIN, remotePostId = "urn:li:share:42")
        post(comment, key(owner))
        val fixture = CommentReplyApiFixture { error("Không được HTTP") }
        for (scope in listOf("r_member_social_feed", "w_member_social_feed")) {
            accounts.tokens[owner] = accounts.tokens.getValue(owner).copy(scope = scope)
            assertTrue(runCatching { gateway(fixture).clientForAutomatic(comment, "owner") {}.reply("7", "Reply") }.isFailure)
        }
        assertTrue(fixture.requests.isEmpty())
    }

    @Test fun automaticLinkedInFinalGuardCanCancelAfterParentGet() = runTest {
        val owner = accounts.connect(ChannelType.LINKEDIN, "owner")
        val comment = facebook.copy(id = "7", channel = ChannelType.LINKEDIN, remotePostId = "urn:li:share:42")
        post(comment, key(owner))
        val fixture = CommentReplyApiFixture { """{"id":"7","object":"urn:li:activity:99","commentUrn":"urn:li:comment:(urn:li:activity:99,7)"}""" }
        val client = gateway(fixture).clientForAutomatic(comment, "owner") { error("Đã tắt chế độ") }
        assertTrue(runCatching { client.reply("7", "Reply") }.isFailure)
        assertEquals(listOf("GET"), fixture.requests.map { it.method })
    }

    @Test fun automaticClientUsesRealHttpAdapterInsteadOfFakeReply() = runTest {
        val owner = accounts.connect(ChannelType.FACEBOOK, "123")
        post(facebook, key(owner))
        val fixture = CommentReplyApiFixture { """{"id":"reply"}""" }
        var guarded = false
        gateway(fixture).clientForAutomatic(facebook, "123") { guarded = true }.reply(facebook.id, "Reply")
        assertTrue(guarded)
        assertEquals(listOf("POST"), fixture.requests.map { it.method })
        assertEquals("Bearer token-123", fixture.requests.single().header("Authorization"))
    }

    private fun gateway(fixture: CommentReplyApiFixture) = BoundCommentReplyGateway(
        db.postDao(), accounts,
        ChannelType.entries.map { channel ->
            object : SocialChannelClient by FakeSocialChannelClient(channel) {
                override suspend fun reply(commentId: String, text: String) {
                    error("Luồng F6 phải gọi implementation HTTP đã gắn ngữ cảnh, không gọi reply giả của client nền")
                }
            }
        }.toSet(), fixture.api,
    )

    private suspend fun post(comment: Comment, key: String) {
        db.postDao().insertIfAbsent(PostEntity(
            "${comment.channel}-${comment.remotePostId}", null, comment.channel, PostStatus.PUBLISHED,
            key, comment.remotePostId, null, null, 0, 0, 0,
        ))
    }

    private fun key(account: ChannelAccount): String {
        val nonce = UUID.randomUUID().toString()
        return "v1:$nonce:${CommentSyncRepository.v1Fingerprint(account.type, nonce, account.accountId)}"
    }

    private class FakeAccounts : CommentSyncAccounts {
        val tokens = linkedMapOf<ChannelAccount, OAuthToken>()
        val used = mutableListOf<ChannelAccount>()
        fun connect(type: ChannelType, id: String): ChannelAccount {
            val account = ChannelAccount(type, id, id, ConnectionStatus.CONNECTED, emptySet())
            tokens[account] = OAuthToken("token-$id", null,
                "pages_manage_engagement r_member_social_feed w_member_social_feed", isFacebookProfile = false)
            return account
        }
        override suspend fun connected() = tokens.keys.toList()
        override suspend fun <T> withToken(account: ChannelAccount, action: suspend (OAuthToken) -> T): T? {
            used += account
            return tokens[account]?.let { action(it) }
        }
    }
}
