package com.lttbdd.socialagent.core.database.entity

import androidx.room.Entity
import com.lttbdd.socialagent.core.model.ChannelType

/** Bảng F6 trong AppDatabase; giá trị tone/outcome/reason được ánh xạ tại tầng data. */
@Entity(tableName = "auto_reply_config", primaryKeys = ["channel", "accountId"])
data class AutoReplyConfigEntity(
    val channel: ChannelType,
    val accountId: String,
    val enabled: Boolean = false,
    val enabledSinceMillis: Long = Long.MAX_VALUE,
    val tone: String = "FRIENDLY",
    val language: String = "vi",
    val revision: Long = 0,
)

@Entity(tableName = "approved_faq")
data class ApprovedFaqEntity(
    @androidx.room.PrimaryKey val id: String,
    val channel: ChannelType,
    val accountId: String,
    val question: String,
    val answer: String,
    val approvedAtMillis: Long,
)

/** Chỉ lưu định danh và mã quyết định; không lưu nội dung bình luận/câu trả lời vào lịch sử. */
@Entity(tableName = "auto_reply_decision", primaryKeys = ["channel", "commentId"])
data class AutoReplyDecisionEntity(
    val channel: ChannelType,
    val commentId: String,
    val accountId: String,
    val remotePostId: String,
    val atMillis: Long,
    val outcome: String = "REVIEW",
    val reason: String = "INTERRUPTED",
)

@Entity(tableName = "auto_reply_cleanup", primaryKeys = ["operationId", "scope"])
data class AutoReplyCleanupReceiptEntity(val operationId: String, val scope: String)
