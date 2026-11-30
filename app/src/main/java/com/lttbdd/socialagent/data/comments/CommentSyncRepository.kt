package com.lttbdd.socialagent.data.comments

import com.lttbdd.socialagent.core.database.dao.CommentDao
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.database.entity.CommentEntity
import com.lttbdd.socialagent.core.model.ChannelAccount
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.CommentStatus
import com.lttbdd.socialagent.core.model.ConnectionStatus
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.data.model.OAuthToken
import com.lttbdd.socialagent.data.repository.ChannelRepositoryImpl
import com.lttbdd.socialagent.data.social.CommentApiException
import com.lttbdd.socialagent.data.social.RemoteCommentPage
import com.lttbdd.socialagent.data.social.SocialCommentReader
import java.io.IOException
import com.lttbdd.socialagent.data.publishing.LinkedInPublishBindings
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Kết quả đồng bộ; handedOff yêu cầu người dùng kiểm tra bài trực tiếp trên mạng xã hội. */
data class CommentSyncResult(
    val hasFailures: Boolean = false,
    val shouldRetry: Boolean = false,
    val handedOff: Boolean = false,
)

/** Điểm gọi chung cho làm mới hộp thư và đồng bộ nền. */
fun interface CommentSync {
    suspend fun sync(): CommentSyncResult
}

internal interface CommentSyncAccounts {
    suspend fun connected(): List<ChannelAccount>

    suspend fun <T> withToken(account: ChannelAccount, action: suspend (OAuthToken) -> T): T?
}

@Singleton
internal class CommentSyncRepository(
    private val posts: PostDao,
    private val comments: CommentDao,
    private val accounts: CommentSyncAccounts,
    private val boundAccount: suspend (ChannelType, String) -> String?,
    private val fetchPage: suspend (ChannelType, String, String, String?) -> RemoteCommentPage,
) : CommentSync {
    @Inject constructor(
        posts: PostDao,
        comments: CommentDao,
        channels: ChannelRepositoryImpl,
        reader: SocialCommentReader,
        bindings: LinkedInPublishBindings,
    ) : this(posts, comments, object : CommentSyncAccounts {
        override suspend fun connected() = channels.getConnectedChannels().first()

        override suspend fun <T> withToken(account: ChannelAccount, action: suspend (OAuthToken) -> T): T? =
            channels.withConnectedAccountToken(account, action)
    }, bindings::accountId, reader::fetchPage)

    private val syncMutex = Mutex()

    override suspend fun sync(): CommentSyncResult = syncMutex.withLock {
        val postsByChannel = posts.getByStatus(listOf(PostStatus.PUBLISHED)).groupBy { it.channel }
        if (postsByChannel.isEmpty()) return@withLock CommentSyncResult()

        var hasFailures = false
        var shouldRetry = false
        var handedOff = false
        val connected = accounts.connected().filter { it.status != ConnectionStatus.DISCONNECTED }
        val published = postsByChannel.values.flatten().filter { it.remotePostId != null }
        val destinations = mutableMapOf<Pair<ChannelType, String>, String>()
        val unavailable = mutableSetOf<Pair<ChannelType, String>>()
        for (post in published) {
            val key = post.channel to post.idempotencyKey
            try {
                val destination = boundAccount(post.channel, post.idempotencyKey)
                if (destination != null) destinations[key] = destination
                if (post.channel == ChannelType.FACEBOOK && destination == null &&
                    FACEBOOK_POST.matches(post.remotePostId.orEmpty()) && facebookPageId(post.remotePostId) == null) {
                    // ID chỉ gồm số không xác định được Page; không thử token của bất kỳ Page nào.
                    unavailable += key
                    handedOff = true
                }
                if (post.channel == ChannelType.LINKEDIN &&
                    connected.none { it.type == post.channel && it.accountId == destination }) {
                    handedOff = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Facebook pageId_postId đã xác định được Page từ ID, vẫn đọc được khi kho lỗi.
                // ID Facebook chỉ có số và LinkedIn URN cần binding, không được đoán chủ bài.
                if (post.channel != ChannelType.FACEBOOK || facebookPageId(post.remotePostId) == null) unavailable += key
                hasFailures = true
                shouldRetry = shouldRetry || e is IOException
            }
        }
        for (account in connected) {
            val postIds = postsByChannel[account.type].orEmpty()
                .filter { post ->
                    val key = post.channel to post.idempotencyKey
                    key !in unavailable && when (val destination = destinations[key]) {
                        null -> account.type == ChannelType.FACEBOOK && facebookPageId(post.remotePostId) == account.accountId
                        else -> destination == account.accountId
                    }
                }
                .mapNotNull { it.remotePostId }.distinct().filter { matchesAccount(account, it) }
            for (postId in postIds) {
                try {
                    val token = accounts.withToken(account) { it } ?: break
                    if (account.type == ChannelType.FACEBOOK && token.isFacebookProfile != false) break
                    if (account.type == ChannelType.LINKEDIN) {
                        val scopes = token.scope.orEmpty().split(Regex("[,\\s]+")).toSet()
                        val readScope = if (account.accountId.startsWith("urn:li:organization")) {
                            "r_organization_social_feed"
                        } else {
                            "r_member_social_feed"
                        }
                        if (readScope !in scopes) {
                            handedOff = true
                            break
                        }
                    }
                    if (token.isExpired()) {
                        hasFailures = true
                        break
                    }
                    if (!syncPost(account, token, postId)) break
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
        CommentSyncResult(hasFailures, shouldRetry, handedOff)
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

    private suspend fun syncPost(account: ChannelAccount, token: OAuthToken, postId: String): Boolean {
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        var previousIds: List<String>? = null
        do {
            val page = fetchPage(account.type, postId, token.accessToken, cursor)
            val ids = page.comments.map { it.id }
            // Nếu máy chủ bỏ qua offset và lặp lại trang trước, kết thúc với lỗi thay vì lặp vô hạn.
            if (page.next != null && ids.isNotEmpty() && ids == previousIds) throw CommentApiException(false)
            previousIds = ids
            val stored = accounts.withToken(account) { current ->
                if (current != token) return@withToken false
                if (page.comments.isNotEmpty()) {
                    comments.syncFromRemote(page.comments.map {
                        CommentEntity(it.id, account.type, postId, it.authorName, it.text, it.createdAtMillis, null, CommentStatus.NEW)
                    })
                }
                true
            }
            // Kết quả mạng đến sau khi ngắt kết nối hay đổi token không được ghi lại vào Room.
            if (stored != true) return false
            cursor = page.next
            if (cursor != null && !seen.add(cursor)) throw CommentApiException(false)
        } while (cursor != null)
        return true
    }

    private companion object {
        val FACEBOOK_POST = Regex("[0-9]+(?:_[0-9]+)?")
        val LINKEDIN_POST = Regex("urn:li:(?:share|ugcPost|activity):[0-9]+")
    }
}
