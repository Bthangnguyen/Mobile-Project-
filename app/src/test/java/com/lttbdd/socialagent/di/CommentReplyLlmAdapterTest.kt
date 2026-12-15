package com.lttbdd.socialagent.di

import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.core.model.LlmTask
import com.lttbdd.socialagent.data.ai.LlmException
import com.lttbdd.socialagent.data.ai.LlmFailure
import com.lttbdd.socialagent.data.comments.CommentReplyException
import com.lttbdd.socialagent.data.comments.ReplyFailure
import com.lttbdd.socialagent.data.fake.FakeLlmClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class CommentReplyLlmAdapterTest {
    private val request = ChatRequest(LlmTask.WRITE_POST, emptyList())

    @Test fun mapsKnownFailuresToSafeCommentMessages() = runTest {
        val cases = listOf(
            LlmFailure.MISSING_API_KEY to ReplyFailure.AI_MISSING_KEY,
            LlmFailure.MISSING_CONFIGURATION to ReplyFailure.AI_CONFIGURATION,
            LlmFailure.UNSUPPORTED_PROVIDER to ReplyFailure.AI_CONFIGURATION,
            LlmFailure.AUTHENTICATION to ReplyFailure.AI_AUTHENTICATION,
            LlmFailure.PERMISSION to ReplyFailure.AI_PERMISSION,
            LlmFailure.RATE_LIMIT to ReplyFailure.AI_RATE_LIMIT,
            LlmFailure.TIMEOUT to ReplyFailure.AI_TIMEOUT,
            LlmFailure.NETWORK to ReplyFailure.AI_NETWORK,
            LlmFailure.CONTENT_BLOCKED to ReplyFailure.AI_CONTENT_BLOCKED,
            LlmFailure.BUDGET_EXCEEDED to ReplyFailure.AI_BUDGET,
            LlmFailure.BUDGET_DAILY_EXCEEDED to ReplyFailure.AI_BUDGET_DAILY,
            LlmFailure.BUDGET_MONTHLY_EXCEEDED to ReplyFailure.AI_BUDGET_MONTHLY,
            LlmFailure.BUDGET_UNAVAILABLE to ReplyFailure.AI_BUDGET_UNAVAILABLE,
            LlmFailure.UNCLASSIFIED to ReplyFailure.AI,
        )
        for ((failure, expected) in cases) {
            val source = object : LlmClient by FakeLlmClient() {
                override fun streamChat(request: ChatRequest) = flow<com.lttbdd.socialagent.core.model.ChatChunk> {
                    throw LlmException(failure)
                }
            }
            val error = runCatching { CommentReplyLlmAdapter(source) { false }.streamChat(request).toList() }.exceptionOrNull()
            assertEquals(expected, (error as CommentReplyException).failure)
            assertEquals(expected.name, error.message)
            assertNull(error.cause)
        }
    }

    @Test fun distinguishes401AuthenticationFrom403Permission() = runTest {
        for ((status, failure, expected) in listOf(
            Triple(401, LlmFailure.AUTHENTICATION, ReplyFailure.AI_AUTHENTICATION),
            Triple(403, LlmFailure.PERMISSION, ReplyFailure.AI_PERMISSION),
        )) {
            val source = object : LlmClient by FakeLlmClient() {
                override fun streamChat(request: ChatRequest) = flow<com.lttbdd.socialagent.core.model.ChatChunk> {
                    throw LlmException(failure, status)
                }
            }
            val error = runCatching { CommentReplyLlmAdapter(source) { false }.streamChat(request).toList() }.exceptionOrNull()
            assertEquals(expected, (error as CommentReplyException).failure)
            assertNull(error.cause)
        }
    }

    @Test fun demoDoesNotCallTheLlmOrProduceARealReplyDraft() = runTest {
        val source = object : LlmClient by FakeLlmClient() {
            override fun streamChat(request: ChatRequest) = error("Demo must not call the delegate")
        }
        val error = runCatching { CommentReplyLlmAdapter(source) { true }.streamChat(request).toList() }.exceptionOrNull()
        assertEquals(ReplyFailure.AI_DEMO, (error as CommentReplyException).failure)
    }

    @Test fun cancellationIsNotConvertedToAnAiFailure() = runTest {
        val cancellation = CancellationException("fixture")
        val source = object : LlmClient by FakeLlmClient() {
            override fun streamChat(request: ChatRequest) = flow<com.lttbdd.socialagent.core.model.ChatChunk> { throw cancellation }
        }
        assertSame(cancellation, runCatching { CommentReplyLlmAdapter(source) { false }.streamChat(request).toList() }.exceptionOrNull())
    }
}
