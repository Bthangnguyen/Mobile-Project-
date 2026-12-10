package com.lttbdd.socialagent.data.comments

import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.ConnectionStatus
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.core.social.SocialChannelClient
import com.lttbdd.socialagent.data.model.OAuthToken
import com.lttbdd.socialagent.data.network.LinkedInCommentPermissions
import com.lttbdd.socialagent.data.social.SocialCommentReplyApi

/** Gắn bài, bình luận và tài khoản tại tầng repository trước khi gọi client mạng. */
internal class BoundCommentReplyGateway(
    private val posts: PostDao,
    private val accounts: CommentSyncAccounts,
    private val clients: Set<SocialChannelClient>,
    private val api: SocialCommentReplyApi,
) : CommentReplyGateway, AutomaticCommentReplyGateway {
    override suspend fun accountId(comment: Comment): String = withOwner(comment) { _, _, accountId -> accountId }

    override suspend fun delivery(comment: Comment): ReplyDelivery = withOwner(comment) { actor, token, _ ->
        if (comment.channel == ChannelType.LINKEDIN &&
            (!LinkedInCommentPermissions.isRootPostUrn(comment.remotePostId) ||
                !LinkedInCommentPermissions.canReply(actor, token.scope))
        ) ReplyDelivery.HANDED_OFF else ReplyDelivery.API
    }

    override suspend fun postText(comment: Comment): String = withOwner(comment) { _, token, _ ->
        api.postText(comment, token.accessToken)
    }

    override fun clientFor(comment: Comment): SocialChannelClient {
        val base = clients.singleOrNull { it.type == comment.channel }
            ?: throw CommentReplyException(ReplyFailure.ACCOUNT)
        // Hợp đồng reply(id, text) được giữ nguyên. Ngữ cảnh của riêng bình luận nằm trong adapter này.
        return object : SocialChannelClient by base {
            override suspend fun reply(commentId: String, text: String) {
                require(commentId == comment.id && text.isNotBlank())
                withOwner(comment, sending = true) { actor, token, _ ->
                    api.reply(comment, actor, token.accessToken, text)
                }
            }
        }
    }

    override fun clientForAutomatic(comment: Comment, accountId: String, beforeSend: suspend () -> Unit): SocialChannelClient {
        val base = clients.singleOrNull { it.type == comment.channel }
            ?: throw CommentReplyException(ReplyFailure.ACCOUNT)
        return object : SocialChannelClient by base {
            override suspend fun reply(commentId: String, text: String) {
                require(commentId == comment.id && text.isNotBlank())
                withOwner(comment, sending = true) { actor, token, ownerId ->
                    if (ownerId != accountId) throw CommentReplyException(ReplyFailure.ACCOUNT)
                    // Không gọi base.reply(): base có thể còn delegate sang Fake.
                    api.reply(comment, actor, token.accessToken, text) {
                        if (token.isExpired()) throw CommentReplyException(ReplyFailure.ACCOUNT)
                        beforeSend()
                    }
                }
            }
        }
    }

    private suspend fun <T : Any> withOwner(
        comment: Comment,
        sending: Boolean = false,
        action: suspend (String, OAuthToken, String) -> T,
    ): T {
        val validPost = when (comment.channel) {
            ChannelType.FACEBOOK -> FACEBOOK_POST.matches(comment.remotePostId)
            ChannelType.LINKEDIN -> LINKEDIN_POST.matches(comment.remotePostId)
        }
        if (!validPost) throw CommentReplyException(ReplyFailure.POST_UNAVAILABLE)
        val related = posts.getByStatus(listOf(PostStatus.PUBLISHED)).filter {
            it.channel == comment.channel && it.remotePostId == comment.remotePostId
        }
        val candidates = accounts.connected().filter { account ->
            account.type == comment.channel && account.status == ConnectionStatus.CONNECTED && related.any { post ->
                val key = post.idempotencyKey.split(':')
                if (post.idempotencyKey.startsWith("v1:")) {
                    key.size == 3 && NONCE.matches(key[1]) &&
                        key[2] == CommentSyncRepository.v1Fingerprint(account.type, key[1], account.accountId)
                } else {
                    !post.idempotencyKey.startsWith("demo:") &&
                        account.type == ChannelType.FACEBOOK && '_' in comment.remotePostId &&
                        comment.remotePostId.substringBefore('_') == account.accountId
                }
            }
        }
        val owner = candidates.singleOrNull() ?: throw CommentReplyException(ReplyFailure.ACCOUNT)
        if (owner.type == ChannelType.FACEBOOK && '_' in comment.remotePostId &&
            comment.remotePostId.substringBefore('_') != owner.accountId
        ) throw CommentReplyException(ReplyFailure.ACCOUNT)
        return accounts.withToken(owner) { token ->
            if (token.isExpired() || token.accessToken.isBlank() ||
                (owner.type == ChannelType.FACEBOOK && token.isFacebookProfile != false)
            ) throw CommentReplyException(ReplyFailure.ACCOUNT)
            if (sending) {
                if (owner.type == ChannelType.LINKEDIN &&
                    (!LinkedInCommentPermissions.isRootPostUrn(comment.remotePostId) ||
                        !LinkedInCommentPermissions.canReply(owner.accountId, token.scope))
                ) throw CommentReplyException(ReplyFailure.HANDED_OFF)
                if (owner.type == ChannelType.FACEBOOK &&
                    ("pages_manage_engagement" !in token.scope.orEmpty().split(Regex("[,\\s]+")) ||
                        (token.pageTasks != null && !token.pageTasks.containsAll(FACEBOOK_REPLY_TASKS)))
                ) throw CommentReplyException(ReplyFailure.PERMISSION)
            }
            val actor = if (owner.type == ChannelType.LINKEDIN) {
                // Actor không phải Member chỉ được xem/bàn giao; kiểm tra canReply ở trên chặn POST.
                LinkedInCommentPermissions.memberActor(owner.accountId) ?: owner.accountId
            } else owner.accountId
            action(actor, token, owner.accountId)
        } ?: throw CommentReplyException(ReplyFailure.ACCOUNT)
    }

    private companion object {
        // Cùng policy với ChannelCapabilityEvaluator; null là chưa biết, danh sách rỗng là thiếu task.
        val FACEBOOK_REPLY_TASKS = setOf("MODERATE", "CREATE_CONTENT")
        val FACEBOOK_POST = Regex("[0-9]+(?:_[0-9]+)?")
        val LINKEDIN_POST = Regex("urn:li:(?:share|ugcPost|activity):[0-9]+")
        val NONCE = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    }
}
