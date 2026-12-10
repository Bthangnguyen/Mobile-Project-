package com.lttbdd.socialagent.di

import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.core.model.ChatChunk
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.data.ai.LlmException
import com.lttbdd.socialagent.data.ai.LlmFailure
import com.lttbdd.socialagent.data.comments.CommentReplyException
import com.lttbdd.socialagent.data.comments.ReplyFailure
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/** DI chuyển lỗi mảng AI sang mã F6; không đẩy exception/body/key thô lên UI và không đổi core/. */
internal class CommentReplyLlmAdapter(
    private val delegate: LlmClient,
    private val isDemo: suspend () -> Boolean,
) : LlmClient by delegate {
    override fun streamChat(request: ChatRequest): Flow<ChatChunk> = flow {
        val demo = try { isDemo() } catch (e: CancellationException) { throw e } catch (_: Exception) {
            throw CommentReplyException(ReplyFailure.AI_CONFIGURATION)
        }
        if (demo) throw CommentReplyException(ReplyFailure.AI_DEMO)
        emitAll(delegate.streamChat(request))
    }.catch { error ->
        when (error) {
            is CancellationException -> throw error
            is LlmException -> throw CommentReplyException(map(error.failure))
            is IOException -> throw CommentReplyException(ReplyFailure.AI_NETWORK)
            else -> throw error
        }
    }

    private fun map(failure: LlmFailure): ReplyFailure = when (failure) {
        LlmFailure.MISSING_API_KEY -> ReplyFailure.AI_MISSING_KEY
        LlmFailure.MISSING_CONFIGURATION,
        LlmFailure.UNSUPPORTED_PROVIDER, LlmFailure.UNSUPPORTED_TASK, LlmFailure.INVALID_REQUEST -> ReplyFailure.AI_CONFIGURATION
        LlmFailure.AUTHENTICATION -> ReplyFailure.AI_AUTHENTICATION
        LlmFailure.PERMISSION -> ReplyFailure.AI_PERMISSION
        LlmFailure.RATE_LIMIT -> ReplyFailure.AI_RATE_LIMIT
        LlmFailure.TIMEOUT -> ReplyFailure.AI_TIMEOUT
        LlmFailure.NETWORK -> ReplyFailure.AI_NETWORK
        LlmFailure.CONTENT_BLOCKED -> ReplyFailure.AI_CONTENT_BLOCKED
        LlmFailure.BUDGET_DAILY_EXCEEDED -> ReplyFailure.AI_BUDGET_DAILY
        LlmFailure.BUDGET_MONTHLY_EXCEEDED -> ReplyFailure.AI_BUDGET_MONTHLY
        LlmFailure.BUDGET_EXCEEDED -> ReplyFailure.AI_BUDGET
        LlmFailure.BUDGET_UNAVAILABLE -> ReplyFailure.AI_BUDGET_UNAVAILABLE
        else -> ReplyFailure.AI
    }
}
