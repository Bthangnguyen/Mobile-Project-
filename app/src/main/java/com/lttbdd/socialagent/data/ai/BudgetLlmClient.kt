package com.lttbdd.socialagent.data.ai

import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.core.model.ChatChunk
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.CommentCategory
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/** Quyết định của cổng kiểm tra trần ngân sách (#71), giữ nguyên lý do chặn để UI hiển thị đúng. */
enum class LlmBudgetDecision {
    ALLOWED,
    DAILY_EXCEEDED,
    MONTHLY_EXCEEDED,
    UNAVAILABLE,
}

/**
 * Cổng kiểm tra trần ngân sách cho client LLM. Khai báo ở `data/ai` (giống [LlmUsageRecorder]) để `data/ai`
 * không phụ thuộc `data/usage`; DI nối với `BudgetGuard`.
 */
fun interface LlmBudgetGate {
    suspend fun evaluate(): LlmBudgetDecision
}

/**
 * Chặn lệnh gọi LLM tốn phí khi đã chạm trần ngân sách hoặc chưa xác minh được trần (#71).
 *
 * - Kiểm tra **trước** mỗi lệnh gọi; bị chặn thì ném [LlmFailure.BUDGET_DAILY_EXCEEDED],
 *   [LlmFailure.BUDGET_MONTHLY_EXCEEDED] hoặc [LlmFailure.BUDGET_UNAVAILABLE] và không gửi request.
 * - Lệnh đang chạy không bị cắt giữa chừng: kiểm tra chỉ chạy một lần lúc bắt đầu.
 * - Không tự thử lại. Agent đổi lỗi thành mã an toàn (`ChannelFailureReason.fromLlm`).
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
        when (gate.evaluate()) {
            LlmBudgetDecision.ALLOWED -> Unit
            LlmBudgetDecision.DAILY_EXCEEDED -> throw LlmException(LlmFailure.BUDGET_DAILY_EXCEEDED)
            LlmBudgetDecision.MONTHLY_EXCEEDED -> throw LlmException(LlmFailure.BUDGET_MONTHLY_EXCEEDED)
            LlmBudgetDecision.UNAVAILABLE -> throw LlmException(LlmFailure.BUDGET_UNAVAILABLE)
        }
    }
}
