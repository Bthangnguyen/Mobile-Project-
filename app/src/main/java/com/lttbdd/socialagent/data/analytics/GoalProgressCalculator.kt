package com.lttbdd.socialagent.data.analytics

import com.lttbdd.socialagent.core.database.entity.FollowerSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.MetricsSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.data.demo.DEMO_PUBLISH_KEY_PREFIX

/**
 * Bộ tính tiến độ mục tiêu thuần túy và tất định (F7, #70).
 * Loại trừ hoàn toàn bài Demo (`demo:v1:`) khỏi thống kê tăng trưởng thật.
 */
object GoalProgressCalculator {

    fun calculateAll(
        goals: List<GrowthGoal>,
        followerHistory: Map<ChannelType, List<FollowerSnapshotEntity>>,
        postMetricsSnapshots: List<MetricsSnapshotEntity>,
        posts: List<PostEntity>,
        nowMillis: Long,
    ): List<GoalProgress> {
        if (goals.isEmpty()) return emptyList()
        val demoRemoteKeys = posts.asSequence()
            .filter { it.isDemoPost() }
            .mapNotNull { post -> post.remotePostId?.let { post.channel to it } }
            .toSet()
        val realPublishedPosts = posts.filter { post ->
            post.status == PostStatus.PUBLISHED && !post.isDemoPost()
        }
        return goals.map { goal ->
            calculate(
                goal = goal,
                followerHistory = followerHistory,
                postMetricsSnapshots = postMetricsSnapshots,
                realPublishedPosts = realPublishedPosts,
                demoRemoteKeys = demoRemoteKeys,
                nowMillis = nowMillis,
            )
        }
    }

    fun calculate(
        goal: GrowthGoal,
        followerHistory: Map<ChannelType, List<FollowerSnapshotEntity>>,
        postMetricsSnapshots: List<MetricsSnapshotEntity>,
        posts: List<PostEntity>,
        nowMillis: Long,
    ): GoalProgress {
        val demoRemoteKeys = posts.asSequence()
            .filter { it.isDemoPost() }
            .mapNotNull { post -> post.remotePostId?.let { post.channel to it } }
            .toSet()
        val realPublishedPosts = posts.filter { post ->
            post.status == PostStatus.PUBLISHED && !post.isDemoPost()
        }
        return calculate(
            goal = goal,
            followerHistory = followerHistory,
            postMetricsSnapshots = postMetricsSnapshots,
            realPublishedPosts = realPublishedPosts,
            demoRemoteKeys = demoRemoteKeys,
            nowMillis = nowMillis,
        )
    }

    private fun calculate(
        goal: GrowthGoal,
        followerHistory: Map<ChannelType, List<FollowerSnapshotEntity>>,
        postMetricsSnapshots: List<MetricsSnapshotEntity>,
        realPublishedPosts: List<PostEntity>,
        demoRemoteKeys: Set<Pair<ChannelType, String>>,
        nowMillis: Long,
    ): GoalProgress {
        val currentValue = when (goal.metricType) {
            GoalMetricType.FOLLOWER -> calculateFollowers(goal, followerHistory)
            GoalMetricType.ENGAGEMENT -> calculateEngagement(
                goal = goal,
                snapshots = postMetricsSnapshots,
                realPublishedPosts = realPublishedPosts,
                demoRemoteKeys = demoRemoteKeys,
            )
            GoalMetricType.POST_COUNT -> calculatePostCount(goal, realPublishedPosts)
        }.coerceAtLeast(0L)

        val progressPercent = when {
            goal.targetValue <= 0L -> 0
            currentValue >= goal.targetValue -> 100
            else -> ((currentValue * 100L) / goal.targetValue).toInt().coerceIn(0, 100)
        }

        val status = when {
            goal.targetValue > 0L && currentValue >= goal.targetValue -> GoalStatus.ACHIEVED
            nowMillis > goal.deadlineMillis -> GoalStatus.OVERDUE
            else -> GoalStatus.IN_PROGRESS
        }

        return GoalProgress(
            goal = goal,
            currentValue = currentValue,
            targetValue = goal.targetValue,
            progressPercent = progressPercent,
            status = status,
        )
    }

    /**
     * Tính số follower theo chế độ mục tiêu:
     * - [FollowerTargetMode.TOTAL_MILESTONE]: tổng số follower mới nhất trước hạn của các kênh khớp bộ lọc.
     * - [FollowerTargetMode.PERIOD_GAIN]: mức tăng follower ròng trong kỳ `[startMillis, deadlineMillis]`,
     *   so sánh snapshot mới nhất trong kỳ với snapshot baseline gần nhất trước `startMillis`
     *   (hoặc snapshot sớm nhất trong kỳ nếu chưa có dữ liệu trước `startMillis`).
     */
    private fun calculateFollowers(
        goal: GrowthGoal,
        followerHistory: Map<ChannelType, List<FollowerSnapshotEntity>>,
    ): Long = when (goal.followerTargetMode) {
        FollowerTargetMode.TOTAL_MILESTONE -> goal.channelFilter.channels().sumOf { channel ->
            followerHistory[channel]
                .orEmpty()
                .asSequence()
                .filter { it.capturedAtMillis <= goal.deadlineMillis }
                .maxWithOrNull(followerOrder)
                ?.followers
                ?.toLong()
                ?.coerceAtLeast(0L)
                ?: 0L
        }
        FollowerTargetMode.PERIOD_GAIN -> goal.channelFilter.channels().sumOf { channel ->
            val snapshots = followerHistory[channel].orEmpty()
            val latestInPeriod = snapshots.asSequence()
                .filter { it.capturedAtMillis in goal.startMillis..goal.deadlineMillis }
                .maxWithOrNull(followerOrder)
                ?: return@sumOf 0L
            val baseline = snapshots.asSequence()
                .filter { it.capturedAtMillis < goal.startMillis }
                .maxWithOrNull(followerOrder)
                ?: snapshots.asSequence()
                    .filter { it.capturedAtMillis in goal.startMillis..goal.deadlineMillis }
                    .minWithOrNull(followerOrder)
                ?: return@sumOf 0L
            latestInPeriod.followers.coerceAtLeast(0).toLong() -
                baseline.followers.coerceAtLeast(0).toLong()
        }.coerceAtLeast(0L)
    }

    /**
     * Tính tổng lượng tương tác phát sinh mới trong kỳ `[startMillis, deadlineMillis]` của các bài thật.
     * Vì [MetricsSnapshotEntity] lưu bộ đếm tích lũy tại thời điểm chụp, với mỗi bài có snapshot trong kỳ
     * ta lấy chênh lệch giữa snapshot mới nhất trong kỳ và:
     * - snapshot baseline gần nhất trước `startMillis` nếu có;
     * - `0` nếu không có snapshot trước kỳ và bài viết ([PostEntity]) được đăng từ `startMillis` trở đi;
     * - snapshot sớm nhất trong kỳ nếu bài được đăng trước `startMillis` (hoặc không rõ mốc đăng),
     *   nhất quán với `PERIOD_GAIN` và báo cáo tuần (#149).
     */
    private fun calculateEngagement(
        goal: GrowthGoal,
        snapshots: List<MetricsSnapshotEntity>,
        realPublishedPosts: List<PostEntity>,
        demoRemoteKeys: Set<Pair<ChannelType, String>>,
    ): Long {
        val publishedAtByRemoteKey = HashMap<Pair<ChannelType, String>, Long>()
        for (post in realPublishedPosts) {
            val remoteId = post.remotePostId ?: continue
            val publishedAt = if (post.updatedAtMillis > 0L) post.updatedAtMillis else post.createdAtMillis
            publishedAtByRemoteKey[post.channel to remoteId] = publishedAt
        }

        val latestInPeriod = HashMap<Pair<ChannelType, String>, MetricsSnapshotEntity>()
        val earliestInPeriod = HashMap<Pair<ChannelType, String>, MetricsSnapshotEntity>()
        val baselineBeforePeriod = HashMap<Pair<ChannelType, String>, MetricsSnapshotEntity>()
        for (snapshot in snapshots) {
            if (!goal.channelFilter.matches(snapshot.channel)) continue
            if (snapshot.capturedAtMillis > goal.deadlineMillis) continue
            val key = snapshot.channel to snapshot.remotePostId
            if (key in demoRemoteKeys) continue
            if (snapshot.capturedAtMillis < goal.startMillis) {
                val existing = baselineBeforePeriod[key]
                if (existing == null || snapshot.isNewerThan(existing)) {
                    baselineBeforePeriod[key] = snapshot
                }
            } else {
                val existingLatest = latestInPeriod[key]
                if (existingLatest == null || snapshot.isNewerThan(existingLatest)) {
                    latestInPeriod[key] = snapshot
                }
                val existingEarliest = earliestInPeriod[key]
                if (existingEarliest == null || snapshot.isOlderThan(existingEarliest)) {
                    earliestInPeriod[key] = snapshot
                }
            }
        }
        return latestInPeriod.entries.sumOf { (key, endSnapshot) ->
            val baselineTotal = baselineBeforePeriod[key]?.totalEngagement()
                ?: if ((publishedAtByRemoteKey[key] ?: Long.MIN_VALUE) >= goal.startMillis) {
                    0L
                } else {
                    earliestInPeriod[key]?.totalEngagement() ?: 0L
                }
            (endSnapshot.totalEngagement() - baselineTotal).coerceAtLeast(0L)
        }
    }

    private fun calculatePostCount(
        goal: GrowthGoal,
        realPublishedPosts: List<PostEntity>,
    ): Long = realPublishedPosts.count { post ->
        val publishedAt = if (post.updatedAtMillis > 0L) post.updatedAtMillis else post.createdAtMillis
        goal.channelFilter.matches(post.channel) && publishedAt in goal.startMillis..goal.deadlineMillis
    }.toLong()

    private fun PostEntity.isDemoPost(): Boolean = idempotencyKey.startsWith(DEMO_PUBLISH_KEY_PREFIX)

    private fun MetricsSnapshotEntity.totalEngagement(): Long =
        likes.coerceAtLeast(0).toLong() +
            comments.coerceAtLeast(0).toLong() +
            shares.coerceAtLeast(0).toLong()

    private fun MetricsSnapshotEntity.isNewerThan(other: MetricsSnapshotEntity): Boolean =
        capturedAtMillis > other.capturedAtMillis ||
            (capturedAtMillis == other.capturedAtMillis && id > other.id)

    private fun MetricsSnapshotEntity.isOlderThan(other: MetricsSnapshotEntity): Boolean =
        capturedAtMillis < other.capturedAtMillis ||
            (capturedAtMillis == other.capturedAtMillis && id < other.id)

    private val followerOrder = compareBy<FollowerSnapshotEntity> { it.capturedAtMillis }.thenBy { it.id }
}
