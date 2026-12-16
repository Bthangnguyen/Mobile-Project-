package com.lttbdd.socialagent.data.comments.autoreply

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.data.comments.ReplyTone
import kotlinx.coroutines.flow.Flow

data class AutoReplyConfig(
    val channel: ChannelType,
    val accountId: String,
    val enabled: Boolean = false,
    val enabledSinceMillis: Long = Long.MAX_VALUE,
    val tone: ReplyTone = ReplyTone.FRIENDLY,
    val language: String = "vi",
    val revision: Long = 0,
)

data class ApprovedFaq(
    val id: String,
    val channel: ChannelType,
    val accountId: String,
    val question: String,
    val answer: String,
    val approvedAtMillis: Long,
)

enum class AutoReplyOutcome { REPLIED, SKIPPED, REVIEW, ERROR, UNKNOWN }
enum class AutoReplyReason {
    SENT, STATUS_PENDING, DISABLED, OLD_COMMENT, NOT_NEW, ACCOUNT, PERMISSION, HANDOFF,
    POST_MISSING, NEGATIVE, SPAM, PERSONAL_DATA, UNSAFE, UNCERTAIN, FAQ_MISSING, NOT_ELIGIBLE,
    EMPTY_REPLY, AI_ERROR, API_ERROR, DELIVERY_UNKNOWN, INTERRUPTED, CHANGED, MANUAL, RESOLVED_SENT, RESOLVED_NOT_SENT,
}

/** Chỉ lưu định danh và mã quyết định; không lưu nội dung bình luận/câu trả lời vào lịch sử. */
data class AutoReplyDecision(
    val channel: ChannelType,
    val commentId: String,
    val accountId: String,
    val remotePostId: String,
    val atMillis: Long,
    val outcome: AutoReplyOutcome = AutoReplyOutcome.REVIEW,
    val reason: AutoReplyReason = AutoReplyReason.INTERRUPTED,
)

interface AutoReplyStore {
    fun configs(): Flow<List<AutoReplyConfig>>
    fun faqs(): Flow<List<ApprovedFaq>>
    fun history(): Flow<List<AutoReplyDecision>>
    suspend fun decision(channel: ChannelType, commentId: String): AutoReplyDecision?
    suspend fun resolveDecision(expected: AutoReplyDecision, wasSent: Boolean, now: Long): Boolean
    suspend fun config(channel: ChannelType, accountId: String): AutoReplyConfig?
    suspend fun saveConfig(value: AutoReplyConfig, now: Long)
    suspend fun saveFaq(value: ApprovedFaq, expectedRevision: Long? = null)
    suspend fun deleteFaq(value: ApprovedFaq)
    suspend fun claim(config: AutoReplyConfig, comment: Comment, now: Long): Boolean
    suspend fun beginSend(config: AutoReplyConfig, comment: Comment): Boolean
    suspend fun manualAttempt(comment: Comment, accountId: String, now: Long)
    suspend fun clearAccount(channel: ChannelType, accountId: String, operationId: String)
    suspend fun clearChannel(channel: ChannelType, operationId: String)
    suspend fun unowned(comment: Comment, now: Long)
    suspend fun finish(comment: Comment, outcome: AutoReplyOutcome, reason: AutoReplyReason, now: Long, expectedVersion: Long? = null)
}
