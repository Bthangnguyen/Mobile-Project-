package com.lttbdd.socialagent.data.ai

import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.core.model.ChatChunk
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.CommentCategory
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/**
 * Cổng kiểm tra trần ngân sách cho client LLM. Khai báo ở `data/ai` (giống [LlmUsageRecorder]) để `data/ai`
 * không phụ thuộc `data/usage`; DI nối với `BudgetGuard`.
 */
fun interface LlmBudgetGate {
    /** `false` khi đã chạm trần ngày hoặc tháng. */
    suspend fun allowsPaidCall(): Boolean
}

/**
 * Chặn lệnh gọi LLM tốn phí khi đã chạm trần ngân sách (#71).
 *
 * - Kiểm tra **trước** mỗi lệnh gọi; đã chạm trần thì ném [LlmFailure.BUDGET_EXCEEDED] và không gửi request.
 * - Lệnh đang chạy không bị cắt giữa chừng: kiểm tra chỉ chạy một lần lúc bắt đầu.
 * - Không tự thử lại. Agent đổi lỗi thành mã an toàn `LLM_BUDGET_EXCEEDED` ([ChannelFailureReason.fromLlm]).
 * - Đặt bên trong `DemoAwareLlmClient`, nên chế độ Demo (#73, không tốn phí) không bị chặn.
 */
class BudgetLlmClient(
    private val delegate: LlmClient,
    private val gate: LlmBudgetGate,
) : LlmClient {

    override fun streamChat(request: ChatRequest): Flow<ChatChunk> = flow {
        ensureWithinBudget()
        emitAll(delegate.streamChat(request))
    }

    override suspend fun classifyComment(comment: Comment): CommentCategory {
        ensureWithinBudget()
        return delegate.classifyComment(comment)
    }

    override suspend fun draftReply(comment: Comment, postText: String): String {
        ensureWithinBudget()
        return delegate.draftReply(comment, postText)
    }

    private suspend fun ensureWithinBudget() {
        if (!gate.allowsPaidCall()) throw LlmException(LlmFailure.BUDGET_EXCEEDED)
    }
}
