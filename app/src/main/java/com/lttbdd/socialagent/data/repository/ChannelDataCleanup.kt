package com.lttbdd.socialagent.data.repository

import androidx.room.withTransaction
import com.lttbdd.socialagent.core.database.AppDatabase
import com.lttbdd.socialagent.core.database.entity.ChannelCleanupReceipt
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.data.publishing.PublishReceiptMaintenance
import com.lttbdd.socialagent.data.publishing.forgetDeletedReceipts
import javax.inject.Inject

fun interface ChannelDataCleanup {
    suspend fun clearAccount(type: ChannelType, accountId: String, operationId: String) = Unit
    suspend fun clear(type: ChannelType, operationId: String)
    /**
     * Dấu vân tay ổn định qua khởi động lại của phiên Facebook SDK, chỉ khi phiên đó thuộc
     * [expectedUserId] (ID người cấp quyền đã lưu cùng token bị ngắt). Trả null nếu không có phiên
     * hoặc phiên thuộc người dùng khác; ném [UnverifiedFacebookSessionException] nếu không xác minh được.
     */
    suspend fun currentFacebookSession(expectedUserId: String?): String? = null

    /** Hoàn tất đăng xuất khi phiên còn khớp. Phiên mới vẫn được giữ lại. */
    suspend fun signOutFacebook(expectedSession: String) {
        error("Không có bộ xử lý đăng xuất Facebook.")
    }

    /**
     * Đăng xuất phiên Facebook SDK hiện tại, không đối chiếu chủ sở hữu. Chỉ dùng khi người dùng
     * đã chọn rõ ràng cho phiên không xác minh được.
     */
    suspend fun forceSignOutFacebook() {
        error("Không có bộ xử lý đăng xuất Facebook.")
    }
}

class LocalChannelDataCleanup @Inject constructor(
    private val database: AppDatabase,
    private val receipts: PublishReceiptMaintenance = PublishReceiptMaintenance,
    private val autoReplies: com.lttbdd.socialagent.data.comments.autoreply.AutoReplyStore? = null,
) : ChannelDataCleanup {
    private val facebookSdk = FacebookSdkDisconnectAdapter()

    override suspend fun clearAccount(type: ChannelType, accountId: String, operationId: String) {
        autoReplies?.clearAccount(type, accountId, operationId)
    }

    override suspend fun clear(type: ChannelType, operationId: String) {
        database.withTransaction {
            val cleanupDao = database.channelCleanupDao()
            if (cleanupDao.getCompletedOperation(type) == operationId) return@withTransaction
            autoReplies?.clearChannel(type, operationId)
            database.commentDao().deleteByChannel(type)
            database.metricsDao().deleteByChannel(type)
            database.metricsDao().deleteFollowersByChannel(type)
            // Nhãn chủ đề (#67) suy ra từ bài của kênh, nên xoá cùng số liệu.
            database.postTopicDao().deleteByChannel(type)
            cleanupDao.deferProtectedPosts(type)
            database.forgetDeletedReceipts(receipts, type)
            database.postDao().deleteByChannel(type)
            database.draftDao().deleteByChannel(type)
            // Ghi dấu cùng giao dịch để việc thử lại không xoá dữ liệu tạo sau lần dọn này.
            cleanupDao.recordCompletion(ChannelCleanupReceipt(type, operationId))
        }
    }

    override suspend fun currentFacebookSession(expectedUserId: String?): String? =
        facebookSdk.currentSessionKey(expectedUserId)

    override suspend fun signOutFacebook(expectedSession: String) = facebookSdk.signOut(expectedSession)

    override suspend fun forceSignOutFacebook() = facebookSdk.forceSignOut()
}
