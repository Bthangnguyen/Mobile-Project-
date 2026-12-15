package com.lttbdd.socialagent.core.database

import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.RoomDatabase
import com.lttbdd.socialagent.core.database.dao.ChannelCleanupDao
import com.lttbdd.socialagent.core.database.dao.CommentClassificationDao
import com.lttbdd.socialagent.core.database.dao.CommentDao
import com.lttbdd.socialagent.core.database.dao.DraftDao
import com.lttbdd.socialagent.core.database.dao.LlmUsageDao
import com.lttbdd.socialagent.core.database.dao.MetricsDao
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.database.entity.ChannelCleanupReceipt
import com.lttbdd.socialagent.core.database.entity.CommentEntity
import com.lttbdd.socialagent.core.database.entity.DeferredChannelPostCleanup
import com.lttbdd.socialagent.core.database.entity.DraftEntity
import com.lttbdd.socialagent.core.database.entity.FollowerSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.LlmUsageEntity
import com.lttbdd.socialagent.core.database.entity.MetricsSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.PostEntity

/**
 * DB cục bộ của app: nguồn dữ liệu chính để UI đọc, kể cả khi offline (F9).
 * Mạng chỉ cập nhật vào đây. Đổi schema thì tăng [version] và thêm migration — xem `app/schemas/`.
 * Enum (ChannelType, PostStatus…) được lưu theo tên: đổi tên một hằng số enum đã lưu cũng là đổi schema,
 * cần migration để chuyển dữ liệu cũ.
 *
 * Version 4 (#74) chỉ thêm bảng `llm_usage`, nên dùng AutoMigration và giữ nguyên dữ liệu cũ.
 * Version 5 (#94) chỉ thêm cột `posts.reconcileRequeueCount` (mặc định 0), nên dùng AutoMigration.
 * Version 6 (#47) chỉ thêm bảng `follower_snapshots`, nên dùng AutoMigration.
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
        FollowerSnapshotEntity::class,
    ],
    version = 6,
    autoMigrations = [
        AutoMigration(from = 1, to = 2),
        AutoMigration(from = 2, to = 3),
        AutoMigration(from = 3, to = 4),
        AutoMigration(from = 4, to = 5),
        AutoMigration(from = 5, to = 6),
    ],
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun channelCleanupDao(): ChannelCleanupDao
    abstract fun draftDao(): DraftDao
    abstract fun postDao(): PostDao
    abstract fun commentDao(): CommentDao

    /** Không đổi schema: chỉ là DAO mới trên bảng `comments` (#43). */
    abstract fun commentClassificationDao(): CommentClassificationDao
    abstract fun metricsDao(): MetricsDao
    abstract fun llmUsageDao(): LlmUsageDao

    companion object {
        const val NAME = "social_agent.db"
    }
}
