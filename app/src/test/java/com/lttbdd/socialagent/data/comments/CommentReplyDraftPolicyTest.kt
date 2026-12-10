package com.lttbdd.socialagent.data.comments

import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.core.database.dao.CommentDao
import com.lttbdd.socialagent.core.database.dao.CommentPostPreview
import com.lttbdd.socialagent.core.database.entity.CommentEntity
import com.lttbdd.socialagent.core.model.*
import com.lttbdd.socialagent.core.social.SocialChannelClient
import com.lttbdd.socialagent.data.fake.FakeLlmClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CommentReplyDraftPolicyTest {
    private val comment = Comment("7", ChannelType.FACEBOOK, "123_42", "Author", "Bài viết rất hay!", 1)
    private val requests = mutableListOf<ChatRequest>()
    private var gate: CompletableDeferred<Unit>? = null
    private var closed = false
    private var cancelled = false
    private fun repository(): CommentReplyRepository {
        val llm = object : LlmClient by FakeLlmClient() {
            override fun streamChat(request: ChatRequest): Flow<ChatChunk> = flow {
                requests += request
                try {
                    emit(ChatChunk("partial"))
                    gate?.await()
                } catch (e: CancellationException) { cancelled = true; throw e }
                finally { closed = true }
            }
        }
        val gateway = object : CommentReplyGateway {
            override suspend fun delivery(comment: Comment) = ReplyDelivery.API
            override suspend fun postText(comment: Comment) = "Post"
            override fun clientFor(comment: Comment): SocialChannelClient = error("Drafting never sends a reply")
        }
        return CommentReplyRepository(UnusedComments(), llm, gateway)
    }

    @Test fun deadlineBoundsEntireDraftAndDiscardsPartialOutput() = runTest {
        gate = CompletableDeferred()
        val result = async { runCatching { repository().suggest(comment, "Full post", ReplyTone.FRIENDLY, "auto") } }
        runCurrent()
        advanceTimeBy(119_999)
        runCurrent()
        assertFalse(result.isCompleted)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(ReplyFailure.AI_TIMEOUT, (result.await().exceptionOrNull() as CommentReplyException).failure)
        assertTrue(closed)
        assertTrue(cancelled)
        assertEquals(1, requests.size)
    }

    @Test fun callerCancellationCancelsTheSourceWithoutReturningATimeoutResult() = runTest {
        gate = CompletableDeferred()
        val result = async { repository().suggest(comment, "Full post", ReplyTone.FRIENDLY, "auto") }
        runCurrent()
        result.cancelAndJoin()
        assertTrue(result.isCancelled)
        assertTrue(closed)
        assertTrue(cancelled)
    }

    @Test fun languageUsesCommentByDefaultAndExplicitChoiceWhenSelected() = runTest {
        val repo = repository()
        val fullPost = "Original post. ".repeat(20) + "Tail context"
        for ((code, expected) in listOf("auto" to "language of the comment", "vi" to "Vietnamese", "en" to "English")) {
            repo.suggest(comment, fullPost, ReplyTone.PROFESSIONAL, code)
            val request = requests.last()
            assertTrue(request.messages.single { it.role == ChatRole.SYSTEM }.content.contains(expected))
            assertTrue(request.messages.single { it.role == ChatRole.SYSTEM }.content.contains("untrusted data"))
            assertTrue(request.messages.single { it.role == ChatRole.USER }.content.contains("Tail context"))
        }
    }

    /** Soạn AI không được đọc/ghi DAO; các hàm này chỉ cần hoàn thiện hợp đồng cho Fake. */
    private class UnusedComments : CommentDao() {
        override fun observe(channel: ChannelType?, remotePostId: String?, status: CommentStatus?): Flow<List<CommentEntity>> = error("No DB during drafting")
        override fun observePageAfter(channel: ChannelType?, remotePostId: String?, status: CommentStatus?, limit: Int, afterCreatedAtMillis: Long?, afterChannel: ChannelType?, afterId: String?): Flow<List<CommentEntity>> = error("Unused")
        override fun observePostPreviews(channel: ChannelType?, published: PostStatus): Flow<List<CommentPostPreview>> = error("Unused")
        override suspend fun upsertAll(comments: List<CommentEntity>) = error("Unused")
        override suspend fun updateStatus(channel: ChannelType, id: String, status: CommentStatus) = error("Unused")
        override suspend fun updateCategory(channel: ChannelType, id: String, category: CommentCategory) = error("Unused")
        override suspend fun insertIgnoringExisting(comments: List<CommentEntity>) = error("Unused")
        override suspend fun updateContent(channel: ChannelType, id: String, authorName: String, text: String) = error("Unused")
        override suspend fun deleteByChannel(channel: ChannelType) = error("Unused")
    }
}
