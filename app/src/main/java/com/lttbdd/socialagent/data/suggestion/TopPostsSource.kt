package com.lttbdd.socialagent.data.suggestion

import com.lttbdd.socialagent.core.database.dao.DraftDao
import com.lttbdd.socialagent.core.database.dao.MetricsDao
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.database.toModel
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostMetrics
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.data.analytics.DashboardAggregator
import com.lttbdd.socialagent.data.analytics.DashboardPeriod
import com.lttbdd.socialagent.data.analytics.DashboardSnapshot
import com.lttbdd.socialagent.data.analytics.TopPostSort
import com.lttbdd.socialagent.data.analytics.TrackedPostSnapshot
import com.lttbdd.socialagent.data.demo.DEMO_PUBLISH_KEY_PREFIX
import kotlinx.coroutines.flow.first

/** Các bài hiệu quả nhất của người dùng, làm nguồn cho gợi ý topic (#61). */
interface TopPostsSource {
    suspend fun topPosts(): List<TopPost>
}

/**
 * Đọc offline từ Room, không gọi API mạng xã hội:
 * - Chỉ bài thật đã đăng (`PUBLISHED`, có `remotePostId`, không phải bài Demo) trong [WINDOW_DAYS] ngày gần nhất.
 *   Thời điểm đăng là `updatedAtMillis` (như Dashboard #48: bài đã đăng không bị cập nhật thêm).
 * - Số liệu là bản mới nhất mỗi bài (#47); bỏ bài chưa có số liệu, số liệu âm, hoặc đã mất nội dung bản nháp.
 * - Xếp hạng bằng chính [DashboardAggregator] với [TopPostSort.BY_ENGAGEMENT_RATE] để không có hai công thức:
 *   bài có tỉ lệ tương tác (có lượt hiển thị) xếp trước theo tỉ lệ, còn lại theo tổng thích + bình luận + chia sẻ.
 */
class RoomTopPostsSource(
    private val postDao: PostDao,
    private val draftDao: DraftDao,
    private val metricsDao: MetricsDao,
    private val now: () -> Long = System::currentTimeMillis,
) : TopPostsSource {

    override suspend fun topPosts(): List<TopPost> {
        val nowMillis = now()
        val since = nowMillis - WINDOW_DAYS * DAY_MILLIS
        val posts = postDao.observeAll().first()
            .filter { it.isRealPublishedPost() && it.updatedAtMillis >= since }
            .groupBy { it.channel to it.remotePostId!! }
            .values
            .map { group -> group.maxBy { it.updatedAtMillis } }
        if (posts.isEmpty()) return emptyList()

        val latest = metricsDao.observeLatestPerPost().first().associateBy { it.channel to it.remotePostId }
        val texts = draftDao.observeAll().first().associate { it.id to it.text }
        val candidates = posts.mapNotNull { post ->
            val remoteId = post.remotePostId!!
            val metrics = latest[post.channel to remoteId]?.toModel()
                ?.takeIf { it.isValidFor(post.channel, remoteId) }
                ?: return@mapNotNull null
            val excerpt = post.draftId?.let { texts[it] }?.let { excerptOf(it) } ?: return@mapNotNull null
            Candidate(post, remoteId, excerpt, metrics)
        }
        if (candidates.isEmpty()) return emptyList()

        val snapshot = DashboardSnapshot(
            trackedPosts = candidates.map { candidate ->
                TrackedPostSnapshot(
                    channel = candidate.post.channel,
                    remotePostId = candidate.remoteId,
                    excerpt = candidate.excerpt,
                    url = candidate.post.url,
                    publishedAtMillis = candidate.post.updatedAtMillis,
                    latestMetrics = candidate.metrics,
                    history = listOf(candidate.metrics),
                )
            },
        )
        val ranked = DashboardAggregator.aggregate(
            snapshot = snapshot,
            selectedChannel = null,
            period = DashboardPeriod.LAST_12_WEEKS,
            topPostSort = TopPostSort.BY_ENGAGEMENT_RATE,
            nowMillis = nowMillis,
            topPostLimit = MAX_POSTS,
        ).topPosts
        val byKey = candidates.associateBy { it.post.channel to it.remoteId }
        return ranked.mapIndexed { index, item ->
            val candidate = byKey.getValue(item.channel to item.remotePostId)
            TopPost(
                id = "p${index + 1}",
                channel = item.channel,
                excerpt = candidate.excerpt,
                url = candidate.post.url?.takeIf { it.startsWith("https://") || it.startsWith("http://") },
                likes = item.likes,
                comments = item.comments,
                shares = item.shares,
                engagementRatePercent = item.engagementRatePercent,
            )
        }
    }

    private class Candidate(
        val post: PostEntity,
        val remoteId: String,
        val excerpt: String,
        val metrics: PostMetrics,
    )

    companion object {
        const val MAX_POSTS = 5
        const val WINDOW_DAYS = 90L
        const val MAX_EXCERPT_CHARS = 500
        private const val DAY_MILLIS = 24L * 60 * 60 * 1000

        /** Gọn khoảng trắng và cắt ngắn nội dung bài; rỗng thì trả null. */
        internal fun excerptOf(text: String): String? = RssTrendParser.clean(text, MAX_EXCERPT_CHARS)

        private fun PostEntity.isRealPublishedPost(): Boolean =
            status == PostStatus.PUBLISHED &&
                !remotePostId.isNullOrBlank() &&
                !idempotencyKey.startsWith(DEMO_PUBLISH_KEY_PREFIX)

        private fun PostMetrics.isValidFor(expectedChannel: ChannelType, expectedPostId: String): Boolean =
            channel == expectedChannel &&
                remotePostId == expectedPostId &&
                likes >= 0 &&
                comments >= 0 &&
                shares >= 0 &&
                (impressions == null || impressions >= 0)
    }
}
