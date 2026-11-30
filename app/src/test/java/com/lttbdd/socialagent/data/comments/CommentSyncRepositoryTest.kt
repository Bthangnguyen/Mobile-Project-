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
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.CommentCategory
import com.lttbdd.socialagent.core.model.CommentStatus
import com.lttbdd.socialagent.core.model.ConnectionStatus
import com.lttbdd.socialagent.core.model.Draft
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.core.model.PublishResult
import com.lttbdd.socialagent.core.publishing.EnqueueResult
import com.lttbdd.socialagent.core.social.SocialChannelClient
import com.lttbdd.socialagent.data.fake.FakeSocialChannelClient
import com.lttbdd.socialagent.data.model.OAuthToken
import com.lttbdd.socialagent.data.publishing.LinkedInPublishBindings
import com.lttbdd.socialagent.data.publishing.PublishQueueRepository
import com.lttbdd.socialagent.data.publishing.PublishScheduler
import com.lttbdd.socialagent.data.publishing.PublishKeyFactory
import com.lttbdd.socialagent.data.social.CommentApiException
import com.lttbdd.socialagent.data.social.RemoteCommentPage
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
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
    private val bindingIds = mutableMapOf<String, String>()
    @get:Rule val temporary = TemporaryFolder()
    private val storeScopes = mutableListOf<CoroutineScope>()

    private fun bindings(file: File = File(temporary.root, "bindings.preferences_pb")): LinkedInPublishBindings {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        storeScopes += scope
        return LinkedInPublishBindings(
            PreferenceDataStoreFactory.create(scope = scope, produceFile = { file }),
            accounts::connected,
        )
    }

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
    }

    @After fun tearDown() {
        db.close()
        storeScopes.forEach { it.cancel() }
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

        assertEquals(CommentSyncResult(), sync.sync())
        assertEquals(listOf(null, "next"), cursors)
        db.commentDao().updateStatus(page.type, "first", CommentStatus.REPLIED)
        db.commentDao().updateCategory(page.type, "first", CommentCategory.QUESTION)

        text = "edited"
        assertEquals(CommentSyncResult(), sync.sync())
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
        post(page.type, "456")
        post(page.type, "123_789")
        val key = db.postDao().getByStatus(listOf(PostStatus.PUBLISHED))
            .single { it.remotePostId == "456" }.idempotencyKey
        bindingIds.remove(key)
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
        assertEquals(CommentSyncResult(), sync.sync())
        assertTrue(db.commentDao().observe().first().isEmpty())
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
        val background = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { sync.sync() }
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
    fun organizationReadPermissionDoesNotAuthorizeMemberPost() = runTest {
        accounts.connect(member)
        accounts.tokens[member] = OAuthToken(member.accountId, null, scope = "r_organization_social_feed")
        post(member.type, "urn:li:share:2")
        assertEquals(CommentSyncResult(handedOff = true),
            repository { _, _, _, _ -> error("Wrong read scope for Member") }.sync())
    }

    @Test
    fun enqueuePublishAndRestartSyncUseOnlyTheOriginalLinkedInAccount() = runTest {
        accounts.connect(member)
        val firstBindings = bindings()
        val queue = queue(firstBindings)
        db.draftDao().upsert(DraftEntity("draft", "topic", member.type, "Approved", null, null, true, 0))
        val id = (queue.enqueue("draft") as EnqueueResult.Queued).postId
        val queued = db.postDao().getById(id)!!
        UUID.fromString(queued.idempotencyKey)
        assertEquals(member.accountId, firstBindings.accountId(queued.idempotencyKey))
        assertEquals(1, queue.processQueue().published)
        assertEquals(PostStatus.PUBLISHED, db.postDao().getById(id)!!.status)

        // Đọc lại metadata từ đĩa sau khi kho trước đã dừng; thêm tài khoản thứ hai không đổi chủ bài.
        storeScopes.single().coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
        val restarted = bindings()
        accounts.connect(account(ChannelType.LINKEDIN, "other"))
        assertTrue(queue.enqueue("draft") is EnqueueResult.AlreadyPublished)
        val tokens = mutableListOf<String>()
        val sync = CommentSyncRepository(db.postDao(), db.commentDao(), accounts, restarted::accountId) { channel, post, token, _ ->
            tokens += token
            RemoteCommentPage(listOf(remote("synced", channel, post)), null)
        }
        assertEquals(CommentSyncResult(), sync.sync())
        assertEquals(listOf(member.accountId), tokens)
        assertEquals("synced", db.commentDao().observe().first().single().id)
        accounts.tokens.remove(member)
        assertEquals(CommentSyncResult(handedOff = true), sync.sync())
        assertEquals(listOf(member.accountId), tokens)
    }

    @Test
    fun replacingDestinationBeforePublishNeverCallsClient() = runTest {
        accounts.connect(member)
        val bindings = bindings()
        var publishes = 0
        val queue = queue(bindings) { publishes++ }
        db.draftDao().upsert(DraftEntity("draft", "topic", member.type, "Approved", null, null, true, 0))
        val id = (queue.enqueue("draft") as EnqueueResult.Queued).postId
        accounts.tokens.clear()
        accounts.connect(account(ChannelType.LINKEDIN, "replacement"))
        assertEquals(EnqueueResult.AlreadyActive(id, PostStatus.QUEUED), queue.enqueue("draft"))
        assertEquals(1, queue.processQueue().failed)
        assertEquals(0, publishes)
        assertEquals("linkedin_destination_unavailable", db.postDao().getById(id)!!.errorMessage)
    }

    @Test
    fun ambiguousEnqueueDoesNotCreatePostOrScheduleWorker() = runTest {
        accounts.connect(member)
        accounts.connect(account(ChannelType.LINKEDIN, "other"))
        assertRejectedEnqueue()
    }

    @Test
    fun missingMemberDoesNotCreatePostOrScheduleWorker() = runTest {
        accounts.connect(page)
        assertRejectedEnqueue()
    }

    @Test
    fun organizationOnlyDoesNotCreatePostOrScheduleWorker() = runTest {
        accounts.connect(account(ChannelType.LINKEDIN, "urn:li:organization:42"))
        assertRejectedEnqueue()
    }

    @Test
    fun disconnectedMemberDoesNotCreatePostOrScheduleWorker() = runTest {
        accounts.connect(member.copy(status = ConnectionStatus.DISCONNECTED))
        assertRejectedEnqueue()
    }

    private suspend fun assertRejectedEnqueue() {
        var schedules = 0
        var publishes = 0
        val queue = queue(bindings(), scheduled = { schedules++ }) { publishes++ }
        db.draftDao().upsert(DraftEntity("draft", "topic", member.type, "Approved", null, null, true, 0))
        assertEquals(EnqueueResult.DestinationRequired, queue.enqueue("draft"))
        assertTrue(db.postDao().getByDraft("draft").isEmpty())
        assertEquals(0, schedules)
        assertEquals(0, queue.processQueue().failed)
        assertEquals(0, publishes)
    }

    @Test
    fun bindingReadFailureRetriesOnlyFailedPostAndStillSavesFacebookAndOtherLinkedInPosts() = runTest {
        // Thử cả hai thứ tự tài khoản để lỗi LinkedIn không phụ thuộc thứ tự Facebook.
        for (facebookFirst in listOf(false, true)) {
            accounts.tokens.clear()
            (if (facebookFirst) listOf(page, member) else listOf(member, page)).forEach(accounts::connect)
            post(member.type, "urn:li:share:1")
            post(page.type, "123_1")
            post(member.type, "urn:li:share:2")
            val brokenKey = db.postDao().getByStatus(listOf(PostStatus.PUBLISHED))
                .single { it.remotePostId == "urn:li:share:1" }.idempotencyKey
            val fetched = mutableListOf<String>()
            val sync = CommentSyncRepository(db.postDao(), db.commentDao(), accounts, { _, key ->
                if (key == brokenKey) throw IOException("Storage unavailable")
                bindingIds[key]
            }) { channel, post, _, _ ->
                fetched += post
                RemoteCommentPage(listOf(remote("saved-$post", channel, post)), null)
            }
            assertEquals(CommentSyncResult(hasFailures = true, shouldRetry = true), sync.sync())
            assertEquals(setOf("123_1", "urn:li:share:2"), fetched.toSet())
            assertEquals(setOf("123_1", "urn:li:share:2"), db.commentDao().observe().first().map { it.remotePostId }.toSet())
        }
    }

    @Test
    fun bindingStoreUnavailableStillFetchesFacebookPageQualifiedPosts() = runTest {
        accounts.connect(member)
        accounts.connect(page)
        post(member.type, "urn:li:share:2")
        post(page.type, "123_1")
        val fetched = mutableListOf<String>()
        val sync = CommentSyncRepository(db.postDao(), db.commentDao(), accounts,
            { _, _ -> throw IOException("Store unavailable") },
        ) { channel, remoteId, _, _ ->
            assertEquals(ChannelType.FACEBOOK, channel)
            fetched += remoteId
            RemoteCommentPage(listOf(remote("saved-facebook", channel, remoteId)), null)
        }
        assertEquals(CommentSyncResult(hasFailures = true, shouldRetry = true), sync.sync())
        assertEquals(listOf("123_1"), fetched)
        assertEquals("saved-facebook", db.commentDao().observe().first().single().id)
    }

    @Test
    fun bindingCancellationIsPropagatedAndNextSyncCanRun() = runTest {
        accounts.connect(member)
        post(member.type, "urn:li:share:2")
        val cancelled = kotlinx.coroutines.CancellationException("Cancelled")
        var cancel = true
        val sync = CommentSyncRepository(db.postDao(), db.commentDao(), accounts, { _, key ->
            if (cancel) throw cancelled
            bindingIds[key]
        }) { _, _, _, _ -> RemoteCommentPage(emptyList(), null) }
        try {
            sync.sync()
            error("Cancellation must propagate")
        } catch (e: kotlinx.coroutines.CancellationException) {
            assertTrue(e === cancelled)
        }
        cancel = false
        assertEquals(CommentSyncResult(), sync.sync())
    }

    private fun queue(bindings: LinkedInPublishBindings, scheduled: () -> Unit = {}, published: () -> Unit = {}) = PublishQueueRepository(
        db, db.postDao(), db.draftDao(),
        setOf(object : SocialChannelClient by FakeSocialChannelClient(ChannelType.LINKEDIN, 0) {
            override suspend fun publish(draft: Draft, idempotencyKey: String): PublishResult {
                published()
                return PublishResult.Success("urn:li:share:2", "https://www.linkedin.com/feed/update/urn:li:share:2")
            }
        }),
        object : PublishScheduler {
            override fun schedule() = scheduled()
            override fun scheduleStaleCheck(delayMillis: Long) = Unit
        },
        keyFactory = object : PublishKeyFactory {
            override suspend fun create(channel: ChannelType): String? {
                val account = bindings.selectedAccountId() ?: return null
                return UUID.randomUUID().toString().also { bindings.capture(it, account) }
            }
            override suspend fun isCurrent(channel: ChannelType, key: String) = bindings.isCurrent(key)
        },
        clock = { 1000L },
    )

    @Test
    fun unboundLegacyPostRequiresHandoff() = runTest {
        accounts.connect(member)
        db.postDao().insertIfAbsent(PostEntity("old", null, member.type, PostStatus.PUBLISHED,
            UUID.randomUUID().toString(), "urn:li:share:2", null, null, 0, 0, 0))
        assertEquals(CommentSyncResult(handedOff = true),
            repository { _, _, _, _ -> error("Unknown destination") }.sync())
    }

    @Test
    fun linkedInRoleDeniedHandsOffWithoutRetry() = runTest {
        accounts.connect(member)
        post(member.type, "urn:li:share:2")
        val result = repository { _, _, _, _ -> throw CommentApiException(false, 403) }.sync()
        assertEquals(CommentSyncResult(handedOff = true), result)
    }

    private fun repository(fetch: suspend (ChannelType, String, String, String?) -> RemoteCommentPage) =
        CommentSyncRepository(db.postDao(), db.commentDao(), accounts, { _, key -> bindingIds[key] }, fetch)

    private suspend fun post(channel: ChannelType, remoteId: String?, status: PostStatus = PostStatus.PUBLISHED) {
        val id = "$channel-$remoteId"
        val accountId = if (channel == ChannelType.LINKEDIN) member.accountId else page.accountId
        val key = UUID.randomUUID().toString()
        bindingIds[key] = accountId
        db.postDao().insertIfAbsent(PostEntity(id, null, channel, status, key, remoteId, null, null, 0, 0, 0))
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
