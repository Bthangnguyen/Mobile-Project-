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

    private fun realPost(
        id: String,
        draftId: String?,
        channel: ChannelType,
        remotePostId: String,
        createdAt: Long,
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
        updatedAtMillis = createdAt,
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
