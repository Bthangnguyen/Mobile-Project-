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
            GoalMetricType.ENGAGEMENT -> calculateEngagement(goal, postMetricsSnapshots, demoRemoteKeys)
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

    private fun calculateFollowers(
        goal: GrowthGoal,
        followerHistory: Map<ChannelType, List<FollowerSnapshotEntity>>,
    ): Long = goal.channelFilter.channels().sumOf { channel ->
        followerHistory[channel]
            .orEmpty()
            .asSequence()
            .filter { it.capturedAtMillis <= goal.deadlineMillis }
            .maxWithOrNull(compareBy<FollowerSnapshotEntity> { it.capturedAtMillis }.thenBy { it.id })
            ?.followers
            ?.toLong()
            ?.coerceAtLeast(0L)
            ?: 0L
    }

    /**
     * Lấy snapshot mới nhất trong kỳ của từng bài thật (không trùng đếm nếu một bài có nhiều snapshot)
     * rồi cộng tổng like + comment + share.
     */
    private fun calculateEngagement(
        goal: GrowthGoal,
        snapshots: List<MetricsSnapshotEntity>,
        demoRemoteKeys: Set<Pair<ChannelType, String>>,
    ): Long {
        val latestPerPost = HashMap<Pair<ChannelType, String>, MetricsSnapshotEntity>()
        for (snapshot in snapshots) {
            if (!goal.channelFilter.matches(snapshot.channel)) continue
            if (snapshot.capturedAtMillis !in goal.startMillis..goal.deadlineMillis) continue
            val key = snapshot.channel to snapshot.remotePostId
            if (key in demoRemoteKeys) continue
            val existing = latestPerPost[key]
            if (existing == null || snapshot.isNewerThan(existing)) {
                latestPerPost[key] = snapshot
            }
        }
        return latestPerPost.values.sumOf { snapshot ->
            snapshot.likes.coerceAtLeast(0).toLong() +
                snapshot.comments.coerceAtLeast(0).toLong() +
                snapshot.shares.coerceAtLeast(0).toLong()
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

    private fun MetricsSnapshotEntity.isNewerThan(other: MetricsSnapshotEntity): Boolean =
        capturedAtMillis > other.capturedAtMillis ||
            (capturedAtMillis == other.capturedAtMillis && id > other.id)
}
