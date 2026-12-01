package com.lttbdd.socialagent.data.ai

import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.ChatChunk
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.CommentCategory
import com.lttbdd.socialagent.feature.agent.AgentErrorMapper
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class BudgetLlmClientTest {
    private val delegate = CountingLlmClient()
    private var decision = LlmBudgetDecision.ALLOWED
    private var gateChecks = 0
    private val client = BudgetLlmClient(delegate) {
        gateChecks++
        decision
    }

    @Test
    fun `within budget passes every call through`() = runTest {
        assertEquals(listOf("a", "b"), client.streamChat(chatRequest()).toList().map { it.delta })
        assertEquals(CommentCategory.PRAISE, client.classifyComment(comment))
        assertEquals("reply", client.draftReply(comment, "post"))

        assertEquals(1, delegate.streams)
        assertEquals(1, delegate.classifies)
        assertEquals(1, delegate.drafts)
    }

    @Test
    fun `over daily budget blocks before any request is sent`() = runTest {
        decision = LlmBudgetDecision.DAILY_EXCEEDED

        expectFailure(LlmFailure.BUDGET_DAILY_EXCEEDED) { client.streamChat(chatRequest()).toList() }
        expectFailure(LlmFailure.BUDGET_DAILY_EXCEEDED) { client.classifyComment(comment) }
        expectFailure(LlmFailure.BUDGET_DAILY_EXCEEDED) { client.draftReply(comment, "post") }

        assertEquals(0, delegate.streams)
        assertEquals(0, delegate.classifies)
        assertEquals(0, delegate.drafts)
    }

    @Test
    fun `over monthly budget and unavailable budget map to distinct failures`() = runTest {
        decision = LlmBudgetDecision.MONTHLY_EXCEEDED
        expectFailure(LlmFailure.BUDGET_MONTHLY_EXCEEDED) { client.streamChat(chatRequest()).toList() }

        decision = LlmBudgetDecision.UNAVAILABLE
        expectFailure(LlmFailure.BUDGET_UNAVAILABLE) { client.streamChat(chatRequest()).toList() }

        assertEquals(0, delegate.streams)
    }

    @Test
    fun `stream already running is not cut off when the cap is reached mid-stream`() = runTest {
        val received = mutableListOf<String>()
        client.streamChat(chatRequest()).collect {
            received += it.delta
            decision = LlmBudgetDecision.DAILY_EXCEEDED
        }

        assertEquals(listOf("a", "b"), received)
        assertEquals(1, gateChecks)
    }

    @Test
    fun `stream is checked when collected, not when created`() = runTest {
        val stream = client.streamChat(chatRequest())
        decision = LlmBudgetDecision.MONTHLY_EXCEEDED

        expectFailure(LlmFailure.BUDGET_MONTHLY_EXCEEDED) { stream.toList() }
        assertEquals(0, delegate.streams)
    }

    @Test
    fun `blocked call is not retried`() = runTest {
        decision = LlmBudgetDecision.DAILY_EXCEEDED

        expectFailure(LlmFailure.BUDGET_DAILY_EXCEEDED) { client.classifyComment(comment) }

        assertEquals(1, gateChecks)
    }

    @Test
    fun `agent failure codes map to dedicated budget messages`() {
        assertEquals(
            R.string.agent_error_budget_daily_exceeded,
            AgentErrorMapper.toMessageRes(ChannelFailureReason.fromLlm(LlmFailure.BUDGET_DAILY_EXCEEDED)),
        )
        assertEquals(
            R.string.agent_error_budget_monthly_exceeded,
            AgentErrorMapper.toMessageRes(ChannelFailureReason.fromLlm(LlmFailure.BUDGET_MONTHLY_EXCEEDED)),
        )
        assertEquals(
            R.string.agent_error_budget_unavailable,
            AgentErrorMapper.toMessageRes(ChannelFailureReason.fromLlm(LlmFailure.BUDGET_UNAVAILABLE)),
        )
        assertEquals(
            R.string.agent_error_budget_exceeded,
            AgentErrorMapper.toMessageRes(ChannelFailureReason.fromLlm(LlmFailure.BUDGET_EXCEEDED)),
        )
    }

    private val comment = Comment(
        id = "c1",
        channel = ChannelType.FACEBOOK,
        remotePostId = "p1",
        authorName = "An",
        text = "Hay quá",
        createdAtMillis = 0,
    )

    private class CountingLlmClient : LlmClient {
        var streams = 0
        var classifies = 0
        var drafts = 0

        override fun streamChat(request: ChatRequest): Flow<ChatChunk> = flow {
            streams++
            emit(ChatChunk("a"))
            emit(ChatChunk("b"))
        }

        override suspend fun classifyComment(comment: Comment): CommentCategory {
            classifies++
            return CommentCategory.PRAISE
        }

        override suspend fun draftReply(comment: Comment, postText: String): String {
            drafts++
            return "reply"
        }
    }
}
