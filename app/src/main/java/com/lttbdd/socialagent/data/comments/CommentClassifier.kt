package com.lttbdd.socialagent.data.comments

import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.core.database.dao.CommentClassificationDao
import com.lttbdd.socialagent.core.database.dao.CommentKey
import com.lttbdd.socialagent.core.database.toModel
import com.lttbdd.socialagent.data.ai.LlmException
import com.lttbdd.socialagent.data.ai.LlmFailure
import javax.inject.Inject
import kotlinx.coroutines.CancellationException

/** Kết quả một lượt phân loại; [stopped] = true khi dịch vụ AI không khả dụng nên dừng giữa chừng. */
data class CommentClassificationSummary(
    val classified: Int,
    val skipped: Int,
    val stopped: Boolean,
)

/**
 * Phân loại lần lượt các bình luận chưa có nhãn (F6, Issue #43).
 *
 * - Chạy tuần tự để không bắn hàng loạt request cùng lúc lên nhà cung cấp AI.
 * - Lỗi chỉ thuộc về một bình luận (AI trả nhãn sai, nội dung bị chặn…) thì bỏ qua bình luận đó và làm tiếp.
 * - Lỗi cho thấy dịch vụ AI không khả dụng (chưa cấu hình, sai key, hết ngân sách, mất mạng, bị giới hạn tần suất…)
 *   thì dừng cả lượt để không gửi tiếp request chắc chắn thất bại.
 * - Bình luận lỗi vẫn để trống nhãn nên vẫn hiện trong hộp thư và được thử lại ở lượt đồng bộ sau.
 */
class CommentClassifier @Inject constructor(
    private val comments: CommentClassificationDao,
    private val llm: LlmClient,
) {
    suspend fun classifyPending(): CommentClassificationSummary {
        val attempted = HashSet<CommentKey>()
        var classified = 0
        var skipped = 0
        while (true) {
            // Đọc lại sau mỗi vòng để nhận cả bình luận được đồng bộ vào trong lúc worker đang chạy.
            val pending = comments.unclassifiedKeys().filter { attempted.add(it) }
            if (pending.isEmpty()) return CommentClassificationSummary(classified, skipped, stopped = false)
            for ((channel, id) in pending) {
                val row = comments.findUnclassified(channel, id) ?: continue
                val category = try {
                    llm.classifyComment(row.toModel())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e is LlmException && e.failure in PER_COMMENT_FAILURES) {
                        skipped++
                        continue
                    }
                    return CommentClassificationSummary(classified, skipped, stopped = true)
                }
                if (comments.saveCategoryIfUnchanged(channel, id, row.text, category) > 0) classified++
            }
        }
    }

    private companion object {
        /** Lỗi do chính nội dung/phản hồi của một bình luận; các bình luận khác vẫn có thể thành công. */
        val PER_COMMENT_FAILURES = setOf(
            LlmFailure.INVALID_RESPONSE,
            LlmFailure.EMPTY_RESPONSE,
            LlmFailure.INCOMPLETE_RESPONSE,
            LlmFailure.CONTENT_BLOCKED,
        )
    }
}
