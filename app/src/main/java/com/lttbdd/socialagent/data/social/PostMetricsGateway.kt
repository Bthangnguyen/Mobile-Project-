package com.lttbdd.socialagent.data.social

import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostMetrics
import com.lttbdd.socialagent.core.model.PostStatus
import javax.inject.Inject
import javax.inject.Singleton

/** Tái sử dụng đích tài khoản đã gắn vào khóa đăng bài #110, không chọn tài khoản đầu tiên. */
@Singleton
internal class PostMetricsGateway @Inject constructor(
    private val posts: PostDao,
    private val destinations: PublishDestinations,
    private val http: PublishHttp,
) {
    suspend fun fetch(channel: ChannelType, remotePostId: String): PostMetrics {
        val candidates = posts.getByStatus(listOf(PostStatus.PUBLISHED)).filter {
            it.channel == channel && it.remotePostId == remotePostId && it.idempotencyKey.startsWith("v1:")
        }
        val post = candidates.singleOrNull() ?: throw MetricsException(MetricsFailure.ACCOUNT)
        val owner = destinations.resolve(channel, post.idempotencyKey) ?: throw MetricsException(MetricsFailure.ACCOUNT)
        val reading = SocialPostMetricsApi(http).read(channel, remotePostId, owner.first, owner.second)
        val current = posts.getById(post.id)
        val currentOwner = destinations.resolve(channel, post.idempotencyKey)
        if (current != post || currentOwner != owner) throw MetricsException(MetricsFailure.ACCOUNT)
        return reading.toCompatibleSnapshot() ?: throw IncompletePostMetrics(reading)
    }
}
