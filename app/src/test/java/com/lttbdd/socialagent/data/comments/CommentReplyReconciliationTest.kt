package com.lttbdd.socialagent.data.comments

import com.lttbdd.socialagent.core.database.dao.CommentDao
import com.lttbdd.socialagent.core.database.dao.CommentPostPreview
import com.lttbdd.socialagent.core.database.entity.CommentEntity
import com.lttbdd.socialagent.core.database.toEntity
import com.lttbdd.socialagent.core.model.*
import com.lttbdd.socialagent.core.social.SocialChannelClient
import com.lttbdd.socialagent.data.comments.autoreply.*
import com.lttbdd.socialagent.data.fake.FakeLlmClient
import com.lttbdd.socialagent.data.fake.FakeSocialChannelClient
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CommentReplyReconciliationTest {
    private val comment = sampleComment
    private val store = MemoryAutoReplyStore()
    private val dao = FakeComments(comment)
    private var failure: Exception? = null
    private var gate: CompletableDeferred<Unit>? = null
    private val calls = mutableListOf<String>()
    private val gateway = object : CommentReplyGateway, AutomaticCommentReplyGateway {
        override suspend fun delivery(comment: Comment) = ReplyDelivery.API
        override suspend fun postText(comment: Comment) = "Original post"
        override suspend fun accountId(comment: Comment) = "123"
        override fun clientFor(comment: Comment): SocialChannelClient = error("Must use guarded client")
        override fun clientForAutomatic(comment: Comment, accountId: String, beforeSend: suspend () -> Unit): SocialChannelClient =
            object : SocialChannelClient by FakeSocialChannelClient(comment.channel) {
                override suspend fun reply(commentId: String, text: String) {
                    beforeSend()
                    calls += text
                    gate?.await()
                    failure?.let { throw it }
                }
            }
    }
    private fun repository() = CommentReplyRepository(dao, FakeLlmClient(), gateway, store)
    private suspend fun unknown() {
        check(store.claim(sampleConfig, comment, 100))
        check(store.beginSend(sampleConfig, comment))
    }

    @Test fun api401AfterReceiptKeepsPersistentUnknown() = runTest { assertApiFailure(ReplyFailure.ACCOUNT) }
    @Test fun api403AfterReceiptKeepsPersistentUnknown() = runTest { assertApiFailure(ReplyFailure.PERMISSION) }

    private suspend fun assertApiFailure(reason: ReplyFailure) {
        val repo = repository()
        failure = CommentReplyException(reason)
        val error = runCatching { repo.send(comment, "Draft") }.exceptionOrNull()
        assertEquals(reason, (error as CommentReplyException).failure)
        assertEquals(AutoReplyOutcome.UNKNOWN, repo.pendingReview(comment)!!.outcome)
        assertEquals(AutoReplyOutcome.UNKNOWN, repository().pendingReview(comment)!!.outcome)
        failure = null
        assertTrue(runCatching { repository().send(comment, "Duplicate") }.isFailure)
        assertEquals(listOf("Draft"), calls)
    }

    @Test fun confirmNotSentNeverSendsAndRequiresAnExplicitManualSend() = runTest {
        unknown()
        val repo = repository()
        val review = repo.pendingReview(comment)!!
        assertNull(repo.resolveReview(comment, review, false))
        assertTrue(calls.isEmpty())
        assertNull(repository().pendingReview(comment))
        assertFalse(store.claim(sampleConfig, comment, 300))
        assertEquals(ReplySent.SAVED, repo.send(comment, "User edited text"))
        assertEquals(listOf("User edited text"), calls)
        assertEquals(CommentStatus.REPLIED, repo.find(comment.channel, comment.id)!!.status)
    }

    @Test fun confirmSentUpdatesInboxWithoutHttpAndRemainsLockedAfterReopen() = runTest {
        unknown()
        val repo = repository()
        assertEquals(ReplySent.SAVED, repo.resolveReview(comment, repo.pendingReview(comment)!!, true))
        assertTrue(calls.isEmpty())
        assertEquals(CommentStatus.REPLIED, repository().find(comment.channel, comment.id)!!.status)
        assertTrue(runCatching { repository().send(comment, "Duplicate") }.isFailure)
        assertTrue(calls.isEmpty())
    }

    @Test fun secondManualTimeoutNeedsNewReviewAndRejectsOldConfirmation() = runTest {
        unknown()
        val repo = repository()
        val old = repo.pendingReview(comment)!!
        repo.resolveReview(comment, old, false)
        failure = IOException("timeout")
        assertTrue(runCatching { repo.send(comment, "Manual") }.isFailure)
        val current = repository().pendingReview(comment)!!
        assertTrue(current.atMillis > old.atMillis)
        assertTrue(runCatching { repo.resolveReview(comment, old, false) }.isFailure)
        assertTrue(runCatching { repo.send(comment, "Duplicate") }.isFailure)
        assertEquals(listOf("Manual"), calls)
    }

    @Test fun confirmationWaitsForActiveSendAndCannotReleaseKnownSuccess() = runTest {
        check(store.claim(sampleConfig, comment, 100))
        gate = CompletableDeferred()
        val repo = repository()
        val sending = async { repo.sendAutomatic(comment, "123", "Automatic") {
            check(store.beginSend(sampleConfig, comment))
        } }
        runCurrent()
        val expected = repo.pendingReview(comment)!!
        val resolving = async { runCatching { repo.resolveReview(comment, expected, false) } }
        runCurrent()
        assertFalse(resolving.isCompleted)
        gate!!.complete(Unit)
        assertEquals(ReplySent.SAVED, sending.await())
        assertTrue(resolving.await().isFailure)
        assertEquals(listOf("Automatic"), calls)
        assertEquals(CommentStatus.REPLIED, repo.find(comment.channel, comment.id)!!.status)
    }

    @Test fun knownSuccessWithFailedInboxSaveCanOnlyBeConfirmedAsSent() = runTest {
        val repo = repository()
        dao.failStatus = true
        assertEquals(ReplySent.STATUS_PENDING, repo.send(comment, "Manual"))
        val expected = repo.pendingReview(comment)!!
        assertEquals(AutoReplyOutcome.REPLIED, expected.outcome)
        assertTrue(runCatching { repo.resolveReview(comment, expected, false) }.isFailure)
        dao.failStatus = false
        assertEquals(ReplySent.SAVED, repo.resolveReview(comment, expected, true))
        assertEquals(listOf("Manual"), calls)
        assertEquals(CommentStatus.REPLIED, repo.find(comment.channel, comment.id)!!.status)
    }

    private class FakeComments(comment: Comment) : CommentDao() {
        private val rows = MutableStateFlow(listOf(comment.toEntity()))
        var failStatus = false
        override fun observe(channel: ChannelType?, remotePostId: String?, status: CommentStatus?) = rows
        override fun observePageAfter(channel: ChannelType?, remotePostId: String?, status: CommentStatus?, limit: Int,
            afterCreatedAtMillis: Long?, afterChannel: ChannelType?, afterId: String?) = rows
        override fun observePostPreviews(channel: ChannelType?, published: PostStatus): Flow<List<CommentPostPreview>> = MutableStateFlow(emptyList())
        override suspend fun upsertAll(comments: List<CommentEntity>) { rows.value = comments }
        override suspend fun updateStatus(channel: ChannelType, id: String, status: CommentStatus) {
            if (failStatus) throw IOException("local save failed")
            rows.value = rows.value.map { if (it.channel == channel && it.id == id) it.copy(status = status) else it }
        }
        override suspend fun updateCategory(channel: ChannelType, id: String, category: CommentCategory) = Unit
        override suspend fun insertIgnoringExisting(comments: List<CommentEntity>) = Unit
        override suspend fun updateContent(channel: ChannelType, id: String, authorName: String, text: String) = Unit
        override suspend fun deleteByChannel(channel: ChannelType) { rows.value = rows.value.filterNot { it.channel == channel } }
    }
}
