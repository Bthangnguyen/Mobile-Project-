package com.lttbdd.socialagent.data.analytics

import com.lttbdd.socialagent.core.database.dao.MetricsDao
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.database.toEntity
import com.lttbdd.socialagent.core.database.toModel
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.core.social.SocialChannelClient
import com.lttbdd.socialagent.data.social.*
import kotlinx.coroutines.CancellationException
import java.io.IOException
import javax.inject.Inject

data class MetricsPost(val id: String, val remotePostId: String, val owner: String)
data class PostMetricsPage(val post: MetricsPost, val reading: PostMetricReading?)

interface PostMetricsSource {
    suspend fun cached(postId: String): PostMetricsPage
    suspend fun refresh(postId: String): PostMetricsPage
}

/** Chỉ lưu snapshot đầy đủ/tương thích. Phần dữ liệu thiếu chỉ hiển thị trong phiên xem #46. */
internal class PostMetricsRepository @Inject constructor(
    private val posts: PostDao,
    private val metrics: MetricsDao,
    private val clients: Set<@JvmSuppressWildcards SocialChannelClient>,
    private val destinations: PublishDestinations,
) : PostMetricsSource {
    override suspend fun cached(postId: String) = guarded {
        val (post, descriptor) = post(postId)
        val value = metrics.getLatest(post.channel, descriptor.remotePostId)?.toModel()?.let(PostMetricReading::fromSnapshot)
        PostMetricsPage(descriptor, value?.also { validate(it, post, descriptor.owner) })
    }

    override suspend fun refresh(postId: String) = guarded {
        val (post, descriptor) = post(postId)
        val client = clients.singleOrNull { it.type == post.channel } ?: throw MetricsException(MetricsFailure.UNSUPPORTED)
        val reading = try {
            PostMetricReading.fromSnapshot(client.fetchMetrics(descriptor.remotePostId))
        } catch (e: IncompletePostMetrics) {
            e.reading
        } catch (_: UnsupportedOperationException) {
            throw MetricsException(MetricsFailure.UNSUPPORTED)
        }
        validate(reading, post, descriptor.owner)
        if (posts.getById(postId) != post) throw MetricsException(MetricsFailure.ACCOUNT)
        reading.toCompatibleSnapshot()?.let { metrics.insert(it.toEntity()) }
        PostMetricsPage(descriptor, reading)
    }

    private suspend fun post(id: String): Pair<PostEntity, MetricsPost> {
        val post = posts.getById(id) ?: throw MetricsException(MetricsFailure.NOT_FOUND)
        val remote = post.remotePostId?.takeIf(String::isNotBlank) ?: throw MetricsException(MetricsFailure.UNSUPPORTED)
        if (post.status != PostStatus.PUBLISHED || !post.idempotencyKey.startsWith("v1:"))
            throw MetricsException(MetricsFailure.UNSUPPORTED)
        val owner = destinations.resolve(post.channel, post.idempotencyKey) ?: throw MetricsException(MetricsFailure.ACCOUNT)
        return post to MetricsPost(id, remote, owner.first)
    }

    private fun validate(reading: PostMetricReading, post: PostEntity, owner: String) {
        val signedLikeAllowed = reading.hasOrganicLikeAdjustment && owner.matches(Regex("urn:li:organization:[0-9]+"))
        if (reading.channel != post.channel || reading.remotePostId != post.remotePostId ||
            (reading.interactions != null && reading.interactions < 0 && !signedLikeAllowed) ||
            listOfNotNull(reading.comments, reading.shares, reading.impressions).any { it < 0 })
            throw MetricsException(MetricsFailure.INVALID_RESPONSE)
    }

    private suspend fun <T> guarded(block: suspend () -> T): T = try { block()
    } catch (e: CancellationException) { throw e
    } catch (e: MetricsException) { throw e
    } catch (_: IOException) { throw MetricsException(MetricsFailure.NETWORK)
    } catch (_: Exception) { throw MetricsException(MetricsFailure.STORAGE) }
}
