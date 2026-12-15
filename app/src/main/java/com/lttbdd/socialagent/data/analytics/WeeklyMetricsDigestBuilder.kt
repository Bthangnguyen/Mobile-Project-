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

/** Biến động follower của một kênh trong tuần hiện tại so với mốc đối chiếu. */
data class ChannelFollowerDelta(
    val channel: ChannelType,
    val latestFollowers: Int,
    /** Số follower ở mốc 7 ngày liền trước (`[previousStart, currentStart)`); `null` nếu chưa có dữ liệu tuần trước. */
    val previousFollowers: Int?,
    /** Chênh lệch so với [previousFollowers]; `null` nếu chưa có mốc tuần trước. */
    val delta: Int?,
    /** Số follower ở mốc đầu tuần hiện tại (chỉ có khi chưa có mốc tuần trước nhưng có >= 2 snapshot trong tuần này). */
    val currentWeekStartFollowers: Int? = null,
    /** Chênh lệch nội bộ trong tuần hiện tại (`latestFollowers - currentWeekStartFollowers`). */
    val intraWeekDelta: Int? = null,
) {
    /** `true` chỉ khi có mốc đối chiếu thực sự từ cửa sổ 7 ngày liền trước. */
    val hasPreviousWeekBaseline: Boolean
        get() = previousFollowers != null
}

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
    /** Có ít nhất một mốc đối chiếu thực sự từ 7 ngày liền trước (số liệu bài hoặc follower tuần trước). */
    val hasPreviousWeekData: Boolean
        get() = previousWeek != null || followerDeltas.any { it.hasPreviousWeekBaseline }
}

/**
 * Bộ tổng hợp thuần (pure, tất định) dữ liệu tăng trưởng 7 ngày gần nhất so với 7 ngày liền trước.
 *
 * - Chỉ tính bài đã đăng thật ([PostStatus.PUBLISHED], có `remotePostId`) và loại trừ mọi bài Demo
 *   (`idempotencyKey` bắt đầu bằng [DEMO_PUBLISH_KEY_PREFIX]).
 * - Số bài đăng mỗi kỳ tính theo thời điểm xuất bản thực tế (`updatedAtMillis`), không dùng thời điểm
 *   đưa vào hàng đợi (`createdAtMillis`) và không thay bằng số bài có snapshot.
 * - Tương tác mỗi kỳ tính theo mức tăng (delta) giữa snapshot cuối kỳ và snapshot mốc trước kỳ của từng bài,
 *   tránh cộng dồn bộ đếm tích lũy của bài cũ qua nhiều tuần.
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

    private data class PostPeriodDelta(
        val channel: ChannelType,
        val remotePostId: String,
        val likes: Int,
        val comments: Int,
        val shares: Int,
        val impressions: Int?,
    ) {
        val totalInteractions: Int
            get() = likes + comments + shares
    }

    fun build(
        nowMillis: Long,
        posts: List<PostEntity>,
        latestSnapshots: List<MetricsSnapshotEntity>,
        windowSnapshots: List<MetricsSnapshotEntity>,
        followerHistoryByChannel: Map<ChannelType, List<FollowerSnapshotEntity>>,
        draftTextById: Map<String, String> = emptyMap(),
        baselineSnapshots: List<MetricsSnapshotEntity> = emptyList(),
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

        // Gộp toàn bộ snapshot hợp lệ trước nowMillis (gồm cả mốc baseline trước previousStart)
        // và loại bỏ mọi snapshot thuộc bài Demo.
        val validSnapshots = (baselineSnapshots + windowSnapshots + latestSnapshots)
            .asSequence()
            .filter { it.capturedAtMillis < nowMillis }
            .filterNot { snapshot ->
                (snapshot.channel to snapshot.remotePostId) in demoPostKeys ||
                    snapshot.remotePostId.startsWith(DEMO_PUBLISH_KEY_PREFIX) ||
                    snapshot.remotePostId.startsWith(DEMO_REMOTE_ID_PREFIX)
            }
            .sortedWith(
                compareBy<MetricsSnapshotEntity> { it.capturedAtMillis }
                    .thenByDescending { it.id },
            )
            .distinctBy { Triple(it.channel, it.remotePostId, it.capturedAtMillis) }
            .toList()

        val currentSnapshotsByPost = latestPerPostInWindow(validSnapshots, currentStart, nowMillis)
        val previousSnapshotsByPost = latestPerPostInWindow(validSnapshots, previousStart, currentStart)

        val currentDeltasByPost = computePeriodDeltas(
            snapshots = validSnapshots,
            endSnapshotsByPost = currentSnapshotsByPost,
            periodStart = currentStart,
            periodEnd = nowMillis,
            postByKey = postByKey,
        )
        val previousDeltasByPost = computePeriodDeltas(
            snapshots = validSnapshots,
            endSnapshotsByPost = previousSnapshotsByPost,
            periodStart = previousStart,
            periodEnd = currentStart,
            postByKey = postByKey,
        )

        // Đếm số bài đăng theo thời điểm xuất bản thực tế (updatedAtMillis), không dùng createdAtMillis
        // (lúc enqueue vào hàng đợi) và không dùng số bài có snapshot để thay thế.
        val currentPostsInWindow = realPublishedPosts.filter { it.publishedAtMillis() in currentStart until nowMillis }
        val previousPostsInWindow = realPublishedPosts.filter { it.publishedAtMillis() in previousStart until currentStart }
        val currentPublishedKeys = currentPostsInWindow.mapTo(hashSetOf()) { it.channel to it.remotePostId!! }

        val currentWeek = aggregatePeriod(currentPostsInWindow.size, currentDeltasByPost.values)

        val previousWeek = if (previousPostsInWindow.isEmpty() && previousSnapshotsByPost.isEmpty()) {
            null
        } else {
            aggregatePeriod(previousPostsInWindow.size, previousDeltasByPost.values)
        }

        val followerDeltas = buildFollowerDeltas(
            followerHistoryByChannel = followerHistoryByChannel,
            previousStart = previousStart,
            currentStart = currentStart,
            nowMillis = nowMillis,
        )

        val topPosts = currentDeltasByPost.entries
            .asSequence()
            .filter { (key, delta) ->
                delta.totalInteractions > 0 || (delta.impressions ?: 0) > 0 || key in currentPublishedKeys
            }
            .map { it.value }
            .sortedWith(
                compareByDescending<PostPeriodDelta> { it.totalInteractions }
                    .thenByDescending { it.likes }
                    .thenBy { it.remotePostId },
            )
            .take(MAX_TOP_POSTS)
            .map { delta ->
                val post = postByKey[delta.channel to delta.remotePostId]
                val rawText = post?.draftId?.let { draftTextById[it] }
                TopPostSummary(
                    channel = delta.channel,
                    remotePostId = delta.remotePostId,
                    likes = delta.likes,
                    comments = delta.comments,
                    shares = delta.shares,
                    impressions = delta.impressions,
                    excerpt = rawText?.let(::cleanExcerpt),
                )
            }
            .toList()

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

    /** Thời điểm xuất bản thực tế: PublishQueueRepository cập nhật `updatedAtMillis` khi chuyển sang PUBLISHED. */
    private fun PostEntity.publishedAtMillis(): Long = updatedAtMillis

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

    private fun latestPerPostBefore(
        snapshots: List<MetricsSnapshotEntity>,
        beforeMillis: Long,
    ): Map<Pair<ChannelType, String>, MetricsSnapshotEntity> {
        val result = linkedMapOf<Pair<ChannelType, String>, MetricsSnapshotEntity>()
        for (snapshot in snapshots) {
            if (snapshot.capturedAtMillis >= beforeMillis) continue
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

    private fun earliestPerPostInWindow(
        snapshots: List<MetricsSnapshotEntity>,
        startMillis: Long,
        endMillis: Long,
    ): Map<Pair<ChannelType, String>, MetricsSnapshotEntity> {
        val result = linkedMapOf<Pair<ChannelType, String>, MetricsSnapshotEntity>()
        for (snapshot in snapshots) {
            if (snapshot.capturedAtMillis !in startMillis until endMillis) continue
            val key = snapshot.channel to snapshot.remotePostId
            val existing = result[key]
            if (existing == null || snapshot.capturedAtMillis < existing.capturedAtMillis ||
                (snapshot.capturedAtMillis == existing.capturedAtMillis && snapshot.id < existing.id)
            ) {
                result[key] = snapshot
            }
        }
        return result
    }

    /**
     * Tính mức tăng tương tác trong kỳ `[periodStart, periodEnd)` cho từng bài có snapshot trong kỳ.
     *
     * - Nếu có snapshot mốc trước `periodStart`: lấy hiệu `end - baseline` (chặn dưới 0).
     * - Nếu không có snapshot mốc trước `periodStart`:
     *   - Bài xuất bản trước `periodStart`: dùng snapshot sớm nhất trong kỳ làm mốc để tránh cộng bộ đếm tích lũy cũ.
     *   - Bài mới xuất bản trong kỳ (hoặc không có bản ghi bài cũ): tính từ mốc 0.
     */
    private fun computePeriodDeltas(
        snapshots: List<MetricsSnapshotEntity>,
        endSnapshotsByPost: Map<Pair<ChannelType, String>, MetricsSnapshotEntity>,
        periodStart: Long,
        periodEnd: Long,
        postByKey: Map<Pair<ChannelType, String>, PostEntity>,
    ): Map<Pair<ChannelType, String>, PostPeriodDelta> {
        if (endSnapshotsByPost.isEmpty()) return emptyMap()
        val prePeriodBaselines = latestPerPostBefore(snapshots, periodStart)
        val earliestInWindow = earliestPerPostInWindow(snapshots, periodStart, periodEnd)

        val result = linkedMapOf<Pair<ChannelType, String>, PostPeriodDelta>()
        for ((key, endSnapshot) in endSnapshotsByPost) {
            val post = postByKey[key]
            val preBaseline = prePeriodBaselines[key]
            val baseline = when {
                preBaseline != null -> preBaseline
                post != null && post.publishedAtMillis() < periodStart -> earliestInWindow[key]
                else -> null
            }

            val likes = if (baseline != null) {
                (endSnapshot.likes - baseline.likes).coerceAtLeast(0)
            } else {
                endSnapshot.likes
            }
            val comments = if (baseline != null) {
                (endSnapshot.comments - baseline.comments).coerceAtLeast(0)
            } else {
                endSnapshot.comments
            }
            val shares = if (baseline != null) {
                (endSnapshot.shares - baseline.shares).coerceAtLeast(0)
            } else {
                endSnapshot.shares
            }
            val impressions = when {
                endSnapshot.impressions == null -> null
                baseline == null -> endSnapshot.impressions
                baseline.impressions != null -> (endSnapshot.impressions - baseline.impressions).coerceAtLeast(0)
                else -> null
            }

            result[key] = PostPeriodDelta(
                channel = endSnapshot.channel,
                remotePostId = endSnapshot.remotePostId,
                likes = likes,
                comments = comments,
                shares = shares,
                impressions = impressions,
            )
        }
        return result
    }

    private fun aggregatePeriod(
        postCount: Int,
        deltas: Collection<PostPeriodDelta>,
    ): WeeklyPeriodStats {
        var likes = 0
        var comments = 0
        var shares = 0
        var impressionsSum = 0
        var hasImpressions = false
        for (delta in deltas) {
            likes += delta.likes
            comments += delta.comments
            shares += delta.shares
            delta.impressions?.let {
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

            val previousWeekBaseline = sorted.lastOrNull {
                it.capturedAtMillis in previousStart until currentStart
            }
            val intraWeekBaseline = if (previousWeekBaseline == null && currentWindow.size >= 2) {
                currentWindow.first()
            } else {
                null
            }

            ChannelFollowerDelta(
                channel = channel,
                latestFollowers = latest.followers,
                previousFollowers = previousWeekBaseline?.followers,
                delta = previousWeekBaseline?.let { latest.followers - it.followers },
                currentWeekStartFollowers = intraWeekBaseline?.followers,
                intraWeekDelta = intraWeekBaseline?.let { latest.followers - it.followers },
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
