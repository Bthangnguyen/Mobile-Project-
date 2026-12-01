package com.lttbdd.socialagent.data.ai

import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.ChatChunk
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.CommentCategory
import com.lttbdd.socialagent.core.model.Draft
import com.lttbdd.socialagent.core.model.LlmTask
import com.lttbdd.socialagent.core.model.RewriteInstruction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class LlmParagraphRewriterTest {

    private val sampleDraft = Draft(
        id = "draft-1",
        topicId = "topic-1",
        channel = ChannelType.LINKEDIN,
        text = "Đoạn mở đầu cũ.\n\nĐoạn thân bài giải thích chi tiết.",
        approved = false,
    )

    @Test
    fun `rewrite sends WRITE_POST request and cleans fenced output for every instruction`() = runTest {
        val capturedRequests = mutableListOf<ChatRequest>()
        val fakeLlm = FakeLlmClient { request ->
            capturedRequests.add(request)
            flow {
                emit(ChatChunk("```text\nĐoạn đã viết lại gọn gàng hơn.\n```"))
            }
        }
        val rewriter = LlmParagraphRewriter(fakeLlm)

        RewriteInstruction.entries.forEach { instruction ->
            val result = rewriter.rewrite(sampleDraft, "Đoạn mở đầu cũ.", instruction)
            assertEquals("Đoạn đã viết lại gọn gàng hơn.", result)
        }

        assertEquals(RewriteInstruction.entries.size, capturedRequests.size)
        assertTrue(capturedRequests.all { it.task == LlmTask.WRITE_POST })
        assertTrue(capturedRequests.all { req -> req.messages.any { it.content.contains("Đoạn mở đầu cũ.") } })
    }

    @Test
    fun `rewrite throws EMPTY_RESPONSE when target paragraph is blank`() = runTest {
        var llmCalled = false
        val fakeLlm = FakeLlmClient {
            llmCalled = true
            flow { emit(ChatChunk("ignored")) }
        }
        val rewriter = LlmParagraphRewriter(fakeLlm)

        try {
            rewriter.rewrite(sampleDraft, "   ", RewriteInstruction.SHORTER)
            fail("Expected LlmException(EMPTY_RESPONSE)")
        } catch (e: LlmException) {
            assertEquals(LlmFailure.EMPTY_RESPONSE, e.failure)
        }
        assertEquals(false, llmCalled)
    }

    @Test
    fun `rewrite throws EMPTY_RESPONSE when LLM returns blank output`() = runTest {
        val fakeLlm = FakeLlmClient {
            flow { emit(ChatChunk("   \n  ")) }
        }
        val rewriter = LlmParagraphRewriter(fakeLlm)

        try {
            rewriter.rewrite(sampleDraft, "Đoạn mở đầu cũ.", RewriteInstruction.NEW_HOOK)
            fail("Expected LlmException(EMPTY_RESPONSE)")
        } catch (e: LlmException) {
            assertEquals(LlmFailure.EMPTY_RESPONSE, e.failure)
        }
    }

    @Test
    fun `rewrite propagates LlmException from client`() = runTest {
        val fakeLlm = FakeLlmClient {
            flow { throw LlmException(LlmFailure.MISSING_API_KEY) }
        }
        val rewriter = LlmParagraphRewriter(fakeLlm)

        try {
            rewriter.rewrite(sampleDraft, "Đoạn mở đầu cũ.", RewriteInstruction.MORE_FORMAL)
            fail("Expected LlmException(MISSING_API_KEY)")
        } catch (e: LlmException) {
            assertEquals(LlmFailure.MISSING_API_KEY, e.failure)
        }
    }

    private class FakeLlmClient(
        private val onStreamChat: (ChatRequest) -> Flow<ChatChunk>,
    ) : LlmClient {
        override fun streamChat(request: ChatRequest): Flow<ChatChunk> = onStreamChat(request)
        override suspend fun classifyComment(comment: Comment): CommentCategory = CommentCategory.entries.first()
        override suspend fun draftReply(comment: Comment, postText: String): String = ""
    }
}
