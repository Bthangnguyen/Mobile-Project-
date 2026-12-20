package com.lttbdd.socialagent.core.database

import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.AutoMigrationSpec
import androidx.sqlite.db.SupportSQLiteDatabase
import com.lttbdd.socialagent.core.database.dao.AutoReplyDao
import com.lttbdd.socialagent.core.database.dao.ChannelCleanupDao
import com.lttbdd.socialagent.core.database.dao.CommentClassificationDao
import com.lttbdd.socialagent.core.database.dao.CommentDao
import com.lttbdd.socialagent.core.database.dao.DraftDao
import com.lttbdd.socialagent.core.database.dao.LlmUsageDao
import com.lttbdd.socialagent.core.database.dao.MetricsDao
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.database.dao.PostTopicDao
import com.lttbdd.socialagent.core.database.entity.ApprovedFaqEntity
import com.lttbdd.socialagent.core.database.entity.AutoReplyCleanupReceiptEntity
import com.lttbdd.socialagent.core.database.entity.AutoReplyConfigEntity
import com.lttbdd.socialagent.core.database.entity.AutoReplyDecisionEntity
import com.lttbdd.socialagent.core.database.entity.ChannelCleanupReceipt
import com.lttbdd.socialagent.core.database.entity.CommentEntity
import com.lttbdd.socialagent.core.database.entity.DeferredChannelPostCleanup
import com.lttbdd.socialagent.core.database.entity.DraftEntity
import com.lttbdd.socialagent.core.database.entity.FollowerSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.LlmUsageEntity
import com.lttbdd.socialagent.core.database.entity.MetricsSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.database.entity.PostTopicEntity

/**
 * DB cục bộ của app: nguồn dữ liệu chính để UI đọc, kể cả khi offline (F9).
 * Mạng chỉ cập nhật vào đây. Đổi schema thì tăng [version] và thêm migration — xem `app/schemas/`.
 * Enum (ChannelType, PostStatus…) được lưu theo tên: đổi tên một hằng số enum đã lưu cũng là đổi schema,
 * cần migration để chuyển dữ liệu cũ.
 *
 * Version 4 (#74) chỉ thêm bảng `llm_usage`, nên dùng AutoMigration và giữ nguyên dữ liệu cũ.
 * Version 5 (#94) chỉ thêm cột `posts.reconcileRequeueCount` (mặc định 0), nên dùng AutoMigration.
 * Version 6 (#45, #47) có hai biến thể schema: thêm các bảng tự trả lời hoặc bảng `follower_snapshots`.
 * Version 7 hợp nhất hai nhánh, dùng AutoMigration để thêm follower và bổ sung bảng tự trả lời còn thiếu.
 * Version 8 (#67) chỉ thêm bảng `post_topics` (nhãn chủ đề của bài đã đăng), nên dùng AutoMigration.
 */
@Database(
    entities = [
        DraftEntity::class,
        PostEntity::class,
        CommentEntity::class,
        MetricsSnapshotEntity::class,
        ChannelCleanupReceipt::class,
        DeferredChannelPostCleanup::class,
        LlmUsageEntity::class,
        AutoReplyConfigEntity::class,
        ApprovedFaqEntity::class,
        AutoReplyDecisionEntity::class,
        AutoReplyCleanupReceiptEntity::class,
        FollowerSnapshotEntity::class,
        PostTopicEntity::class,
    ],
    version = 8,
    autoMigrations = [
        AutoMigration(from = 1, to = 2),
        AutoMigration(from = 2, to = 3),
        AutoMigration(from = 3, to = 4),
        AutoMigration(from = 4, to = 5),
        AutoMigration(from = 5, to = 6),
        AutoMigration(from = 6, to = 7, spec = AppDatabaseVersion6MigrationSpec::class),
        AutoMigration(from = 7, to = 8),
    ],
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun autoReplyDao(): AutoReplyDao
    abstract fun channelCleanupDao(): ChannelCleanupDao
    abstract fun draftDao(): DraftDao
    abstract fun postDao(): PostDao
    abstract fun commentDao(): CommentDao

    /** Không đổi schema: chỉ là DAO mới trên bảng `comments` (#43). */
    abstract fun commentClassificationDao(): CommentClassificationDao
    abstract fun metricsDao(): MetricsDao
    abstract fun llmUsageDao(): LlmUsageDao

    /** Nhãn chủ đề của bài đã đăng (#67). */
    abstract fun postTopicDao(): PostTopicDao

    companion object {
        const val NAME = "social_agent.db"
    }
}

/**
 * Hai nhánh từng phát hành schema version 6 riêng; tạo an toàn các bảng tự trả lời nếu thiếu khi nâng cấp.
 */
internal class AppDatabaseVersion6MigrationSpec : AutoMigrationSpec {
    override fun onPostMigrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `auto_reply_config` " +
                "(`channel` TEXT NOT NULL, `accountId` TEXT NOT NULL, `enabled` INTEGER NOT NULL, " +
                "`enabledSinceMillis` INTEGER NOT NULL, `tone` TEXT NOT NULL, `language` TEXT NOT NULL, " +
                "`revision` INTEGER NOT NULL, PRIMARY KEY(`channel`, `accountId`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `approved_faq` " +
                "(`id` TEXT NOT NULL, `channel` TEXT NOT NULL, `accountId` TEXT NOT NULL, " +
                "`question` TEXT NOT NULL, `answer` TEXT NOT NULL, `approvedAtMillis` INTEGER NOT NULL, " +
                "PRIMARY KEY(`id`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `auto_reply_decision` " +
                "(`channel` TEXT NOT NULL, `commentId` TEXT NOT NULL, `accountId` TEXT NOT NULL, " +
                "`remotePostId` TEXT NOT NULL, `atMillis` INTEGER NOT NULL, `outcome` TEXT NOT NULL, " +
                "`reason` TEXT NOT NULL, PRIMARY KEY(`channel`, `commentId`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `auto_reply_cleanup` " +
                "(`operationId` TEXT NOT NULL, `scope` TEXT NOT NULL, PRIMARY KEY(`operationId`, `scope`))",
        )
    }
}
