package com.lttbdd.socialagent.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.lttbdd.socialagent.core.database.entity.FollowerSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.MetricsSnapshotEntity
import com.lttbdd.socialagent.core.model.ChannelType
import kotlinx.coroutines.flow.Flow

@Dao
interface MetricsDao {

    @Insert
    suspend fun insert(snapshot: MetricsSnapshotEntity)

    /** Các snapshot của một bài theo thời gian tăng dần, dùng để vẽ đường tăng trưởng (F7). */
    @Query(
        """
        SELECT * FROM metrics_snapshots
        WHERE channel = :channel AND remotePostId = :remotePostId
        ORDER BY capturedAtMillis
        """,
    )
    fun observeHistory(channel: ChannelType, remotePostId: String): Flow<List<MetricsSnapshotEntity>>

    @Query(
        """
        SELECT * FROM metrics_snapshots
        WHERE channel = :channel AND remotePostId = :remotePostId
        ORDER BY capturedAtMillis DESC
        LIMIT 1
        """,
    )
    suspend fun getLatest(channel: ChannelType, remotePostId: String): MetricsSnapshotEntity?

    /**
     * Dọn snapshot cũ để bảng không phình mãi. Trả về số dòng đã xoá.
     * Lưu ý: xoá theo thời gian nên bài cũ có thể mất hết snapshot; khi làm F7 cần giữ lại bản mới nhất của mỗi bài.
     */
    @Query("DELETE FROM metrics_snapshots WHERE capturedAtMillis < :beforeMillis")
    suspend fun deleteOlderThan(beforeMillis: Long): Int

    @Query("DELETE FROM metrics_snapshots WHERE channel = :channel")
    suspend fun deleteByChannel(channel: ChannelType)

    /** Bản mới nhất của mỗi bài (F7, #47): danh sách top bài và tổng tương tác trên dashboard. */
    @Query(
        """
        SELECT * FROM metrics_snapshots AS s
        WHERE s.id = (
            SELECT s2.id FROM metrics_snapshots AS s2
            WHERE s2.channel = s.channel AND s2.remotePostId = s.remotePostId
            ORDER BY s2.capturedAtMillis DESC, s2.id DESC
            LIMIT 1
        )
        ORDER BY s.capturedAtMillis DESC
        """,
    )
    fun observeLatestPerPost(): Flow<List<MetricsSnapshotEntity>>

    /** Mọi snapshot bài trong khoảng `[startMillis, endMillis)`, tăng dần theo thời gian (tương tác theo tuần). */
    @Query(
        """
        SELECT * FROM metrics_snapshots
        WHERE capturedAtMillis >= :startMillis AND capturedAtMillis < :endMillis
        ORDER BY capturedAtMillis
        """,
    )
    fun observeBetween(startMillis: Long, endMillis: Long): Flow<List<MetricsSnapshotEntity>>

    /**
     * Bản snapshot mới nhất của mỗi bài được ghi nhận trước [beforeMillis] (F7, #68).
     * Dùng làm mốc đối chiếu trước kỳ để tính mức tăng tương tác thực tế trong tuần thay vì cộng bộ đếm tích lũy.
     */
    @Query(
        """
        SELECT * FROM metrics_snapshots AS s
        WHERE s.id = (
            SELECT s2.id FROM metrics_snapshots AS s2
            WHERE s2.channel = s.channel
              AND s2.remotePostId = s.remotePostId
              AND s2.capturedAtMillis < :beforeMillis
            ORDER BY s2.capturedAtMillis DESC, s2.id DESC
            LIMIT 1
        )
        ORDER BY s.capturedAtMillis DESC
        """,
    )
    suspend fun getLatestPerPostBefore(beforeMillis: Long): List<MetricsSnapshotEntity>

    /**
     * Dọn snapshot bài cũ hơn [beforeMillis] nhưng luôn giữ bản mới nhất của mỗi bài, để bài cũ vẫn còn số liệu.
     * Trả về số dòng đã xóa.
     */
    @Query(
        """
        DELETE FROM metrics_snapshots
        WHERE capturedAtMillis < :beforeMillis
          AND id NOT IN (
            SELECT (
                SELECT s2.id FROM metrics_snapshots AS s2
                WHERE s2.channel = s.channel AND s2.remotePostId = s.remotePostId
                ORDER BY s2.capturedAtMillis DESC, s2.id DESC
                LIMIT 1
            ) FROM metrics_snapshots AS s
          )
        """,
    )
    suspend fun deleteOlderThanKeepingLatest(beforeMillis: Long): Int

    @Insert
    suspend fun insertFollowers(snapshot: FollowerSnapshotEntity)

    /** Số follower của một kênh theo thời gian tăng dần (đường follower trên dashboard). */
    @Query("SELECT * FROM follower_snapshots WHERE channel = :channel ORDER BY capturedAtMillis")
    fun observeFollowerHistory(channel: ChannelType): Flow<List<FollowerSnapshotEntity>>

    @Query(
        """
        SELECT * FROM follower_snapshots WHERE channel = :channel
        ORDER BY capturedAtMillis DESC, id DESC LIMIT 1
        """,
    )
    suspend fun getLatestFollowers(channel: ChannelType): FollowerSnapshotEntity?

    /** Như [deleteOlderThanKeepingLatest], cho bảng follower: luôn giữ bản mới nhất của mỗi kênh. */
    @Query(
        """
        DELETE FROM follower_snapshots
        WHERE capturedAtMillis < :beforeMillis
          AND id NOT IN (
            SELECT (
                SELECT f2.id FROM follower_snapshots AS f2
                WHERE f2.channel = f.channel
                ORDER BY f2.capturedAtMillis DESC, f2.id DESC
                LIMIT 1
            ) FROM follower_snapshots AS f
          )
        """,
    )
    suspend fun deleteFollowersOlderThanKeepingLatest(beforeMillis: Long): Int

    @Query("DELETE FROM follower_snapshots WHERE channel = :channel")
    suspend fun deleteFollowersByChannel(channel: ChannelType)
}
