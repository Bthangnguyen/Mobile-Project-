package com.lttbdd.socialagent.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostStatus
import kotlinx.coroutines.flow.Flow

@Dao
interface PostDao {

    @Query("SELECT * FROM posts ORDER BY updatedAtMillis DESC")
    fun observeAll(): Flow<List<PostEntity>>

    @Query("SELECT * FROM posts WHERE draftId = :draftId ORDER BY createdAtMillis DESC")
    fun observeByDraft(draftId: String): Flow<List<PostEntity>>

    @Query("SELECT * FROM posts WHERE status IN (:statuses) ORDER BY createdAtMillis")
    suspend fun getByStatus(statuses: List<PostStatus>): List<PostEntity>

    @Query("SELECT * FROM posts WHERE idempotencyKey = :idempotencyKey")
    suspend fun getByIdempotencyKey(idempotencyKey: String): PostEntity?

    /**
     * Thêm bài đăng mới; chặn tạo **bản ghi** trùng (chặn đăng trùng thật sự cần thêm `outcomeUnknown`, xem #38).
     * Trả về -1 khi [PostEntity.idempotencyKey] hoặc [PostEntity.id] đã tồn tại. Khi nhận -1, gọi
     * [getByIdempotencyKey] để xác nhận đây đúng là lần bấm đăng cũ trước khi coi là trùng.
     * `IGNORE` không áp dụng cho khoá ngoại: [PostEntity.draftId] trỏ tới bản nháp không tồn tại
     * vẫn ném `SQLiteConstraintException`, nên phải lưu bản nháp trước.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(post: PostEntity): Long

    @Update
    suspend fun update(post: PostEntity)

    /** Giữ bản ghi chống đăng trùng khi yêu cầu đăng đang chạy hoặc chưa rõ kết quả. */
    @Query("DELETE FROM posts WHERE channel = :channel AND status != 'PUBLISHING' AND outcomeUnknown = 0")
    suspend fun deleteByChannel(channel: ChannelType)

    @Query("SELECT * FROM posts WHERE id = :id")
    suspend fun getById(id: String): PostEntity?

    @Query("SELECT * FROM posts WHERE draftId = :draftId ORDER BY createdAtMillis DESC")
    suspend fun getByDraft(draftId: String): List<PostEntity>

    /**
     * Giữ chỗ một bài để đăng (#38): chỉ chuyển [PostStatus.QUEUED] → [PostStatus.PUBLISHING] trong MỘT câu lệnh,
     * ghi `attemptStartedAtMillis` **trước** khi gọi API. Trả về 1 nếu giữ chỗ thành công, 0 nếu bài đã bị
     * worker khác lấy hoặc không còn ở hàng đợi — nhờ vậy hai worker chạy song song không gọi API hai lần.
     * `attemptCount` được cộng trước; repository hoàn lại khi request chắc chắn chưa được gửi.
     * Bài có `nextAttemptAtMillis` còn ở tương lai (kênh yêu cầu chờ theo `Retry-After`, #39) không được giữ chỗ.
     */
    @Query(
        """
        UPDATE posts
        SET status = :publishing, attemptStartedAtMillis = :nowMillis, outcomeUnknown = 0,
            attemptCount = attemptCount + 1, updatedAtMillis = :nowMillis, nextAttemptAtMillis = NULL
        WHERE id = :id AND status = :queued
          AND (nextAttemptAtMillis IS NULL OR nextAttemptAtMillis <= :nowMillis)
          AND NOT EXISTS (SELECT 1 FROM deferred_channel_post_cleanup WHERE postId = :id)
        """,
    )
    suspend fun claimForPublishing(
        id: String,
        nowMillis: Long,
        queued: PostStatus = PostStatus.QUEUED,
        publishing: PostStatus = PostStatus.PUBLISHING,
    ): Int

    /**
     * Bài kẹt ở [PostStatus.PUBLISHING] quá [startedBeforeMillis] mà chưa có `remotePostId` (process bị huỷ giữa
     * chừng, hoặc gọi API xong nhưng ghi DB lỗi) bị đánh dấu `outcomeUnknown`: không biết đã lên mạng xã hội chưa,
     * nên không được tự đăng lại. Trả về số bài bị đánh dấu. Bài PUBLISHING thiếu `attemptStartedAtMillis` (dữ liệu
     * cũ hoặc ghi tay) được coi là đã quá hạn, vì `NULL < x` trong SQL luôn sai và bài sẽ kẹt mãi.
     */
    @Query(
        """
        UPDATE posts
        SET outcomeUnknown = 1, updatedAtMillis = :nowMillis
        WHERE status = :publishing AND remotePostId IS NULL AND outcomeUnknown = 0
          AND COALESCE(attemptStartedAtMillis, 0) < :startedBeforeMillis
        """,
    )
    suspend fun markStalePublishingAsUnknown(
        startedBeforeMillis: Long,
        nowMillis: Long,
        publishing: PostStatus = PostStatus.PUBLISHING,
    ): Int

    /**
     * Trả lại chỗ đã giữ bằng [claimForPublishing] khi lỗi xảy ra **trước** lúc gọi API (đọc DB lỗi…): bài về
     * [PostStatus.QUEUED], hoàn lại lượt thử và xoá `attemptStartedAtMillis`. Chỉ áp dụng cho bài còn PUBLISHING,
     * chưa có `remotePostId` và chưa bị coi là không rõ kết quả. Trả về 1 nếu thành công.
     */
    @Query(
        """
        UPDATE posts
        SET status = :queued, attemptCount = MAX(attemptCount - 1, 0), attemptStartedAtMillis = NULL,
            errorMessage = :reason, updatedAtMillis = :nowMillis
        WHERE id = :id AND status = :publishing AND remotePostId IS NULL AND outcomeUnknown = 0
        """,
    )
    suspend fun releaseClaim(
        id: String,
        reason: String,
        nowMillis: Long,
        publishing: PostStatus = PostStatus.PUBLISHING,
        queued: PostStatus = PostStatus.QUEUED,
    ): Int

    /**
     * Mốc `nextAttemptAtMillis` sớm nhất của các bài [PostStatus.QUEUED] còn mốc chờ (`Retry-After`, #39), hoặc null.
     * Gồm cả mốc **đã qua**: bài tới giờ giữa lượt chạy (bị [claimForPublishing] từ chối lúc chưa tới giờ) vẫn còn mốc
     * vì chỉ giữ chỗ thành công mới xoá mốc, nên hàng đợi biết để hẹn chạy lại ngay.
     */
    @Query(
        "SELECT MIN(nextAttemptAtMillis) FROM posts WHERE status = :queued AND nextAttemptAtMillis IS NOT NULL",
    )
    suspend fun earliestNextAttempt(queued: PostStatus = PostStatus.QUEUED): Long?

    /** Số bài đang [PostStatus.PUBLISHING] mà chưa bị coi là không rõ kết quả (có thể worker khác đang đăng). */
    @Query("SELECT COUNT(*) FROM posts WHERE status = :publishing AND outcomeUnknown = 0 AND remotePostId IS NULL")
    suspend fun countInFlight(publishing: PostStatus = PostStatus.PUBLISHING): Int

    /**
     * Người dùng xác nhận bài không rõ kết quả ĐÃ lên mạng xã hội. Một câu lệnh có điều kiện nên hai thao tác
     * xác nhận/đưa lại hàng đợi bấm cùng lúc không ghi đè nhau. Trả về 1 nếu thành công, 0 nếu bài không còn chờ xác nhận.
     */
    @Query(
        """
        UPDATE posts
        SET status = :published, url = COALESCE(:url, url), outcomeUnknown = 0, errorMessage = NULL,
            updatedAtMillis = :nowMillis
        WHERE id = :id AND status = :publishing AND outcomeUnknown = 1 AND remotePostId IS NULL
        """,
    )
    suspend fun resolveUnknownAsPublished(
        id: String,
        url: String?,
        nowMillis: Long,
        publishing: PostStatus = PostStatus.PUBLISHING,
        published: PostStatus = PostStatus.PUBLISHED,
    ): Int

    /**
     * Đối soát tự động (#94) tìm thấy bài không rõ kết quả trên kênh: chuyển sang [PostStatus.PUBLISHED] và lưu
     * `remotePostId`/link. Ràng buộc theo đúng lần đăng (`attemptCount`, `attemptStartedAtMillis`, `updatedAtMillis`)
     * mà worker đã đọc trước khi gọi feed, để kết quả đối soát cũ không ghi đè lần đăng mới hoặc thao tác người dùng.
     */
    @Query(
        """
        UPDATE posts
        SET status = :published, remotePostId = :remotePostId, url = :url, outcomeUnknown = 0, errorMessage = NULL,
            updatedAtMillis = :nowMillis
        WHERE id = :id AND status = :publishing AND outcomeUnknown = 1 AND remotePostId IS NULL
          AND attemptCount = :expectedAttemptCount
          AND attemptStartedAtMillis IS :expectedAttemptStartedAtMillis
          AND updatedAtMillis = :expectedUpdatedAtMillis
        """,
    )
    suspend fun resolveUnknownByReconcile(
        id: String,
        remotePostId: String,
        url: String,
        nowMillis: Long,
        expectedAttemptCount: Int,
        expectedAttemptStartedAtMillis: Long?,
        expectedUpdatedAtMillis: Long,
        publishing: PostStatus = PostStatus.PUBLISHING,
        published: PostStatus = PostStatus.PUBLISHED,
    ): Int

    /** Bài không rõ kết quả đang chờ đối soát hoặc người dùng xác nhận (#94). */
    @Query(
        """
        SELECT * FROM posts
        WHERE status = :publishing AND outcomeUnknown = 1 AND remotePostId IS NULL
        ORDER BY createdAtMillis
        """,
    )
    suspend fun getUnknownOutcome(publishing: PostStatus = PostStatus.PUBLISHING): List<PostEntity>

    /**
     * Đối soát không tìm thấy bài (#94): đưa lại hàng đợi và tăng [PostEntity.reconcileRequeueCount].
     * Chỉ cập nhật khi:
     * - số lần đã tự đăng lại còn dưới [maxRequeues] (hai lượt chạy song song không vượt giới hạn);
     * - bản ghi vẫn thuộc đúng lần đăng mà worker đã đọc trước khi gọi feed;
     * - bài không mang dấu dọn dữ liệu trì hoãn khi ngắt kết nối kênh (tránh xóa bản ghi chờ xác nhận).
     */
    @Query(
        """
        UPDATE posts
        SET status = :queued, outcomeUnknown = 0, errorMessage = NULL, updatedAtMillis = :nowMillis,
            reconcileRequeueCount = reconcileRequeueCount + 1
        WHERE id = :id AND status = :publishing AND outcomeUnknown = 1 AND remotePostId IS NULL
          AND reconcileRequeueCount < :maxRequeues
          AND attemptCount = :expectedAttemptCount
          AND attemptStartedAtMillis IS :expectedAttemptStartedAtMillis
          AND updatedAtMillis = :expectedUpdatedAtMillis
          AND NOT EXISTS (SELECT 1 FROM deferred_channel_post_cleanup WHERE postId = :id)
        """,
    )
    suspend fun requeueUnknownAfterReconcile(
        id: String,
        nowMillis: Long,
        maxRequeues: Int,
        expectedAttemptCount: Int,
        expectedAttemptStartedAtMillis: Long?,
        expectedUpdatedAtMillis: Long,
        publishing: PostStatus = PostStatus.PUBLISHING,
        queued: PostStatus = PostStatus.QUEUED,
    ): Int

    /** Người dùng xác nhận bài CHƯA được đăng: đưa lại hàng đợi. Cùng điều kiện với [resolveUnknownAsPublished]. */
    @Query(
        """
        UPDATE posts
        SET status = :queued, outcomeUnknown = 0, errorMessage = NULL, updatedAtMillis = :nowMillis
        WHERE id = :id AND status = :publishing AND outcomeUnknown = 1 AND remotePostId IS NULL
        """,
    )
    suspend fun requeueUnknown(
        id: String,
        nowMillis: Long,
        publishing: PostStatus = PostStatus.PUBLISHING,
        queued: PostStatus = PostStatus.QUEUED,
    ): Int
}
