package com.lttbdd.socialagent.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.lttbdd.socialagent.core.database.entity.PostTopicEntity
import com.lttbdd.socialagent.core.model.ChannelType
import kotlinx.coroutines.flow.Flow

/** Nhãn chủ đề của bài đã đăng (#67). */
@Dao
interface PostTopicDao {

    @Query("SELECT * FROM post_topics")
    fun observeAll(): Flow<List<PostTopicEntity>>

    @Query("SELECT * FROM post_topics WHERE channel = :channel AND remotePostId = :remotePostId")
    suspend fun get(channel: ChannelType, remotePostId: String): PostTopicEntity?

    /**
     * Các nhãn đã dùng, nhãn dùng nhiều đứng trước, tối đa [limit] nhãn. Gửi kèm prompt để AI ưu tiên dùng lại,
     * giúp các nhóm chủ đề ổn định giữa các lượt gán.
     */
    @Query(
        """
        SELECT label FROM post_topics
        GROUP BY label
        ORDER BY COUNT(*) DESC, MAX(labeledAtMillis) DESC, label
        LIMIT :limit
        """,
    )
    suspend fun mostUsedLabels(limit: Int): List<String>

    /** Mỗi bài chỉ gán một lần: bài đã có nhãn thì giữ nhãn cũ. Trả về -1 khi bài đã có nhãn. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(topic: PostTopicEntity): Long

    /** Ngắt kết nối kênh thì xoá nhãn của kênh đó cùng với bài và số liệu. */
    @Query("DELETE FROM post_topics WHERE channel = :channel")
    suspend fun deleteByChannel(channel: ChannelType)
}
