package com.lttbdd.socialagent.data.analytics

import com.lttbdd.socialagent.core.database.entity.FollowerSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.MetricsSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.data.demo.DEMO_PUBLISH_KEY_PREFIX
import java.util.concurrent.TimeUnit

/** Tổng hợp số liệu tương tác trong một cửa sổ 7 ngày. */
data class WeeklyPeriodStats(
    val postCount: Int,
    val totalLikes: Int,
    val totalComments: Int,
    val totalShares: Int,
    val totalImpressions: Int?,
) {
    val totalInteractions: Int
        get() = totalLikes + totalComments + totalShares
}

/** Biến động follower của một kênh trong tuần hiện tại so với mốc trước đó. */
data class ChannelFollowerDelta(
    val channel: ChannelType,
    val latestFollowers: Int,
    val previousFollowers: Int?,
    val delta: Int?,
)

/** Tóm tắt một bài đăng nổi bật trong tuần để đưa vào dữ liệu phân tích cho AI. */
data class TopPostSummary(
    val channel: ChannelType,
    val remotePostId: String,
    val likes: Int,
    val comments: Int,
    val shares: Int,
    val impressions: Int?,
    val excerpt: String?,
) {
    val totalInteractions: Int
        get() = likes + comments + shares
}

/**
 * Bản tổng hợp dữ liệu 7 ngày gần nhất so với 7 ngày liền trước để AI viết báo cáo tuần (#68).
 * Luôn loại trừ bài Demo (`demo:v1:`).
 */
data class WeeklyMetricsDigest(
    val windowStartMillis: Long,
    val windowEndMillis: Long,
    val currentWeek: WeeklyPeriodStats,
    val previousWeek: WeeklyPeriodStats?,
    val followerDeltas: List<ChannelFollowerDelta>,
    val topPosts: List<TopPostSummary>,
    val hasSufficientData: Boolean,
) {
    /** Có ít nhất một mốc đối chiếu từ 7 ngày liền trước (số liệu bài hoặc follower). */
    val hasPreviousWeekData: Boolean
        get() = previousWeek != null || followerDeltas.any { it.previousFollowers != null }
}

/**
 * Bộ tổng hợp thuần (pure, tất định) dữ liệu tăng trưởng 7 ngày gần nhất so với 7 ngày liền trước.
 *
 * - Chỉ tính bài đã đăng thật ([PostStatus.PUBLISHED], có `remotePostId`) và loại trừ mọi bài Demo
 *   (`idempotencyKey` bắt đầu bằng [DEMO_PUBLISH_KEY_PREFIX]).
 * - Không gọi mạng hay truy cập DB trực tiếp; nhận snapshot đã đọc từ Room để dễ kiểm thử đơn vị.
 */
object WeeklyMetricsDigestBuilder {

    /** Độ dài một tuần (7 ngày). */
    val WEEK_MILLIS: Long = TimeUnit.DAYS.toMillis(7)

    /** Độ dài tối đa của trích đoạn nội dung bài gửi kèm vào bản tổng hợp. */
    const val MAX_EXCERPT_LENGTH = 160

    /** Số bài nổi bật tối đa đưa vào bản tổng hợp tuần. */
    const val MAX_TOP_POSTS = 5

    private const val DEMO_REMOTE_ID_PREFIX = "demo-"

    fun build(
        nowMillis: Long,
        posts: List<PostEntity>,
        latestSnapshots: List<MetricsSnapshotEntity>,
        windowSnapshots: List<MetricsSnapshotEntity>,
        followerHistoryByChannel: Map<ChannelType, List<FollowerSnapshotEntity>>,
        draftTextById: Map<String, String> = emptyMap(),
    ): WeeklyMetricsDigest {
        val currentStart = nowMillis - WEEK_MILLIS
        val previousStart = currentStart - WEEK_MILLIS

        // Thu thập khoá của bài Demo để loại hoàn toàn khỏi snapshot số liệu.
        val demoPostKeys = posts
            .asSequence()
            .filter { it.isDemoPost() }
            .mapNotNull { post -> post.remotePostId?.let { post.channel to it } }
            .toSet()

        val realPublishedPosts = posts.filter { post ->
            post.status == PostStatus.PUBLISHED &&
                !post.remotePostId.isNullOrBlank() &&
                !post.isDemoPost()
        }
        val postByKey = realPublishedPosts.associateBy { it.channel to it.remotePostId!! }

        // Gộp snapshot trong cửa sổ 14 ngày với latestSnapshots (chỉ giữ bản trong [previousStart, nowMillis))
        // và loại bỏ mọi snapshot thuộc bài Demo.
        val validSnapshots = (windowSnapshots + latestSnapshots)
            .asSequence()
            .filter { it.capturedAtMillis in previousStart until nowMillis }
            .filterNot { snapshot ->
                (snapshot.channel to snapshot.remotePostId) in demoPostKeys ||
                    snapshot.remotePostId.startsWith(DEMO_PUBLISH_KEY_PREFIX) ||
                    snapshot.remotePostId.startsWith(DEMO_REMOTE_ID_PREFIX)
            }
            .distinctBy { Triple(it.channel, it.remotePostId, it.capturedAtMillis) }
            .toList()

        val currentSnapshotsByPost = latestPerPostInWindow(validSnapshots, currentStart, nowMillis)
        val previousSnapshotsByPost = latestPerPostInWindow(validSnapshots, previousStart, currentStart)

        val currentPostsInWindow = realPublishedPosts.filter { it.createdAtMillis in currentStart until nowMillis }
        val previousPostsInWindow = realPublishedPosts.filter { it.createdAtMillis in previousStart until currentStart }

        val currentPostCount = if (currentPostsInWindow.isNotEmpty()) {
            currentPostsInWindow.size
        } else {
            currentSnapshotsByPost.size
        }
        val currentWeek = aggregatePeriod(currentPostCount, currentSnapshotsByPost.values)

        val previousWeek = if (previousPostsInWindow.isEmpty() && previousSnapshotsByPost.isEmpty()) {
            null
        } else {
            val previousPostCount = if (previousPostsInWindow.isNotEmpty()) {
                previousPostsInWindow.size
            } else {
                previousSnapshotsByPost.size
            }
            aggregatePeriod(previousPostCount, previousSnapshotsByPost.values)
        }

        val followerDeltas = buildFollowerDeltas(
            followerHistoryByChannel = followerHistoryByChannel,
            previousStart = previousStart,
            currentStart = currentStart,
            nowMillis = nowMillis,
        )

        val topPosts = currentSnapshotsByPost.values
            .sortedWith(
                compareByDescending<MetricsSnapshotEntity> { it.likes + it.comments + it.shares }
                    .thenByDescending { it.likes }
                    .thenBy { it.remotePostId },
            )
            .take(MAX_TOP_POSTS)
            .map { snapshot ->
                val post = postByKey[snapshot.channel to snapshot.remotePostId]
                val rawText = post?.draftId?.let { draftTextById[it] }
                TopPostSummary(
                    channel = snapshot.channel,
                    remotePostId = snapshot.remotePostId,
                    likes = snapshot.likes,
                    comments = snapshot.comments,
                    shares = snapshot.shares,
                    impressions = snapshot.impressions,
                    excerpt = rawText?.let(::cleanExcerpt),
                )
            }

        val hasSufficientData = currentWeek.postCount > 0 ||
            currentSnapshotsByPost.isNotEmpty() ||
            followerDeltas.isNotEmpty()

        return WeeklyMetricsDigest(
            windowStartMillis = currentStart,
            windowEndMillis = nowMillis,
            currentWeek = currentWeek,
            previousWeek = previousWeek,
            followerDeltas = followerDeltas,
            topPosts = topPosts,
            hasSufficientData = hasSufficientData,
        )
    }

    private fun PostEntity.isDemoPost(): Boolean = idempotencyKey.startsWith(DEMO_PUBLISH_KEY_PREFIX)

    private fun latestPerPostInWindow(
        snapshots: List<MetricsSnapshotEntity>,
        startMillis: Long,
        endMillis: Long,
    ): Map<Pair<ChannelType, String>, MetricsSnapshotEntity> {
        val result = linkedMapOf<Pair<ChannelType, String>, MetricsSnapshotEntity>()
        for (snapshot in snapshots) {
            if (snapshot.capturedAtMillis !in startMillis until endMillis) continue
            val key = snapshot.channel to snapshot.remotePostId
            val existing = result[key]
            if (existing == null || snapshot.capturedAtMillis > existing.capturedAtMillis ||
                (snapshot.capturedAtMillis == existing.capturedAtMillis && snapshot.id > existing.id)
            ) {
                result[key] = snapshot
            }
        }
        return result
    }

    private fun aggregatePeriod(
        postCount: Int,
        snapshots: Collection<MetricsSnapshotEntity>,
    ): WeeklyPeriodStats {
        var likes = 0
        var comments = 0
        var shares = 0
        var impressionsSum = 0
        var hasImpressions = false
        for (snapshot in snapshots) {
            likes += snapshot.likes
            comments += snapshot.comments
            shares += snapshot.shares
            snapshot.impressions?.let {
                impressionsSum += it
                hasImpressions = true
            }
        }
        return WeeklyPeriodStats(
            postCount = postCount,
            totalLikes = likes,
            totalComments = comments,
            totalShares = shares,
            totalImpressions = if (hasImpressions) impressionsSum else null,
        )
    }

    private fun buildFollowerDeltas(
        followerHistoryByChannel: Map<ChannelType, List<FollowerSnapshotEntity>>,
        previousStart: Long,
        currentStart: Long,
        nowMillis: Long,
    ): List<ChannelFollowerDelta> = followerHistoryByChannel
        .entries
        .sortedBy { it.key.ordinal }
        .mapNotNull { (channel, history) ->
            val sorted = history
                .filter { it.capturedAtMillis < nowMillis }
                .sortedWith(compareBy<FollowerSnapshotEntity> { it.capturedAtMillis }.thenBy { it.id })
            val currentWindow = sorted.filter { it.capturedAtMillis >= currentStart }
            val latest = currentWindow.lastOrNull() ?: return@mapNotNull null

            val baseline = sorted.lastOrNull { it.capturedAtMillis in previousStart until currentStart }
                ?: currentWindow.firstOrNull()?.takeIf { currentWindow.size >= 2 }

            ChannelFollowerDelta(
                channel = channel,
                latestFollowers = latest.followers,
                previousFollowers = baseline?.followers,
                delta = baseline?.let { latest.followers - it.followers },
            )
        }

    private fun cleanExcerpt(text: String): String? {
        val collapsed = text
            .replace(Regex("[\\p{Cntrl}&&[^\n\t]]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (collapsed.isEmpty()) return null
        return if (collapsed.length <= MAX_EXCERPT_LENGTH) {
            collapsed
        } else {
            collapsed.take(MAX_EXCERPT_LENGTH - 1).trimEnd() + "…"
        }
    }
}
