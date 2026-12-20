package com.lttbdd.socialagent.data.comments

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Rule
import org.junit.rules.TemporaryFolder

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lttbdd.socialagent.core.database.AppDatabase
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.model.ChannelAccount
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.CommentCategory
import com.lttbdd.socialagent.core.model.CommentStatus
import com.lttbdd.socialagent.core.model.ConnectionStatus
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.data.model.OAuthToken
import com.lttbdd.socialagent.data.social.CommentApiException
import com.lttbdd.socialagent.data.social.RemoteCommentPage
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CommentSyncRepositoryTest {
    private lateinit var db: AppDatabase
    private val page = account(ChannelType.FACEBOOK, "123")
    private val member = account(ChannelType.LINKEDIN, "member")
    private val accounts = FakeAccounts()
    @get:Rule val folder = TemporaryFolder()
    private val storeScope = CoroutineScope(Dispatchers.IO)
    private val preferences by lazy {
        CommentNotificationPreferences(
            PreferenceDataStoreFactory.create(scope = storeScope) {
                folder.root.resolve("notifications.preferences_pb")
            },
        )
    }

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
    }

    @After fun tearDown() {
        storeScope.cancel()
        db.close()
    }

    @Test
    fun readsAllPagesAndRerunUpdatesContentWithoutOverwritingLocalState() = runTest {
        accounts.connect(page)
        post(page.type, "123_1")
        val cursors = mutableListOf<String?>()
        var text = "original"
        val sync = repository { channel, post, _, cursor ->
            cursors += cursor
            if (cursor == null) RemoteCommentPage(listOf(remote("first", channel, post, text)), "next")
            else RemoteCommentPage(listOf(remote("second", channel, post)), null)
        }

        val firstSync = sync.sync()
        assertTrue(firstSync.newComments.isEmpty())
        assertEquals(listOf(null, "next"), cursors)
        db.commentDao().updateStatus(page.type, "first", CommentStatus.REPLIED)
        db.commentDao().updateCategory(page.type, "first", CommentCategory.QUESTION)

        text = "edited"
        assertEquals(emptyList<Comment>(), sync.sync().newComments)
        val rows = db.commentDao().observe().first().associateBy { it.id }
        assertEquals(setOf("first", "second"), rows.keys)
        val first = rows.getValue("first")
        assertEquals("edited", first.text)
        assertEquals(CommentStatus.REPLIED, first.status)
        assertEquals(CommentCategory.QUESTION, first.category)
        assertEquals(listOf(null, "next", null, "next"), cursors)
    }

    @Test
    fun unboundNumericFacebookPostHandsOffEvenWithOnePageAndDoesNotBlockKnownPosts() = runTest {
        accounts.connect(page)
        post(page.type, "456", idempotencyKey = UUID.randomUUID().toString())
        post(page.type, "123_789")
        val fetched = mutableListOf<String>()
        val sync = repository { channel, remoteId, token, _ ->
            fetched += remoteId
            assertEquals(page.accountId, token)
            RemoteCommentPage(listOf(remote("known-comment", channel, remoteId)), null)
        }

        assertEquals(CommentSyncResult(handedOff = true), sync.sync())
        assertEquals(listOf("123_789"), fetched)
        assertEquals("123_789", db.commentDao().observe().first().single().remotePostId)
    }

    @Test
    fun accountFailureAllowsOtherAccountsAndOnlyTransientFailuresNeedRetry() = runTest {
        accounts.connect(page)
        accounts.connect(member)
        post(page.type, "123_1")
        post(member.type, "urn:li:share:2")
        var error: Exception = IOException("offline")
        val sync = repository { channel, post, token, _ ->
            if (channel == page.type) throw error
            assertEquals(member.accountId, token)
            RemoteCommentPage(listOf(remote("saved", channel, post)), null)
        }

        assertEquals(CommentSyncResult(hasFailures = true, shouldRetry = true), sync.sync())
        assertEquals("saved", db.commentDao().observe().first().single().id)
        error = CommentApiException(false)
        assertEquals(CommentSyncResult(hasFailures = true, shouldRetry = false), sync.sync())
    }

    @Test
    fun skipsUnpublishedPostsMissingRemoteIdsAndDisconnectedAccounts() = runTest {
        post(page.type, "123_1")
        post(member.type, null)
        post(member.type, "urn:li:share:2", PostStatus.FAILED)
        accounts.connect(member)

        assertEquals(CommentSyncResult(), repository { _, _, _, _ -> error("Unexpected network call") }.sync())
        assertTrue(db.commentDao().observe().first().isEmpty())
    }

    @Test
    fun disconnectDuringFetchDiscardsLateResultAndStopsPagination() = runTest {
        accounts.connect(page)
        post(page.type, "123_1")
        val sync = repository { channel, post, _, cursor ->
            assertEquals(null, cursor)
            accounts.tokens.clear()
            RemoteCommentPage(listOf(remote("late", channel, post)), "next")
        }
        val result = sync.sync()
        assertTrue(result.newComments.isEmpty())
        assertEquals(CommentSyncResult(), result)
        assertTrue(db.commentDao().observe().first().isEmpty())
    }

    @Test
    fun emptyBaselineAndPendingPageSurviveRepositoryRecreation() = runTest {
        accounts.connect(page)
        post(page.type, "123_99")
        assertTrue(repository { _, _, _, _ -> RemoteCommentPage(emptyList(), null) }.sync().newComments.isEmpty())
        val result = repository { channel, post, _, cursor ->
            if (cursor != null) throw IOException()
            RemoteCommentPage(listOf(remote("new", channel, post)), "next")
        }.sync()
        assertTrue(result.shouldRetry)
        assertEquals("new", result.newComments.single().id)
        val retry = repository { _, _, _, _ -> RemoteCommentPage(emptyList(), null) }
        assertEquals("new", retry.sync().newComments.single().id)
        result.pendingIds.forEach { (scope, ids) -> preferences.updatePending(scope, emptySet(), ids.mapTo(mutableSetOf()) { it.second }) }
        assertTrue(retry.sync().newComments.isEmpty())
    }

    @Test
    fun manualAndBackgroundCallsDoNotRunTogether() = runTest {
        accounts.connect(page)
        post(page.type, "123_1")
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        var calls = 0
        val sync = repository { _, _, _, _ ->
            if (++calls == 1) {
                firstStarted.complete(Unit)
                releaseFirst.await()
            } else {
                secondStarted.complete(Unit)
            }
            RemoteCommentPage(emptyList(), null)
        }
        val manual = async { sync.sync() }
        firstStarted.await()
        val background = async(start = CoroutineStart.UNDISPATCHED) { sync.sync() }
        assertFalse(secondStarted.isCompleted)
        releaseFirst.complete(Unit)
        manual.await()
        background.await()
        assertTrue(secondStarted.isCompleted)
    }

    @Test
    fun missingReadScopeHandsOffWithoutRequestingComments() = runTest {
        accounts.connect(member)
        accounts.tokens[member] = OAuthToken(member.accountId, null, scope = "openid profile w_member_social")
        post(member.type, "urn:li:share:2")
        val result = repository { _, _, _, _ -> error("No read permission") }.sync()
        assertEquals(CommentSyncResult(handedOff = true), result)
    }

    @Test
    fun organizationAccountIsHandedOffEvenWithFeedScopes() = runTest {
        val org = account(ChannelType.LINKEDIN, "urn:li:organization:123")
        accounts.connect(org)
        accounts.tokens[org] = OAuthToken("synthetic", null, scope = "r_organization_social_feed r_member_social_feed")
        post(org.type, "urn:li:share:2", idempotencyKey = v1Key(org.type, org.accountId))
        assertEquals(CommentSyncResult(handedOff = true), repository { _, _, _, _ -> error("Member-only F6") }.sync())
    }

    @Test
    fun organizationReadPermissionDoesNotAuthorizeMemberPost() = runTest {
        accounts.connect(member)
        accounts.tokens[member] = OAuthToken(member.accountId, null, scope = "r_organization_social_feed")
        post(member.type, "urn:li:share:2")
        assertEquals(
            CommentSyncResult(handedOff = true),
            repository { _, _, _, _ -> error("Wrong read scope for Member") }.sync(),
        )
    }

    @Test
    fun v1KeyMatchesOnlyOriginalLinkedInAccountEvenWhenSecondAccountIsConnected() = runTest {
        accounts.connect(member)
        accounts.connect(account(ChannelType.LINKEDIN, "other"))
        post(member.type, "urn:li:share:2")
        val tokens = mutableListOf<String>()
        val sync = repository { channel, post, token, _ ->
            tokens += token
            RemoteCommentPage(listOf(remote("synced", channel, post)), null)
        }

        assertEquals(CommentSyncResult(), sync.sync())
        assertEquals(listOf(member.accountId), tokens)
        assertEquals("synced", db.commentDao().observe().first().single().id)

        // Khi tài khoản gốc ngắt kết nối (còn tài khoản LinkedIn khác), bỏ qua bài của tài khoản cũ mà không bật handedOff.
        accounts.tokens.remove(member)
        assertEquals(CommentSyncResult(), sync.sync())
        assertEquals(listOf(member.accountId), tokens)
    }

    @Test
    fun unboundLegacyLinkedInPostRequiresHandoff() = runTest {
        accounts.connect(member)
        db.postDao().insertIfAbsent(
            PostEntity(
                "old",
                null,
                member.type,
                PostStatus.PUBLISHED,
                UUID.randomUUID().toString(),
                "urn:li:share:2",
                null,
                null,
                0,
                0,
                0,
            ),
        )
        assertEquals(
            CommentSyncResult(handedOff = true),
            repository { _, _, _, _ -> error("Unknown destination") }.sync(),
        )
    }

    @Test
    fun linkedInRoleDeniedHandsOffWithoutRetry() = runTest {
        accounts.connect(member)
        post(member.type, "urn:li:share:2")
        val result = repository { _, _, _, _ -> throw CommentApiException(false, 403) }.sync()
        assertEquals(CommentSyncResult(handedOff = true), result)
    }

    private fun repository(fetch: suspend (ChannelType, String, String, String?) -> RemoteCommentPage) =
        CommentSyncRepository(db.postDao(), db.commentDao(), accounts, preferences, fetch)

    private suspend fun post(
        channel: ChannelType,
        remoteId: String?,
        status: PostStatus = PostStatus.PUBLISHED,
        idempotencyKey: String? = null,
    ) {
        val id = "$channel-$remoteId"
        val accountId = if (channel == ChannelType.LINKEDIN) member.accountId else page.accountId
        val key = idempotencyKey ?: v1Key(channel, accountId)
        db.postDao().insertIfAbsent(PostEntity(id, null, channel, status, key, remoteId, null, null, 0, 0, 0))
    }

    private fun v1Key(channel: ChannelType, accountId: String): String {
        val nonce = UUID.randomUUID().toString()
        val digest = CommentSyncRepository.v1Fingerprint(channel, nonce, accountId)
        return "v1:$nonce:$digest"
    }

    private fun remote(id: String, channel: ChannelType, post: String, text: String = "comment") =
        Comment(id, channel, post, "Author", text, 100)

    private fun account(channel: ChannelType, id: String) =
        ChannelAccount(channel, id, id, ConnectionStatus.CONNECTED, emptySet())

    private class FakeAccounts : CommentSyncAccounts {
        val tokens = linkedMapOf<ChannelAccount, OAuthToken>()

        fun connect(account: ChannelAccount) {
            tokens[account] = OAuthToken(account.accountId, null, scope = "r_member_social_feed", isFacebookProfile = false)
        }

        override suspend fun connected() = tokens.keys.toList()

        override suspend fun <T> withToken(account: ChannelAccount, action: suspend (OAuthToken) -> T) =
            tokens[account]?.let { action(it) }
    }
}
