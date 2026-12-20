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

    /**
     * Mọi bài thật đã đăng còn lưu trên máy (không giới hạn [RoomTopPostsSource.WINDOW_DAYS] ngày).
     * Dùng để bỏ khỏi cache các gợi ý dựa trên bài đã bị xoá, ví dụ sau khi ngắt kết nối kênh.
     */
    suspend fun publishedPostKeys(): Set<OwnPostKey>
}

/**
 * Đọc offline từ Room, không gọi API mạng xã hội:
 * - Chỉ bài thật đã đăng (`PUBLISHED`, có `remotePostId`, không phải bài Demo) trong [WINDOW_DAYS] ngày gần nhất,
 *   tính theo [publishedAtMillis] (không theo `updatedAtMillis`, vì trường đó đổi khi đối soát muộn).
 * - Chỉ bài có link bài gốc mở được ([safeHttpUrl]); bài không có link bị loại trước khi xếp hạng.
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
            .filter { it.isRealPublishedPost() && it.publishedAtMillis() >= since }
            .groupBy { it.channel to it.remotePostId!! }
            .values
            .map { group -> group.maxBy { it.updatedAtMillis } }
        if (posts.isEmpty()) return emptyList()

        val latest = metricsDao.observeLatestPerPost().first().associateBy { it.channel to it.remotePostId }
        val texts = draftDao.observeAll().first().associate { it.id to it.text }
        val candidates = posts.mapNotNull { post ->
            val remoteId = post.remotePostId!!
            val link = safeHttpUrl(post.url) ?: return@mapNotNull null
            val metrics = latest[post.channel to remoteId]?.toModel()
                ?.takeIf { it.isValidFor(post.channel, remoteId) }
                ?: return@mapNotNull null
            val excerpt = post.draftId?.let { texts[it] }?.let { excerptOf(it) } ?: return@mapNotNull null
            Candidate(post, remoteId, link, excerpt, metrics)
        }
        if (candidates.isEmpty()) return emptyList()

        val snapshot = DashboardSnapshot(
            trackedPosts = candidates.map { candidate ->
                TrackedPostSnapshot(
                    channel = candidate.post.channel,
                    remotePostId = candidate.remoteId,
                    excerpt = candidate.excerpt,
                    url = candidate.link,
                    publishedAtMillis = candidate.post.publishedAtMillis(),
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
                remotePostId = candidate.remoteId,
                excerpt = candidate.excerpt,
                url = candidate.link,
                likes = item.likes,
                comments = item.comments,
                shares = item.shares,
                engagementRatePercent = item.engagementRatePercent,
            )
        }
    }

    override suspend fun publishedPostKeys(): Set<OwnPostKey> =
        postDao.observeAll().first()
            .filter { it.isRealPublishedPost() }
            .mapTo(HashSet()) { OwnPostKey(it.channel, it.remotePostId!!) }

    private class Candidate(
        val post: PostEntity,
        val remoteId: String,
        val link: String,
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

        /**
         * Thời điểm bài được đăng, dùng cho khung [WINDOW_DAYS] ngày.
         *
         * Lấy `attemptStartedAtMillis`: hàng đợi ghi mốc này ngay trước khi gọi API của lần đăng đã lên kênh
         * (`PostDao.claimForPublishing`). Đăng thành công, người dùng xác nhận thủ công
         * (`resolveUnknownAsPublished`) hay đối soát tự động (`resolveUnknownByReconcile`) đều không ghi đè mốc này,
         * khác với `updatedAtMillis` (bị đặt bằng thời điểm xác nhận/đối soát). Bản ghi cũ thiếu mốc thì dùng
         * `createdAtMillis`: không bao giờ muộn hơn lúc đăng thật, nên bài cũ không bị tính là bài mới.
         */
        internal fun PostEntity.publishedAtMillis(): Long = attemptStartedAtMillis ?: createdAtMillis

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
