package com.lttbdd.socialagent.data.analytics

import com.lttbdd.socialagent.core.database.entity.FollowerSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.MetricsSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.data.demo.DEMO_PUBLISH_KEY_PREFIX
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeeklyMetricsDigestBuilderTest {

    private val day = TimeUnit.DAYS.toMillis(1)
    private val now = day * 30

    @Test
    fun `aggregates current week vs previous week deltas and top posts`() {
        val posts = listOf(
            realPost("p-cur-1", "d-1", ChannelType.FACEBOOK, "fb_1", createdAt = now - 2 * day),
            realPost("p-cur-2", "d-2", ChannelType.LINKEDIN, "li_1", createdAt = now - 4 * day),
            realPost("p-prev-1", "d-3", ChannelType.FACEBOOK, "fb_0", createdAt = now - 10 * day),
        )
        val windowSnapshots = listOf(
            // Tuần trước
            snapshot(1, ChannelType.FACEBOOK, "fb_0", likes = 20, comments = 4, shares = 2, impressions = 300, at = now - 9 * day),
            // Tuần này: bài fb_1 có 2 snapshot, lấy bản mới nhất trong tuần
            snapshot(2, ChannelType.FACEBOOK, "fb_1", likes = 15, comments = 2, shares = 1, impressions = 200, at = now - 2 * day),
            snapshot(3, ChannelType.FACEBOOK, "fb_1", likes = 50, comments = 10, shares = 5, impressions = 900, at = now - 1 * day),
            snapshot(4, ChannelType.LINKEDIN, "li_1", likes = 30, comments = 6, shares = 4, impressions = 500, at = now - 1 * day),
        )
        val followers = mapOf(
            ChannelType.FACEBOOK to listOf(
                FollowerSnapshotEntity(1, ChannelType.FACEBOOK, followers = 1000, capturedAtMillis = now - 10 * day),
                FollowerSnapshotEntity(2, ChannelType.FACEBOOK, followers = 1085, capturedAtMillis = now - 1 * day),
            ),
            ChannelType.LINKEDIN to listOf(
                FollowerSnapshotEntity(3, ChannelType.LINKEDIN, followers = 400, capturedAtMillis = now - 9 * day),
                FollowerSnapshotEntity(4, ChannelType.LINKEDIN, followers = 390, capturedAtMillis = now - 1 * day),
            ),
        )
        val drafts = mapOf(
            "d-1" to "Chia sẻ 5 mẹo tối ưu bài viết Facebook giúp tăng tương tác tự nhiên.",
            "d-2" to "Case study triển khai AI Agent cho đội marketing.",
        )

        val digest = WeeklyMetricsDigestBuilder.build(
            nowMillis = now,
            posts = posts,
            latestSnapshots = listOf(windowSnapshots[2], windowSnapshots[3]),
            windowSnapshots = windowSnapshots,
            followerHistoryByChannel = followers,
            draftTextById = drafts,
        )

        assertTrue(digest.hasSufficientData)
        assertTrue(digest.hasPreviousWeekData)
        assertEquals(2, digest.currentWeek.postCount)
        assertEquals(80, digest.currentWeek.totalLikes)
        assertEquals(16, digest.currentWeek.totalComments)
        assertEquals(9, digest.currentWeek.totalShares)
        assertEquals(105, digest.currentWeek.totalInteractions)
        assertEquals(1400, digest.currentWeek.totalImpressions)

        val prev = digest.previousWeek
        assertNotNull(prev)
        assertEquals(1, prev!!.postCount)
        assertEquals(20, prev.totalLikes)
        assertEquals(4, prev.totalComments)
        assertEquals(2, prev.totalShares)
        assertEquals(300, prev.totalImpressions)

        assertEquals(2, digest.followerDeltas.size)
        val fbDelta = digest.followerDeltas.first { it.channel == ChannelType.FACEBOOK }
        assertEquals(1085, fbDelta.latestFollowers)
        assertEquals(1000, fbDelta.previousFollowers)
        assertEquals(85, fbDelta.delta)

        val liDelta = digest.followerDeltas.first { it.channel == ChannelType.LINKEDIN }
        assertEquals(390, liDelta.latestFollowers)
        assertEquals(400, liDelta.previousFollowers)
        assertEquals(-10, liDelta.delta)

        assertEquals(2, digest.topPosts.size)
        assertEquals("fb_1", digest.topPosts[0].remotePostId)
        assertEquals(65, digest.topPosts[0].totalInteractions)
        assertTrue(digest.topPosts[0].excerpt!!.contains("5 mẹo tối ưu"))
        assertEquals("li_1", digest.topPosts[1].remotePostId)
    }

    @Test
    fun `handles missing previous week gracefully without fabricating baseline`() {
        val posts = listOf(
            realPost("p1", "d1", ChannelType.FACEBOOK, "fb_1", createdAt = now - 2 * day),
        )
        val snapshots = listOf(
            snapshot(1, ChannelType.FACEBOOK, "fb_1", likes = 12, comments = 3, shares = 1, impressions = null, at = now - 1 * day),
        )
        val followers = mapOf(
            ChannelType.FACEBOOK to listOf(
                FollowerSnapshotEntity(1, ChannelType.FACEBOOK, followers = 500, capturedAtMillis = now - 1 * day),
            ),
        )

        val digest = WeeklyMetricsDigestBuilder.build(
            nowMillis = now,
            posts = posts,
            latestSnapshots = snapshots,
            windowSnapshots = snapshots,
            followerHistoryByChannel = followers,
        )

        assertTrue(digest.hasSufficientData)
        assertFalse(digest.hasPreviousWeekData)
        assertNull(digest.previousWeek)
        assertEquals(1, digest.currentWeek.postCount)
        assertEquals(16, digest.currentWeek.totalInteractions)
        assertNull(digest.currentWeek.totalImpressions)
        assertEquals(1, digest.followerDeltas.size)
        assertNull(digest.followerDeltas[0].previousFollowers)
        assertNull(digest.followerDeltas[0].delta)
    }

    @Test
    fun `returns insufficient data when no metrics or posts exist`() {
        val digest = WeeklyMetricsDigestBuilder.build(
            nowMillis = now,
            posts = emptyList(),
            latestSnapshots = emptyList(),
            windowSnapshots = emptyList(),
            followerHistoryByChannel = emptyMap(),
        )

        assertFalse(digest.hasSufficientData)
        assertEquals(0, digest.currentWeek.postCount)
        assertEquals(0, digest.currentWeek.totalInteractions)
        assertNull(digest.previousWeek)
        assertTrue(digest.topPosts.isEmpty())
    }

    @Test
    fun `excludes demo posts and demo snapshots completely`() {
        val demoPost = PostEntity(
            id = "demo-1",
            draftId = "d-demo",
            channel = ChannelType.FACEBOOK,
            status = PostStatus.PUBLISHED,
            idempotencyKey = "${DEMO_PUBLISH_KEY_PREFIX}abc",
            remotePostId = "fb_demo_1",
            url = "https://example.com/demo",
            errorMessage = null,
            attemptCount = 1,
            createdAtMillis = now - 1 * day,
            updatedAtMillis = now - 1 * day,
        )
        val demoSnapshot = snapshot(
            id = 1,
            channel = ChannelType.FACEBOOK,
            remotePostId = "fb_demo_1",
            likes = 999,
            comments = 888,
            shares = 777,
            impressions = 5000,
            at = now - 1 * day,
        )
        val orphanDemoSnapshot = snapshot(
            id = 2,
            channel = ChannelType.LINKEDIN,
            remotePostId = "demo-post-2",
            likes = 100,
            comments = 20,
            shares = 10,
            impressions = 500,
            at = now - 1 * day,
        )

        val digest = WeeklyMetricsDigestBuilder.build(
            nowMillis = now,
            posts = listOf(demoPost),
            latestSnapshots = listOf(demoSnapshot, orphanDemoSnapshot),
            windowSnapshots = listOf(demoSnapshot, orphanDemoSnapshot),
            followerHistoryByChannel = emptyMap(),
            draftTextById = mapOf("d-demo" to "Nội dung demo không được phép xuất hiện"),
        )

        assertFalse(digest.hasSufficientData)
        assertEquals(0, digest.currentWeek.postCount)
        assertEquals(0, digest.currentWeek.totalInteractions)
        assertTrue(digest.topPosts.isEmpty())
    }

    @Test
    fun `computes weekly engagement delta instead of cumulative snapshot counters and ranks top posts by weekly gain`() {
        val posts = listOf(
            // Bài cũ đăng từ 20 ngày trước, tích lũy 500 like trước tuần này
            realPost("p-old", "d-old", ChannelType.FACEBOOK, "fb_old", createdAt = now - 20 * day, publishedAt = now - 20 * day),
            // Bài cũ đăng 18 ngày trước, snapshot mốc nằm ngoài cửa sổ 14 ngày (baselineSnapshots)
            realPost("p-older", "d-older", ChannelType.LINKEDIN, "li_old", createdAt = now - 18 * day, publishedAt = now - 18 * day),
            // Bài mới đăng tuần này, tổng 45 like (ít hơn 530 tích lũy của fb_old nhưng tăng nhiều hơn +30 trong tuần)
            realPost("p-new", "d-new", ChannelType.FACEBOOK, "fb_new", createdAt = now - 2 * day, publishedAt = now - 2 * day),
        )
        val baselineSnapshots = listOf(
            snapshot(1, ChannelType.LINKEDIN, "li_old", likes = 200, comments = 20, shares = 10, impressions = 2000, at = now - 16 * day),
        )
        val windowSnapshots = listOf(
            // Mốc tuần trước của fb_old: 500 like
            snapshot(2, ChannelType.FACEBOOK, "fb_old", likes = 500, comments = 50, shares = 20, impressions = 5000, at = now - 9 * day),
            // Giữa tuần và cuối tuần của fb_old: tăng từ 500 -> 520 -> 530 (delta = +30 like, +5 comment, +2 share, +400 impressions)
            snapshot(3, ChannelType.FACEBOOK, "fb_old", likes = 520, comments = 52, shares = 21, impressions = 5200, at = now - 3 * day),
            snapshot(4, ChannelType.FACEBOOK, "fb_old", likes = 530, comments = 55, shares = 22, impressions = 5400, at = now - 1 * day),
            // Tuần này của li_old: tăng từ mốc 16 ngày trước (200 -> 210, delta = +10 like, +2 comment, +1 share, +150 impressions)
            snapshot(5, ChannelType.LINKEDIN, "li_old", likes = 210, comments = 22, shares = 11, impressions = 2150, at = now - 1 * day),
            // Bài mới fb_new: 45 like, 8 comment, 3 share, 600 impressions (baseline = 0 vì đăng trong tuần)
            snapshot(6, ChannelType.FACEBOOK, "fb_new", likes = 45, comments = 8, shares = 3, impressions = 600, at = now - 1 * day),
        )

        val digest = WeeklyMetricsDigestBuilder.build(
            nowMillis = now,
            posts = posts,
            latestSnapshots = listOf(windowSnapshots[2], windowSnapshots[3], windowSnapshots[4]),
            windowSnapshots = windowSnapshots,
            baselineSnapshots = baselineSnapshots,
            followerHistoryByChannel = emptyMap(),
        )

        // Tổng tương tác tuần này là tổng mức tăng: fb_old (+30/+5/+2) + li_old (+10/+2/+1) + fb_new (+45/+8/+3)
        assertEquals(1, digest.currentWeek.postCount)
        assertEquals(85, digest.currentWeek.totalLikes)
        assertEquals(15, digest.currentWeek.totalComments)
        assertEquals(6, digest.currentWeek.totalShares)
        assertEquals(106, digest.currentWeek.totalInteractions)
        assertEquals(1150, digest.currentWeek.totalImpressions)

        // Top bài nổi bật phải xếp theo mức tăng trong tuần: fb_new (56) > fb_old (37) > li_old (13)
        assertEquals(listOf("fb_new", "fb_old", "li_old"), digest.topPosts.map { it.remotePostId })
        assertEquals(56, digest.topPosts[0].totalInteractions)
        assertEquals(37, digest.topPosts[1].totalInteractions)
        assertEquals(13, digest.topPosts[2].totalInteractions)
    }

    @Test
    fun `counts published posts by publish time instead of queue enqueue time`() {
        val posts = listOf(
            // Enqueue tuần trước (10 ngày trước) khi offline, nhưng đăng thành công tuần này (2 ngày trước)
            realPost(
                id = "p-delayed",
                draftId = "d-1",
                channel = ChannelType.FACEBOOK,
                remotePostId = "fb_delayed",
                createdAt = now - 10 * day,
                publishedAt = now - 2 * day,
            ),
        )
        val snapshots = listOf(
            snapshot(1, ChannelType.FACEBOOK, "fb_delayed", likes = 18, comments = 3, shares = 1, impressions = 250, at = now - 1 * day),
        )

        val digest = WeeklyMetricsDigestBuilder.build(
            nowMillis = now,
            posts = posts,
            latestSnapshots = snapshots,
            windowSnapshots = snapshots,
            followerHistoryByChannel = emptyMap(),
        )

        assertEquals(1, digest.currentWeek.postCount)
        assertEquals(18, digest.currentWeek.totalLikes)
        assertNull(digest.previousWeek)
    }

    @Test
    fun `keeps postCount zero when no new posts were published even if old posts have snapshots`() {
        val posts = listOf(
            realPost("p-old", "d-old", ChannelType.FACEBOOK, "fb_old", createdAt = now - 20 * day, publishedAt = now - 20 * day),
        )
        val windowSnapshots = listOf(
            snapshot(1, ChannelType.FACEBOOK, "fb_old", likes = 100, comments = 10, shares = 5, impressions = 1000, at = now - 10 * day),
            snapshot(2, ChannelType.FACEBOOK, "fb_old", likes = 115, comments = 12, shares = 6, impressions = 1200, at = now - 1 * day),
        )

        val digest = WeeklyMetricsDigestBuilder.build(
            nowMillis = now,
            posts = posts,
            latestSnapshots = listOf(windowSnapshots[1]),
            windowSnapshots = windowSnapshots,
            followerHistoryByChannel = emptyMap(),
        )

        assertTrue(digest.hasSufficientData)
        assertEquals(0, digest.currentWeek.postCount)
        assertEquals(15, digest.currentWeek.totalLikes)
        assertEquals(2, digest.currentWeek.totalComments)
        assertEquals(1, digest.currentWeek.totalShares)
        assertEquals(200, digest.currentWeek.totalImpressions)
    }

    @Test
    fun `does not treat intra-week follower baseline as previous week data`() {
        val posts = listOf(
            realPost("p1", "d1", ChannelType.FACEBOOK, "fb_1", createdAt = now - 2 * day, publishedAt = now - 2 * day),
        )
        val snapshots = listOf(
            snapshot(1, ChannelType.FACEBOOK, "fb_1", likes = 10, comments = 2, shares = 1, impressions = 100, at = now - 1 * day),
        )
        // Không có snapshot tuần trước, nhưng có 2 snapshot trong tuần hiện tại
        val followers = mapOf(
            ChannelType.FACEBOOK to listOf(
                FollowerSnapshotEntity(1, ChannelType.FACEBOOK, followers = 500, capturedAtMillis = now - 6 * day),
                FollowerSnapshotEntity(2, ChannelType.FACEBOOK, followers = 535, capturedAtMillis = now - 1 * day),
            ),
        )

        val digest = WeeklyMetricsDigestBuilder.build(
            nowMillis = now,
            posts = posts,
            latestSnapshots = snapshots,
            windowSnapshots = snapshots,
            followerHistoryByChannel = followers,
        )

        assertTrue(digest.hasSufficientData)
        assertFalse(digest.hasPreviousWeekData)
        assertNull(digest.previousWeek)

        val fbDelta = digest.followerDeltas.single()
        assertEquals(535, fbDelta.latestFollowers)
        assertNull(fbDelta.previousFollowers)
        assertNull(fbDelta.delta)
        assertFalse(fbDelta.hasPreviousWeekBaseline)
        assertEquals(500, fbDelta.currentWeekStartFollowers)
        assertEquals(35, fbDelta.intraWeekDelta)
    }

    private fun realPost(
        id: String,
        draftId: String?,
        channel: ChannelType,
        remotePostId: String,
        createdAt: Long,
        publishedAt: Long = createdAt,
    ) = PostEntity(
        id = id,
        draftId = draftId,
        channel = channel,
        status = PostStatus.PUBLISHED,
        idempotencyKey = "v1:$id",
        remotePostId = remotePostId,
        url = "https://example.com/$remotePostId",
        errorMessage = null,
        attemptCount = 1,
        createdAtMillis = createdAt,
        updatedAtMillis = publishedAt,
    )

    private fun snapshot(
        id: Long,
        channel: ChannelType,
        remotePostId: String,
        likes: Int,
        comments: Int,
        shares: Int,
        impressions: Int?,
        at: Long,
    ) = MetricsSnapshotEntity(
        id = id,
        channel = channel,
        remotePostId = remotePostId,
        likes = likes,
        comments = comments,
        shares = shares,
        impressions = impressions,
        capturedAtMillis = at,
    )
}
