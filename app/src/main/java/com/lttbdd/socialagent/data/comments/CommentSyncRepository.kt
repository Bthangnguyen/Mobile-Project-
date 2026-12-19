package com.lttbdd.socialagent.data.comments

import com.lttbdd.socialagent.core.database.dao.CommentDao
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.database.entity.CommentEntity
import com.lttbdd.socialagent.core.model.ChannelAccount
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.CommentStatus
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.ConnectionStatus
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.data.model.OAuthToken
import com.lttbdd.socialagent.data.network.LinkedInCommentPermissions
import com.lttbdd.socialagent.data.social.CommentApiException
import com.lttbdd.socialagent.data.social.RemoteCommentPage
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.first

/** Kết quả đồng bộ; handedOff yêu cầu người dùng kiểm tra bài trực tiếp trên mạng xã hội. */
data class CommentSyncResult(
    val hasFailures: Boolean = false,
    val shouldRetry: Boolean = false,
    val handedOff: Boolean = false,
    val newComments: List<Comment> = emptyList(),
    internal val pendingIds: Map<String, Set<Pair<ChannelType, String>>> = emptyMap(),
)

/** Điểm gọi chung cho làm mới hộp thư và đồng bộ nền. */
fun interface CommentSync {
    suspend fun sync(): CommentSyncResult
}

internal interface CommentSyncAccounts {
    suspend fun connected(): List<ChannelAccount>

    suspend fun <T> withToken(account: ChannelAccount, action: suspend (OAuthToken) -> T): T?
}

/**
 * Đồng bộ bình luận cho các bài đã đăng có `remotePostId` (F6, Issue #42).
 *
 * - Xác định đúng tài khoản sở hữu bài từ khóa `v1:<uuid>:<sha256>` (cùng định dạng PR #116)
 *   hoặc `pageId_postId` của Facebook, không đoán chủ bài khi thiếu định danh.
 * - Kiểm tra lại token dưới cùng khóa với thao tác ghi Room để không ghi dữ liệu cũ sau khi ngắt kênh/đổi token.
 * - Không phụ thuộc trực tiếp vào `ChannelRepositoryImpl` hay `data/publishing`; DI nối qua [CommentSyncAccounts].
 */
internal class CommentSyncRepository(
    private val posts: PostDao,
    private val comments: CommentDao,
    private val accounts: CommentSyncAccounts,
    private val notifications: CommentNotificationPreferences,
    private val fetchPage: suspend (ChannelType, String, String, String?) -> RemoteCommentPage,
) : CommentSync {

    private val syncMutex = Mutex()

    override suspend fun sync(): CommentSyncResult = syncMutex.withLock {
        val postsByChannel = posts.getByStatus(listOf(PostStatus.PUBLISHED)).groupBy { it.channel }
        if (postsByChannel.isEmpty()) return@withLock CommentSyncResult()

        var hasFailures = false
        var shouldRetry = false
        var handedOff = false
        val newComments = mutableListOf<Comment>()
        val pendingIds = mutableMapOf<String, Set<Pair<ChannelType, String>>>()
        val connected = accounts.connected().filter { it.status != ConnectionStatus.DISCONNECTED }
        val published = postsByChannel.values.flatten().filter { it.remotePostId != null }

        for (post in published) {
            val v1Key = parseV1Key(post.idempotencyKey)
            if (post.channel == ChannelType.FACEBOOK &&
                v1Key == null &&
                FACEBOOK_POST.matches(post.remotePostId.orEmpty()) &&
                facebookPageId(post.remotePostId) == null
            ) {
                // ID chỉ gồm số và không có khóa v1 nên không xác định được Page; không thử token của bất kỳ Page nào.
                handedOff = true
            }
            if (post.channel == ChannelType.LINKEDIN && v1Key == null &&
                connected.any { it.type == ChannelType.LINKEDIN }
            ) {
                // Bài LinkedIn cũ chưa có khóa v1 không xác định được tài khoản đã đăng; chuyển bàn giao thủ công.
                handedOff = true
            }
        }

        for (account in connected) {
            val postIds = postsByChannel[account.type].orEmpty()
                .filter { post ->
                    val v1Key = parseV1Key(post.idempotencyKey)
                    when {
                        v1Key != null -> matchesV1Key(post.channel, v1Key, account.accountId)
                        account.type == ChannelType.FACEBOOK -> facebookPageId(post.remotePostId) == account.accountId
                        else -> false
                    }
                }
                .mapNotNull { it.remotePostId }
                .distinct()
                .filter { matchesAccount(account, it) }

            for (postId in postIds) {
                try {
                    val token = accounts.withToken(account) { it } ?: break
                    if (account.type == ChannelType.FACEBOOK && token.isFacebookProfile != false) break
                    if (account.type == ChannelType.LINKEDIN) {
                        if (!LinkedInCommentPermissions.canRead(account.accountId, token.scope)) {
                            handedOff = true
                            break
                        }
                    }
                    if (token.isExpired()) {
                        hasFailures = true
                        break
                    }
                    val scope = v1Fingerprint(account.type, postId, account.accountId)
                    val pending = notifications.pending(scope)
                    val ids = pending.orEmpty().toMutableSet()
                    val stored = try {
                        syncPost(account, token, postId, scope, pending != null, ids)
                    } finally {
                        // Kể cả khi trang sau lỗi, chỉ trả những ID đã có trong Room và còn quyền đọc.
                        if (ids.isNotEmpty()) {
                            accounts.withToken(account) { current ->
                                if (current == token) {
                                    val rows = comments.observe(account.type, postId).first().filter { it.id in ids }
                                    newComments += rows.map {
                                        Comment(it.id, it.channel, postId, it.authorName, it.text, it.createdAtMillis)
                                    }
                                    pendingIds[scope] = rows.mapTo(mutableSetOf()) { it.channel to it.id }
                                }
                            }
                        }
                    }
                    if (!stored) break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (account.type == ChannelType.LINKEDIN && e is CommentApiException && e.status == 403) {
                        handedOff = true
                        continue
                    }
                    hasFailures = true
                    shouldRetry = shouldRetry || e is IOException || (e is CommentApiException && e.retryable)
                }
            }
        }
        CommentSyncResult(hasFailures, shouldRetry, handedOff, newComments.distinctBy { it.channel to it.id }, pendingIds)
    }

    /** Chỉ ID pageId_postId hợp lệ mới mang sẵn định danh Page. */
    private fun facebookPageId(postId: String?): String? = postId
        ?.takeIf { FACEBOOK_POST.matches(it) && '_' in it }
        ?.substringBefore('_')

    private fun matchesAccount(account: ChannelAccount, postId: String): Boolean = when (account.type) {
        ChannelType.FACEBOOK -> FACEBOOK_POST.matches(postId) &&
            ('_' !in postId || postId.substringBefore('_') == account.accountId)
        ChannelType.LINKEDIN -> LINKEDIN_POST.matches(postId)
    }

    private suspend fun syncPost(
        account: ChannelAccount,
        token: OAuthToken,
        postId: String,
        scope: String,
        initialized: Boolean,
        pending: MutableSet<String>,
    ): Boolean {
        val seen = mutableSetOf<String>()
        val existingIds = comments.observe(account.type, postId).first().mapTo(mutableSetOf()) { it.id }
        var cursor: String? = null
        var previousIds: List<String>? = null
        do {
            val page = fetchPage(account.type, postId, token.accessToken, cursor)
            val ids = page.comments.map { it.id }
            val added = if (initialized) ids.toSet() - existingIds else emptySet()
            // Nếu máy chủ bỏ qua offset và lặp lại trang trước, kết thúc với lỗi thay vì lặp vô hạn.
            if (page.next != null && ids.isNotEmpty() && ids == previousIds) throw CommentApiException(false)
            previousIds = ids
            val stored = accounts.withToken(account) { current ->
                if (current != token) return@withToken false
                // Ghi trước ID để có thể khôi phục nếu tiến trình dừng ngay sau khi Room ghi xong.
                if (added.isNotEmpty()) notifications.updatePending(scope, added)
                if (page.comments.isNotEmpty()) {
                    comments.syncFromRemote(page.comments.map {
                        CommentEntity(
                            it.id,
                            account.type,
                            postId,
                            it.authorName,
                            it.text,
                            it.createdAtMillis,
                            null,
                            CommentStatus.NEW,
                        )
                    })
                }
                true
            }
            // Kết quả mạng đến sau khi ngắt kết nối hay đổi token không được ghi lại vào Room.
            if (stored != true) return false
            pending += added
            existingIds += ids
            cursor = page.next
            if (cursor != null && !seen.add(cursor)) throw CommentApiException(false)
        } while (cursor != null)
        if (!initialized) notifications.updatePending(scope, emptySet())
        return true
    }

    private data class V1Key(val nonce: String, val digest: String)

    private fun parseV1Key(key: String): V1Key? {
        val parts = key.split(':', limit = 3)
        if (parts.size != 3 || parts[0] != "v1" || !UUID_REGEX.matches(parts[1]) || !DIGEST_REGEX.matches(parts[2])) {
            return null
        }
        return V1Key(parts[1], parts[2])
    }

    private fun matchesV1Key(type: ChannelType, key: V1Key, accountId: String): Boolean =
        v1Fingerprint(type, key.nonce, accountId) == key.digest

    companion object {
        private val FACEBOOK_POST = Regex("[0-9]+(?:_[0-9]+)?")
        private val LINKEDIN_POST = Regex("urn:li:(?:share|ugcPost|activity):[0-9]+")
        private val UUID_REGEX = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
        private val DIGEST_REGEX = Regex("[0-9a-f]{64}")

        /** Tính dấu vân tay SHA-256 của khóa v1 (`v1:<uuid>:<fingerprint>`) khớp với PR #116. */
        internal fun v1Fingerprint(type: ChannelType, nonce: String, accountId: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest("${type.name}:$nonce:$accountId".toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
