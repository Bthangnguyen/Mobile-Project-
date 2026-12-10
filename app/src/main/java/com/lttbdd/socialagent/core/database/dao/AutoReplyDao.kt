package com.lttbdd.socialagent.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import com.lttbdd.socialagent.core.database.entity.ApprovedFaqEntity
import com.lttbdd.socialagent.core.database.entity.AutoReplyCleanupReceiptEntity
import com.lttbdd.socialagent.core.database.entity.AutoReplyConfigEntity
import com.lttbdd.socialagent.core.database.entity.AutoReplyDecisionEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Comment
import kotlinx.coroutines.flow.Flow

@Dao
abstract class AutoReplyDao {
    @Query("SELECT * FROM auto_reply_config ORDER BY channel, accountId")
    abstract fun configs(): Flow<List<AutoReplyConfigEntity>>

    @Query("SELECT * FROM approved_faq ORDER BY approvedAtMillis DESC")
    abstract fun faqs(): Flow<List<ApprovedFaqEntity>>

    @Query("SELECT * FROM auto_reply_decision ORDER BY atMillis DESC LIMIT 100")
    abstract fun history(): Flow<List<AutoReplyDecisionEntity>>

    @Query("SELECT * FROM auto_reply_decision WHERE channel = :channel AND commentId = :commentId")
    abstract suspend fun decision(channel: ChannelType, commentId: String): AutoReplyDecisionEntity?

    // Mốc tăng đơn điệu giúp phát hiện hộp thoại cũ và kết quả worker đến sau khi đã đối soát.
    @Query("""
        UPDATE auto_reply_decision SET outcome = :outcome, reason = :reason, atMillis = MAX(atMillis + 1, :now)
        WHERE channel = :channel AND commentId = :id AND accountId = :accountId AND remotePostId = :postId
          AND atMillis = :version AND (outcome = 'UNKNOWN' OR (outcome = 'REPLIED' AND :wasSent = 1))
    """)
    protected abstract suspend fun resolveRow(channel: ChannelType, id: String, accountId: String, postId: String,
        version: Long, wasSent: Boolean, outcome: String, reason: String, now: Long): Int

    open suspend fun resolveDecision(expected: AutoReplyDecisionEntity, wasSent: Boolean, now: Long): Boolean =
        resolveRow(expected.channel, expected.commentId, expected.accountId, expected.remotePostId, expected.atMillis,
            wasSent, if (wasSent) "REPLIED" else "REVIEW",
            if (wasSent) "RESOLVED_SENT" else "RESOLVED_NOT_SENT", now) == 1

    @Query("SELECT * FROM auto_reply_config WHERE channel = :channel AND accountId = :accountId")
    abstract suspend fun config(channel: ChannelType, accountId: String): AutoReplyConfigEntity?

    @Upsert
    protected abstract suspend fun putConfig(value: AutoReplyConfigEntity)

    @Transaction
    open suspend fun saveConfig(value: AutoReplyConfigEntity, now: Long) {
        val old = config(value.channel, value.accountId)
        // Một màn hình cũ không được vô tình bật lại sau khi màn hình khác vừa tắt.
        check(value.revision == (old?.revision ?: 0L))
        putConfig(value.copy(
            revision = (old?.revision ?: 0L) + 1,
            enabledSinceMillis = if (value.enabled && old?.enabled != true) now
                else old?.enabledSinceMillis ?: Long.MAX_VALUE,
        ))
    }

    @Upsert
    protected abstract suspend fun putFaq(value: ApprovedFaqEntity)

    @Query("DELETE FROM approved_faq WHERE id = :id AND channel = :channel AND accountId = :accountId")
    protected abstract suspend fun removeFaq(id: String, channel: ChannelType, accountId: String)

    @Transaction
    open suspend fun saveFaq(value: ApprovedFaqEntity, expectedRevision: Long?) {
        if (expectedRevision != null) check(expectedRevision == (config(value.channel, value.accountId)?.revision ?: 0L))
        require(value.question.isNotBlank() && value.answer.isNotBlank())
        putFaq(value)
        bumpRevision(value.channel, value.accountId)
    }

    @Transaction
    open suspend fun deleteFaq(value: ApprovedFaqEntity) {
        removeFaq(value.id, value.channel, value.accountId)
        bumpRevision(value.channel, value.accountId)
    }

    private suspend fun bumpRevision(channel: ChannelType, accountId: String) {
        val old = config(channel, accountId) ?: AutoReplyConfigEntity(channel, accountId)
        putConfig(old.copy(revision = old.revision + 1))
    }

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insertDecision(value: AutoReplyDecisionEntity): Long

    @Query("SELECT COUNT(*) FROM auto_reply_decision WHERE channel = :channel AND commentId = :id AND outcome IN ('UNKNOWN', 'REPLIED')")
    protected abstract suspend fun unresolved(channel: ChannelType, id: String): Int

    @Query("DELETE FROM approved_faq WHERE channel = :channel AND (:accountId IS NULL OR accountId = :accountId)")
    protected abstract suspend fun removeAccountFaqs(channel: ChannelType, accountId: String?)

    @Query("UPDATE auto_reply_config SET enabled = 0, enabledSinceMillis = 9223372036854775807, revision = revision + 1 WHERE channel = :channel")
    protected abstract suspend fun disableChannel(channel: ChannelType)

    @Query("SELECT COUNT(*) FROM auto_reply_cleanup WHERE operationId = :operationId AND scope = :scope")
    protected abstract suspend fun cleaned(operationId: String, scope: String): Int

    @Insert
    protected abstract suspend fun recordCleanup(receipt: AutoReplyCleanupReceiptEntity)

    @Transaction
    open suspend fun clearAccount(channel: ChannelType, accountId: String, operationId: String) {
        val scope = "ACCOUNT:$accountId"
        if (cleaned(operationId, scope) != 0) return
        val old = config(channel, accountId) ?: AutoReplyConfigEntity(channel, accountId)
        // Giữ mốc phiên để yêu cầu cũ không bật lại sau khi ngắt kết nối.
        putConfig(old.copy(enabled = false, enabledSinceMillis = Long.MAX_VALUE, revision = old.revision + 1))
        removeAccountFaqs(channel, accountId)
        recordCleanup(AutoReplyCleanupReceiptEntity(operationId, scope))
    }

    @Transaction
    open suspend fun clearChannel(channel: ChannelType, operationId: String) {
        val scope = "CHANNEL:${channel.name}"
        if (cleaned(operationId, scope) != 0) return
        disableChannel(channel)
        removeAccountFaqs(channel, null)
        recordCleanup(AutoReplyCleanupReceiptEntity(operationId, scope))
        // Giữ khóa chống gửi trùng, đặc biệt UNKNOWN, qua lần kết nối lại.
    }

    /** Giữ biên nhận trong cùng transaction; trả false khi chưa rõ kết quả hoặc đã gửi. */
    @Transaction
    open suspend fun manualAttempt(comment: Comment, accountId: String, now: Long): Boolean {
        if (unresolved(comment.channel, comment.id) != 0) return false
        insertDecision(AutoReplyDecisionEntity(comment.channel, comment.id, accountId, comment.remotePostId, now,
            "SKIPPED", "MANUAL"))
        // Insert có thể bị IGNORE khi đã có lịch sử; cập nhật đích cùng transaction giữ chỗ gửi.
        updateManualTarget(comment.channel, comment.id, accountId, comment.remotePostId)
        reserveManual(comment.channel, comment.id, now)
        return true
    }

    @Query("UPDATE auto_reply_decision SET accountId = :accountId, remotePostId = :postId WHERE channel = :channel AND commentId = :id")
    protected abstract suspend fun updateManualTarget(channel: ChannelType, id: String, accountId: String, postId: String)

    @Query("UPDATE auto_reply_decision SET outcome = 'UNKNOWN', reason = 'DELIVERY_UNKNOWN', atMillis = MAX(atMillis + 1, :now) WHERE channel = :channel AND commentId = :id")
    protected abstract suspend fun reserveManual(channel: ChannelType, id: String, now: Long)

    open suspend fun unowned(comment: Comment, now: Long) {
        insertDecision(AutoReplyDecisionEntity(comment.channel, comment.id, "", comment.remotePostId, now,
            "REVIEW", "ACCOUNT"))
    }

    /** Khóa duy nhất xuyên worker và lần khởi động; không tự xóa hoặc thử lại quyết định cũ. */
    @Transaction
    open suspend fun claim(config: AutoReplyConfigEntity, comment: Comment, now: Long): Boolean {
        val latest = config(config.channel, config.accountId)
        if (latest != config || !config.enabled || comment.channel != config.channel) return false
        return insertDecision(AutoReplyDecisionEntity(
            comment.channel, comment.id, config.accountId, comment.remotePostId, now,
        )) != -1L
    }

    @Query("""
        UPDATE auto_reply_decision SET outcome = 'UNKNOWN', reason = 'DELIVERY_UNKNOWN'
        WHERE channel = :channel AND commentId = :commentId AND accountId = :accountId
          AND outcome = 'REVIEW' AND reason = 'INTERRUPTED'
          AND EXISTS (SELECT 1 FROM auto_reply_config AS config
                      WHERE config.channel = :channel AND config.accountId = :accountId
                        AND config.enabled = 1 AND config.revision = :revision)
    """)
    protected abstract suspend fun reserveSend(channel: ChannelType, accountId: String, commentId: String, revision: Long): Int

    open suspend fun beginSend(config: AutoReplyConfigEntity, comment: Comment): Boolean =
        comment.channel == config.channel && reserveSend(config.channel, config.accountId, comment.id, config.revision) == 1

    @Query("""
        UPDATE auto_reply_decision SET outcome = :outcome, reason = :reason, atMillis = MAX(atMillis + 1, :now)
        WHERE channel = :channel AND commentId = :commentId
          AND (:expectedVersion IS NULL OR atMillis = :expectedVersion)
          AND (outcome = 'UNKNOWN' OR (outcome = 'REVIEW' AND reason = 'INTERRUPTED'))
    """)
    protected abstract suspend fun updateDecision(
        channel: ChannelType, commentId: String, outcome: String, reason: String, now: Long, expectedVersion: Long?,
    )

    open suspend fun finish(comment: Comment, outcome: String, reason: String, now: Long, expectedVersion: Long?) =
        updateDecision(comment.channel, comment.id, outcome, reason, now, expectedVersion)
}
