package com.lttbdd.socialagent.data.analytics

import com.lttbdd.socialagent.core.database.entity.FollowerSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.MetricsSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.data.demo.DEMO_PUBLISH_KEY_PREFIX
import org.junit.Assert.assertEquals
import org.junit.Test

class GoalProgressCalculatorTest {

    private val start = 1_000_000L
    private val mid = 2_000_000L
    private val deadline = 3_000_000L
    private val afterDeadline = 4_000_000L

    @Test
    fun `empty data yields zero percent and in progress before deadline`() {
        val goal = GrowthGoal(
            id = "g1",
            metricType = GoalMetricType.FOLLOWER,
            channelFilter = GoalChannelFilter.ALL,
            targetValue = 1_000L,
            startMillis = start,
            deadlineMillis = deadline,
        )

        val result = GoalProgressCalculator.calculate(
            goal = goal,
            followerHistory = emptyMap(),
            postMetricsSnapshots = emptyList(),
            posts = emptyList(),
            nowMillis = mid,
        )

        assertEquals(0L, result.currentValue)
        assertEquals(0, result.progressPercent)
        assertEquals(GoalStatus.IN_PROGRESS, result.status)
    }

    @Test
    fun `partial follower progress sums latest snapshots per matching channel`() {
        val goal = GrowthGoal(
            id = "g2",
            metricType = GoalMetricType.FOLLOWER,
            channelFilter = GoalChannelFilter.ALL,
            targetValue = 1_000L,
            startMillis = start,
            deadlineMillis = deadline,
        )
        val followers = mapOf(
            ChannelType.FACEBOOK to listOf(
                FollowerSnapshotEntity(id = 1, channel = ChannelType.FACEBOOK, followers = 200, capturedAtMillis = start),
                FollowerSnapshotEntity(id = 2, channel = ChannelType.FACEBOOK, followers = 350, capturedAtMillis = mid),
                // Snapshot sau hạn không được tính vào mục tiêu đã hết kỳ.
                FollowerSnapshotEntity(id = 3, channel = ChannelType.FACEBOOK, followers = 900, capturedAtMillis = afterDeadline),
            ),
            ChannelType.LINKEDIN to listOf(
                FollowerSnapshotEntity(id = 4, channel = ChannelType.LINKEDIN, followers = 150, capturedAtMillis = mid),
            ),
        )

        val result = GoalProgressCalculator.calculate(
            goal = goal,
            followerHistory = followers,
            postMetricsSnapshots = emptyList(),
            posts = emptyList(),
            nowMillis = mid,
        )

        assertEquals(500L, result.currentValue)
        assertEquals(50, result.progressPercent)
        assertEquals(GoalStatus.IN_PROGRESS, result.status)
    }

    @Test
    fun `channel filter isolates facebook and linkedin followers`() {
        val followers = mapOf(
            ChannelType.FACEBOOK to listOf(
                FollowerSnapshotEntity(id = 1, channel = ChannelType.FACEBOOK, followers = 400, capturedAtMillis = mid),
            ),
            ChannelType.LINKEDIN to listOf(
                FollowerSnapshotEntity(id = 2, channel = ChannelType.LINKEDIN, followers = 250, capturedAtMillis = mid),
            ),
        )
        val fbGoal = GrowthGoal("fb", GoalMetricType.FOLLOWER, GoalChannelFilter.FACEBOOK, 500L, start, deadline)
        val liGoal = GrowthGoal("li", GoalMetricType.FOLLOWER, GoalChannelFilter.LINKEDIN, 500L, start, deadline)

        val results = GoalProgressCalculator.calculateAll(
            goals = listOf(fbGoal, liGoal),
            followerHistory = followers,
            postMetricsSnapshots = emptyList(),
            posts = emptyList(),
            nowMillis = mid,
        )

        assertEquals(400L, results[0].currentValue)
        assertEquals(80, results[0].progressPercent)
        assertEquals(250L, results[1].currentValue)
        assertEquals(50, results[1].progressPercent)
    }

    @Test
    fun `exceeded target clamps percent to 100 and marks achieved even after deadline`() {
        val goal = GrowthGoal(
            id = "g3",
            metricType = GoalMetricType.FOLLOWER,
            channelFilter = GoalChannelFilter.FACEBOOK,
            targetValue = 500L,
            startMillis = start,
            deadlineMillis = deadline,
        )
        val followers = mapOf(
            ChannelType.FACEBOOK to listOf(
                FollowerSnapshotEntity(id = 1, channel = ChannelType.FACEBOOK, followers = 750, capturedAtMillis = deadline),
            ),
        )

        val result = GoalProgressCalculator.calculate(
            goal = goal,
            followerHistory = followers,
            postMetricsSnapshots = emptyList(),
            posts = emptyList(),
            nowMillis = afterDeadline,
        )

        assertEquals(750L, result.currentValue)
        assertEquals(100, result.progressPercent)
        assertEquals(GoalStatus.ACHIEVED, result.status)
    }

    @Test
    fun `unmet goal after deadline is marked overdue`() {
        val goal = GrowthGoal(
            id = "g4",
            metricType = GoalMetricType.POST_COUNT,
            channelFilter = GoalChannelFilter.ALL,
            targetValue = 5L,
            startMillis = start,
            deadlineMillis = deadline,
        )
        val posts = listOf(
            postEntity(id = "p1", channel = ChannelType.FACEBOOK, key = "v1:fb:1", updatedAt = mid),
            postEntity(id = "p2", channel = ChannelType.LINKEDIN, key = "v1:li:2", updatedAt = mid),
        )

        val result = GoalProgressCalculator.calculate(
            goal = goal,
            followerHistory = emptyMap(),
            postMetricsSnapshots = emptyList(),
            posts = posts,
            nowMillis = afterDeadline,
        )

        assertEquals(2L, result.currentValue)
        assertEquals(40, result.progressPercent)
        assertEquals(GoalStatus.OVERDUE, result.status)
    }

    @Test
    fun `engagement deduplicates snapshots per post and excludes demo posts and out of period data`() {
        val goal = GrowthGoal(
            id = "g5",
            metricType = GoalMetricType.ENGAGEMENT,
            channelFilter = GoalChannelFilter.ALL,
            targetValue = 100L,
            startMillis = start,
            deadlineMillis = deadline,
        )
        val posts = listOf(
            postEntity(id = "real1", channel = ChannelType.FACEBOOK, key = "v1:fb:1", remoteId = "fb_1", updatedAt = mid),
            postEntity(id = "demo1", channel = ChannelType.FACEBOOK, key = "${DEMO_PUBLISH_KEY_PREFIX}1", remoteId = "demo_fb_1", updatedAt = mid),
            postEntity(id = "real2", channel = ChannelType.LINKEDIN, key = "v1:li:1", remoteId = "li_1", updatedAt = mid),
        )
        val snapshots = listOf(
            // Hai snapshot của cùng bài thật fb_1: chỉ lấy bản mới nhất (30 + 10 + 5 = 45).
            MetricsSnapshotEntity(id = 1, channel = ChannelType.FACEBOOK, remotePostId = "fb_1", likes = 10, comments = 2, shares = 1, impressions = null, capturedAtMillis = start + 100),
            MetricsSnapshotEntity(id = 2, channel = ChannelType.FACEBOOK, remotePostId = "fb_1", likes = 30, comments = 10, shares = 5, impressions = null, capturedAtMillis = mid),
            // Bài Demo phải bị loại trừ dù có snapshot trong Room.
            MetricsSnapshotEntity(id = 3, channel = ChannelType.FACEBOOK, remotePostId = "demo_fb_1", likes = 999, comments = 999, shares = 999, impressions = null, capturedAtMillis = mid),
            // Bài thật trên LinkedIn trong kỳ (20 + 5 + 5 = 30).
            MetricsSnapshotEntity(id = 4, channel = ChannelType.LINKEDIN, remotePostId = "li_1", likes = 20, comments = 5, shares = 5, impressions = null, capturedAtMillis = deadline),
            // Snapshot ngoài kỳ mục tiêu bị bỏ qua.
            MetricsSnapshotEntity(id = 5, channel = ChannelType.LINKEDIN, remotePostId = "li_old", likes = 50, comments = 10, shares = 10, impressions = null, capturedAtMillis = start - 1),
        )

        val result = GoalProgressCalculator.calculate(
            goal = goal,
            followerHistory = emptyMap(),
            postMetricsSnapshots = snapshots,
            posts = posts,
            nowMillis = mid,
        )

        assertEquals(75L, result.currentValue)
        assertEquals(75, result.progressPercent)
        assertEquals(GoalStatus.IN_PROGRESS, result.status)
    }

    @Test
    fun `post count excludes demo posts non published posts and other channels`() {
        val goal = GrowthGoal(
            id = "g6",
            metricType = GoalMetricType.POST_COUNT,
            channelFilter = GoalChannelFilter.FACEBOOK,
            targetValue = 2L,
            startMillis = start,
            deadlineMillis = deadline,
        )
        val posts = listOf(
            postEntity(id = "fb_real_1", channel = ChannelType.FACEBOOK, key = "v1:fb:1", updatedAt = start),
            postEntity(id = "fb_real_2", channel = ChannelType.FACEBOOK, key = "v1:fb:2", updatedAt = deadline),
            postEntity(id = "fb_demo", channel = ChannelType.FACEBOOK, key = "${DEMO_PUBLISH_KEY_PREFIX}abc", updatedAt = mid),
            postEntity(id = "fb_queued", channel = ChannelType.FACEBOOK, key = "v1:fb:3", status = PostStatus.QUEUED, updatedAt = mid),
            postEntity(id = "li_real", channel = ChannelType.LINKEDIN, key = "v1:li:1", updatedAt = mid),
            postEntity(id = "fb_outside", channel = ChannelType.FACEBOOK, key = "v1:fb:4", updatedAt = afterDeadline),
        )

        val result = GoalProgressCalculator.calculate(
            goal = goal,
            followerHistory = emptyMap(),
            postMetricsSnapshots = emptyList(),
            posts = posts,
            nowMillis = mid,
        )

        assertEquals(2L, result.currentValue)
        assertEquals(100, result.progressPercent)
        assertEquals(GoalStatus.ACHIEVED, result.status)
    }

    @Test
    fun `engagement subtracts latest pre-period baseline so old cumulative counters do not inflate period`() {
        val goal = GrowthGoal(
            id = "g7",
            metricType = GoalMetricType.ENGAGEMENT,
            channelFilter = GoalChannelFilter.FACEBOOK,
            targetValue = 50L,
            startMillis = start,
            deadlineMillis = deadline,
        )
        val posts = listOf(
            postEntity(id = "old_growing", channel = ChannelType.FACEBOOK, key = "v1:fb:old1", remoteId = "fb_old_1", updatedAt = start - 500_000L),
            postEntity(id = "old_flat", channel = ChannelType.FACEBOOK, key = "v1:fb:old2", remoteId = "fb_old_2", updatedAt = start - 500_000L),
            postEntity(id = "old_drop", channel = ChannelType.FACEBOOK, key = "v1:fb:old3", remoteId = "fb_old_3", updatedAt = start - 500_000L),
        )
        val snapshots = listOf(
            // Bài cũ 1: nhiều snapshot trước kỳ (100 -> 300), trong kỳ tăng lên 320 => phát sinh trong kỳ = 20.
            MetricsSnapshotEntity(id = 1, channel = ChannelType.FACEBOOK, remotePostId = "fb_old_1", likes = 80, comments = 15, shares = 5, impressions = null, capturedAtMillis = start - 10_000L),
            MetricsSnapshotEntity(id = 2, channel = ChannelType.FACEBOOK, remotePostId = "fb_old_1", likes = 250, comments = 30, shares = 20, impressions = null, capturedAtMillis = start - 1_000L),
            MetricsSnapshotEntity(id = 3, channel = ChannelType.FACEBOOK, remotePostId = "fb_old_1", likes = 260, comments = 35, shares = 25, impressions = null, capturedAtMillis = mid),
            // Snapshot sau hạn không được tính.
            MetricsSnapshotEntity(id = 4, channel = ChannelType.FACEBOOK, remotePostId = "fb_old_1", likes = 500, comments = 50, shares = 50, impressions = null, capturedAtMillis = afterDeadline),
            // Bài cũ 2: trước kỳ 300, trong kỳ vẫn 300 => không phát sinh tương tác mới (0).
            MetricsSnapshotEntity(id = 5, channel = ChannelType.FACEBOOK, remotePostId = "fb_old_2", likes = 200, comments = 60, shares = 40, impressions = null, capturedAtMillis = start - 500L),
            MetricsSnapshotEntity(id = 6, channel = ChannelType.FACEBOOK, remotePostId = "fb_old_2", likes = 200, comments = 60, shares = 40, impressions = null, capturedAtMillis = mid),
            // Bài cũ 3: bị bỏ like (300 -> 295) => kẹp về 0, không trừ âm vào các bài khác.
            MetricsSnapshotEntity(id = 7, channel = ChannelType.FACEBOOK, remotePostId = "fb_old_3", likes = 250, comments = 30, shares = 20, impressions = null, capturedAtMillis = start - 500L),
            MetricsSnapshotEntity(id = 8, channel = ChannelType.FACEBOOK, remotePostId = "fb_old_3", likes = 245, comments = 30, shares = 20, impressions = null, capturedAtMillis = mid),
        )

        val result = GoalProgressCalculator.calculate(
            goal = goal,
            followerHistory = emptyMap(),
            postMetricsSnapshots = snapshots,
            posts = posts,
            nowMillis = mid,
        )

        assertEquals(20L, result.currentValue)
        assertEquals(40, result.progressPercent)
        assertEquals(GoalStatus.IN_PROGRESS, result.status)
    }

    @Test
    fun `engagement for pre-period post without pre-period snapshot uses earliest in-period snapshot as baseline`() {
        val goal = GrowthGoal(
            id = "g7b",
            metricType = GoalMetricType.ENGAGEMENT,
            channelFilter = GoalChannelFilter.FACEBOOK,
            targetValue = 100L,
            startMillis = start,
            deadlineMillis = deadline,
        )
        val posts = listOf(
            // Bài đăng trước kỳ nhưng lần đồng bộ đầu tiên rơi vào trong kỳ.
            postEntity(id = "old_single", channel = ChannelType.FACEBOOK, key = "v1:fb:old_single", remoteId = "fb_old_single", updatedAt = start - 500_000L),
            postEntity(id = "old_two", channel = ChannelType.FACEBOOK, key = "v1:fb:old_two", remoteId = "fb_old_two", updatedAt = start - 500_000L),
            // Bài đăng mới trong kỳ: không có snapshot trước kỳ nên baseline = 0.
            postEntity(id = "new_post", channel = ChannelType.FACEBOOK, key = "v1:fb:new", remoteId = "fb_new", updatedAt = start + 1_000L),
        )
        val snapshots = listOf(
            // Bài cũ chỉ có 1 snapshot trong kỳ (300) => baseline = 300 => tăng 0 (không đội số tích lũy cũ).
            MetricsSnapshotEntity(id = 1, channel = ChannelType.FACEBOOK, remotePostId = "fb_old_single", likes = 250, comments = 30, shares = 20, impressions = null, capturedAtMillis = mid),
            // Bài cũ có 2 snapshot trong kỳ (300 -> 325) => baseline = 300 => tăng thêm 25.
            MetricsSnapshotEntity(id = 2, channel = ChannelType.FACEBOOK, remotePostId = "fb_old_two", likes = 250, comments = 30, shares = 20, impressions = null, capturedAtMillis = start + 500L),
            MetricsSnapshotEntity(id = 3, channel = ChannelType.FACEBOOK, remotePostId = "fb_old_two", likes = 270, comments = 35, shares = 20, impressions = null, capturedAtMillis = mid),
            // Bài mới trong kỳ có 1 snapshot (15) => baseline = 0 => tính đủ 15.
            MetricsSnapshotEntity(id = 4, channel = ChannelType.FACEBOOK, remotePostId = "fb_new", likes = 10, comments = 3, shares = 2, impressions = null, capturedAtMillis = mid),
        )

        val result = GoalProgressCalculator.calculate(
            goal = goal,
            followerHistory = emptyMap(),
            postMetricsSnapshots = snapshots,
            posts = posts,
            nowMillis = mid,
        )

        assertEquals(40L, result.currentValue)
        assertEquals(40, result.progressPercent)
        assertEquals(GoalStatus.IN_PROGRESS, result.status)
    }

    @Test
    fun `follower period gain compares current count against pre-period baseline`() {
        val goal = GrowthGoal(
            id = "g8",
            metricType = GoalMetricType.FOLLOWER,
            channelFilter = GoalChannelFilter.FACEBOOK,
            targetValue = 200L,
            startMillis = start,
            deadlineMillis = deadline,
            followerTargetMode = FollowerTargetMode.PERIOD_GAIN,
        )
        val followers = mapOf(
            ChannelType.FACEBOOK to listOf(
                // Đầu kỳ có 1.000 follower, cuối kỳ có 1.150 => tăng 150/200 (75%), chưa đạt.
                FollowerSnapshotEntity(id = 1, channel = ChannelType.FACEBOOK, followers = 900, capturedAtMillis = start - 50_000L),
                FollowerSnapshotEntity(id = 2, channel = ChannelType.FACEBOOK, followers = 1_000, capturedAtMillis = start - 1_000L),
                FollowerSnapshotEntity(id = 3, channel = ChannelType.FACEBOOK, followers = 1_150, capturedAtMillis = mid),
                // Snapshot sau hạn không được tính.
                FollowerSnapshotEntity(id = 4, channel = ChannelType.FACEBOOK, followers = 1_500, capturedAtMillis = afterDeadline),
            ),
        )

        val result = GoalProgressCalculator.calculate(
            goal = goal,
            followerHistory = followers,
            postMetricsSnapshots = emptyList(),
            posts = emptyList(),
            nowMillis = mid,
        )

        assertEquals(150L, result.currentValue)
        assertEquals(75, result.progressPercent)
        assertEquals(GoalStatus.IN_PROGRESS, result.status)
    }

    @Test
    fun `follower period gain falls back to earliest in-period snapshot when no pre-period baseline exists`() {
        val goal = GrowthGoal(
            id = "g9",
            metricType = GoalMetricType.FOLLOWER,
            channelFilter = GoalChannelFilter.ALL,
            targetValue = 200L,
            startMillis = start,
            deadlineMillis = deadline,
            followerTargetMode = FollowerTargetMode.PERIOD_GAIN,
        )
        // Chỉ có 1 snapshot trong kỳ (1.000) => chưa có mức tăng (0), không được đánh dấu đạt.
        val singleSnapshotResult = GoalProgressCalculator.calculate(
            goal = goal,
            followerHistory = mapOf(
                ChannelType.FACEBOOK to listOf(
                    FollowerSnapshotEntity(id = 1, channel = ChannelType.FACEBOOK, followers = 1_000, capturedAtMillis = start),
                ),
            ),
            postMetricsSnapshots = emptyList(),
            posts = emptyList(),
            nowMillis = mid,
        )
        assertEquals(0L, singleSnapshotResult.currentValue)
        assertEquals(0, singleSnapshotResult.progressPercent)
        assertEquals(GoalStatus.IN_PROGRESS, singleSnapshotResult.status)

        // Khi có snapshot sau tăng lên 1.150 (FB: +150) và LinkedIn 500 -> 560 (+60) => tổng tăng 210 >= 200 (ACHIEVED).
        val multiChannelResult = GoalProgressCalculator.calculate(
            goal = goal,
            followerHistory = mapOf(
                ChannelType.FACEBOOK to listOf(
                    FollowerSnapshotEntity(id = 1, channel = ChannelType.FACEBOOK, followers = 1_000, capturedAtMillis = start),
                    FollowerSnapshotEntity(id = 2, channel = ChannelType.FACEBOOK, followers = 1_150, capturedAtMillis = mid),
                ),
                ChannelType.LINKEDIN to listOf(
                    FollowerSnapshotEntity(id = 3, channel = ChannelType.LINKEDIN, followers = 500, capturedAtMillis = start - 100L),
                    FollowerSnapshotEntity(id = 4, channel = ChannelType.LINKEDIN, followers = 560, capturedAtMillis = deadline),
                ),
            ),
            postMetricsSnapshots = emptyList(),
            posts = emptyList(),
            nowMillis = deadline,
        )
        assertEquals(210L, multiChannelResult.currentValue)
        assertEquals(100, multiChannelResult.progressPercent)
        assertEquals(GoalStatus.ACHIEVED, multiChannelResult.status)
    }

    @Test
    fun `follower period gain clamps negative net drop to zero`() {
        val goal = GrowthGoal(
            id = "g10",
            metricType = GoalMetricType.FOLLOWER,
            channelFilter = GoalChannelFilter.FACEBOOK,
            targetValue = 100L,
            startMillis = start,
            deadlineMillis = deadline,
            followerTargetMode = FollowerTargetMode.PERIOD_GAIN,
        )
        val followers = mapOf(
            ChannelType.FACEBOOK to listOf(
                FollowerSnapshotEntity(id = 1, channel = ChannelType.FACEBOOK, followers = 1_000, capturedAtMillis = start - 100L),
                FollowerSnapshotEntity(id = 2, channel = ChannelType.FACEBOOK, followers = 960, capturedAtMillis = mid),
            ),
        )

        val result = GoalProgressCalculator.calculate(
            goal = goal,
            followerHistory = followers,
            postMetricsSnapshots = emptyList(),
            posts = emptyList(),
            nowMillis = mid,
        )

        assertEquals(0L, result.currentValue)
        assertEquals(0, result.progressPercent)
        assertEquals(GoalStatus.IN_PROGRESS, result.status)
    }

    private fun postEntity(
        id: String,
        channel: ChannelType,
        key: String,
        remoteId: String? = "remote_$id",
        status: PostStatus = PostStatus.PUBLISHED,
        updatedAt: Long,
    ): PostEntity = PostEntity(
        id = id,
        draftId = null,
        channel = channel,
        status = status,
        idempotencyKey = key,
        remotePostId = remoteId,
        url = null,
        errorMessage = null,
        attemptCount = 1,
        createdAtMillis = updatedAt,
        updatedAtMillis = updatedAt,
    )
}
