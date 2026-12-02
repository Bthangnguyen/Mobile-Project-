package com.lttbdd.socialagent.data.publishing

import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import com.lttbdd.socialagent.core.database.AppDatabase
import com.lttbdd.socialagent.core.model.ChannelType

/** Liên kết biên nhận của client với thao tác xác nhận và dọn dữ liệu hàng đợi. */
interface PublishReceiptMaintenance {
    suspend fun requeueConfirmed(
        channel: ChannelType,
        key: String,
        transaction: suspend (releaseAttempt: suspend () -> Unit) -> Boolean,
    ): Boolean = transaction {}

    suspend fun forget(channel: ChannelType, keys: List<String>) {}

    /** Dùng cho hàng đợi với client giả không lưu biên nhận. */
    companion object : PublishReceiptMaintenance
}

/** Chỉ lấy khóa của những bài mà DAO sắp xóa trong cùng transaction. */
internal suspend fun AppDatabase.forgetDeletedReceipts(receipts: PublishReceiptMaintenance, channel: ChannelType?) {
    val selection = if (channel == null) {
        SimpleSQLiteQuery(
            """SELECT channel, idempotencyKey FROM posts JOIN deferred_channel_post_cleanup ON posts.id = postId
               WHERE status != 'PUBLISHING' AND outcomeUnknown = 0""",
        )
    } else {
        SimpleSQLiteQuery(
            "SELECT channel, idempotencyKey FROM posts WHERE channel = ? AND status != 'PUBLISHING' AND outcomeUnknown = 0",
            arrayOf(channel.name),
        )
    }
    val byChannel = query(selection).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(ChannelType.valueOf(cursor.getString(0)) to cursor.getString(1))
        }.groupBy({ it.first }, { it.second })
    }
    for ((type, keys) in byChannel) receipts.forget(type, keys)
}

internal suspend fun AppDatabase.finishPublishCleanup(receipts: PublishReceiptMaintenance) = withTransaction {
    forgetDeletedReceipts(receipts, channel = null)
    channelCleanupDao().finishDeferredCleanup()
}
