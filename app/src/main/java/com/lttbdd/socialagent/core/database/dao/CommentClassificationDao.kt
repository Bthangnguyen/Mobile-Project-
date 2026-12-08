package com.lttbdd.socialagent.core.database.dao

import androidx.room.Dao
import androidx.room.Query
import com.lttbdd.socialagent.core.database.entity.CommentEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.CommentCategory

/** Khóa của một bình luận. ID có thể trùng nhau giữa hai kênh nên luôn đi kèm kênh. */
data class CommentKey(val channel: ChannelType, val id: String)

/**
 * Truy vấn riêng cho bước AI phân loại bình luận (F6, Issue #43).
 *
 * Tách khỏi [CommentDao] để các bản giả của [CommentDao] trong test của tính năng khác không phải
 * cài thêm hàm. Chỉ đọc/ghi cột `category`; không động tới `status` (trạng thái xử lý).
 */
@Dao
interface CommentClassificationDao {

    /** Bình luận chưa có nhãn, mới nhất trước để phần đầu hộp thư có nhãn sớm nhất. */
    @Query("SELECT channel, id FROM comments WHERE category IS NULL ORDER BY createdAtMillis DESC, channel, id")
    suspend fun unclassifiedKeys(): List<CommentKey>

    /** Trả null nếu bình luận đã có nhãn hoặc đã bị xóa (ví dụ ngắt kết nối kênh) trong lúc chờ. */
    @Query("SELECT * FROM comments WHERE channel = :channel AND id = :id AND category IS NULL")
    suspend fun findUnclassified(channel: ChannelType, id: String): CommentEntity?

    /**
     * Lưu nhãn khi bình luận vẫn chưa có nhãn và nội dung chưa đổi so với lúc gửi cho AI.
     * Nếu người viết đã sửa bình luận trong lúc chờ, nhãn cũ bị bỏ để lượt sau phân loại lại nội dung mới.
     *
     * @return số dòng được cập nhật (0 hoặc 1).
     */
    @Query(
        """
        UPDATE comments SET category = :category
        WHERE channel = :channel AND id = :id AND category IS NULL AND text = :text
        """,
    )
    suspend fun saveCategoryIfUnchanged(channel: ChannelType, id: String, text: String, category: CommentCategory): Int
}
