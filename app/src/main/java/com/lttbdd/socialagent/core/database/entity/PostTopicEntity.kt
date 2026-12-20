package com.lttbdd.socialagent.core.database.entity

import androidx.room.Entity
import androidx.room.Index
import com.lttbdd.socialagent.core.model.ChannelType

/**
 * Nhãn chủ đề AI gán cho một bài đã đăng (#67), dùng cho tab Chủ đề của màn Phân tích.
 *
 * Khoá theo bài trên mạng xã hội (`channel`, `remotePostId`), giống bảng số liệu, nên nhãn vẫn khớp khi bản ghi
 * `posts` được tạo lại. Mỗi bài chỉ được gán một lần: DAO chèn kiểu `IGNORE`. Bài gán lỗi không có dòng nào
 * ở đây và được thử lại ở lượt sau.
 */
@Entity(
    tableName = "post_topics",
    primaryKeys = ["channel", "remotePostId"],
    indices = [Index("label")],
)
data class PostTopicEntity(
    val channel: ChannelType,
    val remotePostId: String,
    /** Nhãn ngắn (tối đa 4 từ) đã được chuẩn hoá khoảng trắng. */
    val label: String,
    val labeledAtMillis: Long,
)
