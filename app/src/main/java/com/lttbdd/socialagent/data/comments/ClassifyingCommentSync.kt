package com.lttbdd.socialagent.data.comments

/**
 * Sau mỗi lượt đồng bộ (kéo để làm mới hoặc nền), đưa bình luận chưa có nhãn vào hàng đợi phân loại (#43).
 *
 * Bọc ngoài [CommentSync] thay vì sửa [CommentSyncRepository] để hộp thư hiện bình luận ngay,
 * không phải chờ AI. Lỗi khi xếp hàng không được làm hỏng kết quả đồng bộ: lượt sau sẽ xếp lại.
 */
internal class ClassifyingCommentSync(
    private val delegate: CommentSync,
    private val scheduleClassification: () -> Unit,
) : CommentSync {

    override suspend fun sync(): CommentSyncResult {
        val result = delegate.sync()
        try {
            scheduleClassification()
        } catch (_: Exception) {
            // Bình luận vẫn hiện ở trạng thái chưa phân loại; lần đồng bộ kế tiếp sẽ xếp lại.
        }
        return result
    }
}
