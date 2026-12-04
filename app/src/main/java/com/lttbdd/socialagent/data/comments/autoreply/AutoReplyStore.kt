package com.lttbdd.socialagent.data.comments.autoreply

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.Upsert
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.data.comments.ReplyTone
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "auto_reply_config", primaryKeys = ["channel", "accountId"])
data class AutoReplyConfig(
    val channel: ChannelType,
    val accountId: String,
    val enabled: Boolean = false,
    val enabledSinceMillis: Long = Long.MAX_VALUE,
    val tone: ReplyTone = ReplyTone.FRIENDLY,
    val language: String = "vi",
    val revision: Long = 0,
)

@Entity(tableName = "approved_faq")
data class ApprovedFaq(
    @androidx.room.PrimaryKey val id: String,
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
@Entity(tableName = "auto_reply_decision", primaryKeys = ["channel", "commentId"])
data class AutoReplyDecision(
    val channel: ChannelType,
    val commentId: String,
    val accountId: String,
    val remotePostId: String,
    val atMillis: Long,
    val outcome: AutoReplyOutcome = AutoReplyOutcome.REVIEW,
    val reason: AutoReplyReason = AutoReplyReason.INTERRUPTED,
)

@Entity(tableName = "auto_reply_cleanup", primaryKeys = ["operationId", "scope"])
data class AutoReplyCleanupReceipt(val operationId: String, val scope: String)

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

@Dao
abstract class AutoReplyDao : AutoReplyStore {
    @Query("SELECT * FROM auto_reply_config ORDER BY channel, accountId")
    abstract override fun configs(): Flow<List<AutoReplyConfig>>

    @Query("SELECT * FROM approved_faq ORDER BY approvedAtMillis DESC")
    abstract override fun faqs(): Flow<List<ApprovedFaq>>

    @Query("SELECT * FROM auto_reply_decision ORDER BY atMillis DESC LIMIT 100")
    abstract override fun history(): Flow<List<AutoReplyDecision>>

    @Query("SELECT * FROM auto_reply_decision WHERE channel = :channel AND commentId = :commentId")
    abstract override suspend fun decision(channel: ChannelType, commentId: String): AutoReplyDecision?

    // Mốc tăng đơn điệu giúp phát hiện hộp thoại cũ và kết quả worker đến sau khi đã đối soát.
    @Query("""
        UPDATE auto_reply_decision SET outcome = :outcome, reason = :reason, atMillis = MAX(atMillis + 1, :now)
        WHERE channel = :channel AND commentId = :id AND accountId = :accountId AND remotePostId = :postId
          AND atMillis = :version AND (outcome = 'UNKNOWN' OR (outcome = 'REPLIED' AND :wasSent = 1))
    """)
    protected abstract suspend fun resolveRow(channel: ChannelType, id: String, accountId: String, postId: String,
        version: Long, wasSent: Boolean, outcome: AutoReplyOutcome, reason: AutoReplyReason, now: Long): Int

    override suspend fun resolveDecision(expected: AutoReplyDecision, wasSent: Boolean, now: Long): Boolean =
        resolveRow(expected.channel, expected.commentId, expected.accountId, expected.remotePostId, expected.atMillis,
            wasSent, if (wasSent) AutoReplyOutcome.REPLIED else AutoReplyOutcome.REVIEW,
            if (wasSent) AutoReplyReason.RESOLVED_SENT else AutoReplyReason.RESOLVED_NOT_SENT, now) == 1

    @Query("SELECT * FROM auto_reply_config WHERE channel = :channel AND accountId = :accountId")
    abstract override suspend fun config(channel: ChannelType, accountId: String): AutoReplyConfig?

    @Upsert
    protected abstract suspend fun putConfig(value: AutoReplyConfig)

    @Transaction
    override suspend fun saveConfig(value: AutoReplyConfig, now: Long) {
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
    protected abstract suspend fun putFaq(value: ApprovedFaq)

    @Query("DELETE FROM approved_faq WHERE id = :id AND channel = :channel AND accountId = :accountId")
    protected abstract suspend fun removeFaq(id: String, channel: ChannelType, accountId: String)

    @Transaction
    override suspend fun saveFaq(value: ApprovedFaq, expectedRevision: Long?) {
        if (expectedRevision != null) check(expectedRevision == (config(value.channel, value.accountId)?.revision ?: 0L))
        require(value.question.isNotBlank() && value.answer.isNotBlank())
        putFaq(value)
        bumpRevision(value.channel, value.accountId)
    }

    @Transaction
    override suspend fun deleteFaq(value: ApprovedFaq) {
        removeFaq(value.id, value.channel, value.accountId)
        bumpRevision(value.channel, value.accountId)
    }

    private suspend fun bumpRevision(channel: ChannelType, accountId: String) {
        val old = config(channel, accountId) ?: AutoReplyConfig(channel, accountId)
        putConfig(old.copy(revision = old.revision + 1))
    }

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insertDecision(value: AutoReplyDecision): Long

    @Query("SELECT COUNT(*) FROM auto_reply_decision WHERE channel = :channel AND commentId = :id AND outcome IN ('UNKNOWN', 'REPLIED')")
    protected abstract suspend fun unresolved(channel: ChannelType, id: String): Int

    @Query("DELETE FROM approved_faq WHERE channel = :channel AND (:accountId IS NULL OR accountId = :accountId)")
    protected abstract suspend fun removeAccountFaqs(channel: ChannelType, accountId: String?)

    @Query("UPDATE auto_reply_config SET enabled = 0, enabledSinceMillis = 9223372036854775807, revision = revision + 1 WHERE channel = :channel")
    protected abstract suspend fun disableChannel(channel: ChannelType)

    @Query("SELECT COUNT(*) FROM auto_reply_cleanup WHERE operationId = :operationId AND scope = :scope")
    protected abstract suspend fun cleaned(operationId: String, scope: String): Int

    @Insert
    protected abstract suspend fun recordCleanup(receipt: AutoReplyCleanupReceipt)

    @Transaction
    override suspend fun clearAccount(channel: ChannelType, accountId: String, operationId: String) {
        val scope = "ACCOUNT:$accountId"
        if (cleaned(operationId, scope) != 0) return
        val old = config(channel, accountId) ?: AutoReplyConfig(channel, accountId)
        // Giữ mốc phiên để yêu cầu cũ không bật lại sau khi ngắt kết nối.
        putConfig(old.copy(enabled = false, enabledSinceMillis = Long.MAX_VALUE, revision = old.revision + 1))
        removeAccountFaqs(channel, accountId)
        recordCleanup(AutoReplyCleanupReceipt(operationId, scope))
    }

    @Transaction
    override suspend fun clearChannel(channel: ChannelType, operationId: String) {
        val scope = "CHANNEL:${channel.name}"
        if (cleaned(operationId, scope) != 0) return
        disableChannel(channel)
        removeAccountFaqs(channel, null)
        recordCleanup(AutoReplyCleanupReceipt(operationId, scope))
        // Giữ khóa chống gửi trùng, đặc biệt UNKNOWN, qua lần kết nối lại.
    }

    @Transaction
    override suspend fun manualAttempt(comment: Comment, accountId: String, now: Long) {
        if (unresolved(comment.channel, comment.id) != 0) throw com.lttbdd.socialagent.data.comments.CommentReplyException(
            com.lttbdd.socialagent.data.comments.ReplyFailure.DELIVERY_UNKNOWN)
        insertDecision(AutoReplyDecision(comment.channel, comment.id, accountId, comment.remotePostId, now,
            AutoReplyOutcome.SKIPPED, AutoReplyReason.MANUAL))
        reserveManual(comment.channel, comment.id, now)
    }

    @Query("UPDATE auto_reply_decision SET outcome = 'UNKNOWN', reason = 'DELIVERY_UNKNOWN', atMillis = MAX(atMillis + 1, :now) WHERE channel = :channel AND commentId = :id")
    protected abstract suspend fun reserveManual(channel: ChannelType, id: String, now: Long)

    override suspend fun unowned(comment: Comment, now: Long) {
        insertDecision(AutoReplyDecision(comment.channel, comment.id, "", comment.remotePostId, now,
            AutoReplyOutcome.REVIEW, AutoReplyReason.ACCOUNT))
    }

    /** Khóa duy nhất xuyên worker và lần khởi động; không tự xóa hoặc thử lại quyết định cũ. */
    @Transaction
    override suspend fun claim(config: AutoReplyConfig, comment: Comment, now: Long): Boolean {
        val latest = config(config.channel, config.accountId)
        if (latest != config || !config.enabled || comment.channel != config.channel) return false
        return insertDecision(AutoReplyDecision(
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

    override suspend fun beginSend(config: AutoReplyConfig, comment: Comment): Boolean =
        comment.channel == config.channel && reserveSend(config.channel, config.accountId, comment.id, config.revision) == 1

    @Query("""
        UPDATE auto_reply_decision SET outcome = :outcome, reason = :reason, atMillis = MAX(atMillis + 1, :now)
        WHERE channel = :channel AND commentId = :commentId
          AND (:expectedVersion IS NULL OR atMillis = :expectedVersion)
          AND (outcome = 'UNKNOWN' OR (outcome = 'REVIEW' AND reason = 'INTERRUPTED'))
    """)
    protected abstract suspend fun updateDecision(
        channel: ChannelType, commentId: String, outcome: AutoReplyOutcome, reason: AutoReplyReason, now: Long, expectedVersion: Long?,
    )

    override suspend fun finish(comment: Comment, outcome: AutoReplyOutcome, reason: AutoReplyReason, now: Long, expectedVersion: Long?) =
        updateDecision(comment.channel, comment.id, outcome, reason, now, expectedVersion)
}

class AutoReplyConverters {
    @TypeConverter fun channel(value: String): ChannelType = ChannelType.valueOf(value)
    @TypeConverter fun channel(value: ChannelType): String = value.name
    @TypeConverter fun tone(value: String): ReplyTone = ReplyTone.valueOf(value)
    @TypeConverter fun tone(value: ReplyTone): String = value.name
    @TypeConverter fun outcome(value: String): AutoReplyOutcome = AutoReplyOutcome.valueOf(value)
    @TypeConverter fun outcome(value: AutoReplyOutcome): String = value.name
    @TypeConverter fun reason(value: String): AutoReplyReason = AutoReplyReason.valueOf(value)
    @TypeConverter fun reason(value: AutoReplyReason): String = value.name
}

/** DB riêng của F6; không thay đổi schema hay hợp đồng AppDatabase trong core/. */
@Database(entities = [AutoReplyConfig::class, ApprovedFaq::class, AutoReplyDecision::class, AutoReplyCleanupReceipt::class], version = 2, exportSchema = true)
@TypeConverters(AutoReplyConverters::class)
abstract class AutoReplyDatabase : RoomDatabase() {
    abstract fun autoReplyDao(): AutoReplyDao
}

/** Nâng cấp DB riêng: giữ FAQ và khóa chống gửi trùng, vô hiệu hóa opt-in cũ để bật lại an toàn. */
val AUTO_REPLY_MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        // Bản v1 có thể đã giữ opt-in sau ngắt kết nối; buộc bật lại một lần khi nâng cấp.
        db.execSQL("UPDATE auto_reply_config SET enabled = 0, enabledSinceMillis = 9223372036854775807, revision = revision + 1")
        db.execSQL("CREATE TABLE IF NOT EXISTS `auto_reply_cleanup` (`operationId` TEXT NOT NULL, `scope` TEXT NOT NULL, PRIMARY KEY(`operationId`, `scope`))")
    }
}
