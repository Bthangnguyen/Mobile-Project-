package com.lttbdd.socialagent.data.analytics

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostMetrics
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardAggregatorTest {

    private val utc = ZoneOffset.UTC
    private val nowMillis = millisOf(2026, 12, 7) // Thứ Hai 07/12/2026

    @Test
    fun `empty snapshot produces empty dashboard with null follower and rate metrics`() {
        val result = DashboardAggregator.aggregate(
            snapshot = DashboardSnapshot(),
            selectedChannel = null,
            period = DashboardPeriod.LAST_4_WEEKS,
            topPostSort = TopPostSort.BY_ENGAGEMENT,
            nowMillis = nowMillis,
            zoneId = utc,
        )

        assertTrue(result.isEmpty)
        assertNull(result.summary.totalFollowers)
        assertNull(result.summary.followerDelta)
        assertNull(result.summary.avgEngagementRatePercent)
        assertEquals(0L, result.summary.periodEngagement)
        assertEquals(4, result.weeklyEngagement.size)
        assertTrue(result.weeklyEngagement.all { it.totalEngagement == 0L })
        assertTrue(result.topPosts.isEmpty())
        assertEquals(2, result.channelComparisons.size)
    }

    @Test
    fun `follower series computes delta with baseline carry-forward and respects channel filter`() {
        val fbHistory = listOf(
            FollowerPoint(ChannelType.FACEBOOK, 1_000, millisOf(2026, 10, 1)), // trước cửa sổ 4 tuần
            FollowerPoint(ChannelType.FACEBOOK, 1_120, millisOf(2026, 11, 20)),
            FollowerPoint(ChannelType.FACEBOOK, 1_250, millisOf(2026, 12, 6)),
        )
        val liHistory = listOf(
            FollowerPoint(ChannelType.LINKEDIN, 500, millisOf(2026, 12, 1)),
            FollowerPoint(ChannelType.LINKEDIN, 480, millisOf(2026, 12, 6)),
        )
        val snapshot = DashboardSnapshot(
            followerHistory = mapOf(
                ChannelType.FACEBOOK to fbHistory,
                ChannelType.LINKEDIN to liHistory,
            ),
            connectedChannels = setOf(ChannelType.FACEBOOK, ChannelType.LINKEDIN),
        )

        val all = DashboardAggregator.aggregate(
            snapshot = snapshot,
            selectedChannel = null,
            period = DashboardPeriod.LAST_4_WEEKS,
            topPostSort = TopPostSort.BY_ENGAGEMENT,
            nowMillis = nowMillis,
            zoneId = utc,
        )
        assertFalse(all.isEmpty)
        assertEquals(1_730L, all.summary.totalFollowers)
        assertEquals(230L, all.summary.followerDelta) // +250 (FB) - 20 (LI)

        val liOnly = DashboardAggregator.aggregate(
            snapshot = snapshot,
            selectedChannel = ChannelType.LINKEDIN,
            period = DashboardPeriod.LAST_4_WEEKS,
            topPostSort = TopPostSort.BY_ENGAGEMENT,
            nowMillis = nowMillis,
            zoneId = utc,
        )
        assertEquals(1, liOnly.followerSeries.size)
        assertEquals(ChannelType.LINKEDIN, liOnly.followerSeries.single().channel)
        assertEquals(480L, liOnly.summary.totalFollowers)
        assertEquals(-20L, liOnly.summary.followerDelta)
    }

    @Test
    fun `weekly engagement calculates per-week deltas across snapshots without double counting`() {
        // Tuần 1 (16/11): 10 tương tác -> Tuần 2 (23/11): 35 tương tác (+25) -> Tuần 3 (30/11): 30 (giảm nhẹ -> clamp 0)
        val week1Snap = PostMetrics(ChannelType.FACEBOOK, "fb-1", likes = 6, comments = 2, shares = 2, impressions = 200, capturedAtMillis = millisOf(2026, 11, 18))
        val week2Snap = PostMetrics(ChannelType.FACEBOOK, "fb-1", likes = 20, comments = 10, shares = 5, impressions = 500, capturedAtMillis = millisOf(2026, 11, 25))
        val week3Snap = PostMetrics(ChannelType.FACEBOOK, "fb-1", likes = 18, comments = 9, shares = 3, impressions = 500, capturedAtMillis = millisOf(2026, 12, 2))
        val liWeek4Snap = PostMetrics(ChannelType.LINKEDIN, "li-1", likes = 15, comments = 5, shares = 0, impressions = 400, capturedAtMillis = millisOf(2026, 12, 7))

        val snapshot = DashboardSnapshot(
            trackedPosts = listOf(
                TrackedPostSnapshot(
                    channel = ChannelType.FACEBOOK,
                    remotePostId = "fb-1",
                    excerpt = "Bài Facebook",
                    url = null,
                    publishedAtMillis = millisOf(2026, 11, 17),
                    latestMetrics = week3Snap,
                    history = listOf(week1Snap, week2Snap, week3Snap),
                ),
                TrackedPostSnapshot(
                    channel = ChannelType.LINKEDIN,
                    remotePostId = "li-1",
                    excerpt = "Bài LinkedIn",
                    url = null,
                    publishedAtMillis = millisOf(2026, 12, 7),
                    latestMetrics = liWeek4Snap,
                    history = listOf(liWeek4Snap),
                ),
            ),
        )

        val aggregated = DashboardAggregator.aggregate(
            snapshot = snapshot,
            selectedChannel = null,
            period = DashboardPeriod.LAST_4_WEEKS,
            topPostSort = TopPostSort.BY_ENGAGEMENT,
            nowMillis = nowMillis,
            zoneId = utc,
        )

        assertEquals(4, aggregated.weeklyEngagement.size)
        // 4 tuần: 16/11, 23/11, 30/11, 07/12
        assertEquals(10L, aggregated.weeklyEngagement[0].facebookEngagement)
        assertEquals(25L, aggregated.weeklyEngagement[1].facebookEngagement)
        assertEquals(0L, aggregated.weeklyEngagement[2].facebookEngagement)
        assertEquals(20L, aggregated.weeklyEngagement[3].linkedinEngagement)
        assertEquals(55L, aggregated.summary.periodEngagement)
    }

    @Test
    fun `top posts rank by engagement or rate and guard against zero or null impressions and int overflow`() {
        val highEngLowRate = PostMetrics(ChannelType.FACEBOOK, "p1", likes = 100, comments = 20, shares = 10, impressions = 10_000, capturedAtMillis = nowMillis)
        val lowEngHighRate = PostMetrics(ChannelType.LINKEDIN, "p2", likes = 25, comments = 5, shares = 0, impressions = 100, capturedAtMillis = nowMillis)
        val noImpressions = PostMetrics(ChannelType.FACEBOOK, "p3", likes = 40, comments = 10, shares = 5, impressions = null, capturedAtMillis = nowMillis)
        val zeroImpressions = PostMetrics(ChannelType.FACEBOOK, "p4", likes = 10, comments = 0, shares = 0, impressions = 0, capturedAtMillis = nowMillis)

        val snapshot = DashboardSnapshot(
            trackedPosts = listOf(highEngLowRate, lowEngHighRate, noImpressions, zeroImpressions).map { m ->
                TrackedPostSnapshot(m.channel, m.remotePostId, "Excerpt ${m.remotePostId}", null, nowMillis, m, listOf(m))
            },
        )

        val byEngagement = DashboardAggregator.aggregate(
            snapshot = snapshot,
            selectedChannel = null,
            period = DashboardPeriod.LAST_4_WEEKS,
            topPostSort = TopPostSort.BY_ENGAGEMENT,
            nowMillis = nowMillis,
            zoneId = utc,
        )
        assertEquals(listOf("p1", "p3", "p2", "p4"), byEngagement.topPosts.map { it.remotePostId })
        assertNull(byEngagement.topPosts[1].engagementRatePercent) // p3: impressions null
        assertNull(byEngagement.topPosts[3].engagementRatePercent) // p4: impressions 0

        val byRate = DashboardAggregator.aggregate(
            snapshot = snapshot,
            selectedChannel = null,
            period = DashboardPeriod.LAST_4_WEEKS,
            topPostSort = TopPostSort.BY_ENGAGEMENT_RATE,
            nowMillis = nowMillis,
            zoneId = utc,
        )
        // p2 (30%) > p1 (1.3%) > p3/p4 (null)
        assertEquals(listOf("p2", "p1", "p3", "p4"), byRate.topPosts.map { it.remotePostId })
        assertEquals(30.0, byRate.topPosts[0].engagementRatePercent!!, 0.001)
        assertEquals(1.3, byRate.topPosts[1].engagementRatePercent!!, 0.001)

        // Kiểm tra chống tràn Int khi cộng 3 chỉ số lớn
        val huge = PostMetrics(ChannelType.FACEBOOK, "big", Int.MAX_VALUE, 10, 5, 1_000, nowMillis)
        assertEquals(Int.MAX_VALUE.toLong() + 15L, DashboardAggregator.totalEngagement(huge))
        assertTrue(DashboardAggregator.safeEngagementRatePercent(huge)!!.isFinite())
    }

    @Test
    fun `channel comparison summarizes Facebook vs LinkedIn accurately`() {
        val fbPost1 = PostMetrics(ChannelType.FACEBOOK, "fb1", 30, 10, 10, 1_000, nowMillis) // 50, 5%
        val fbPost2 = PostMetrics(ChannelType.FACEBOOK, "fb2", 20, 5, 5, 1_000, nowMillis) // 30, 3%
        val liPost = PostMetrics(ChannelType.LINKEDIN, "li1", 40, 10, 0, null, nowMillis) // 50, rate null

        val snapshot = DashboardSnapshot(
            followerHistory = mapOf(
                ChannelType.FACEBOOK to listOf(
                    FollowerPoint(ChannelType.FACEBOOK, 1_000, millisOf(2026, 12, 1)),
                    FollowerPoint(ChannelType.FACEBOOK, 1_100, millisOf(2026, 12, 7)),
                ),
            ),
            trackedPosts = listOf(fbPost1, fbPost2, liPost).map { m ->
                TrackedPostSnapshot(m.channel, m.remotePostId, "Post ${m.remotePostId}", null, nowMillis, m, listOf(m))
            },
            publishedPostCountByChannel = mapOf(ChannelType.FACEBOOK to 3, ChannelType.LINKEDIN to 1),
            connectedChannels = setOf(ChannelType.FACEBOOK),
        )

        val result = DashboardAggregator.aggregate(
            snapshot = snapshot,
            selectedChannel = null,
            period = DashboardPeriod.LAST_4_WEEKS,
            topPostSort = TopPostSort.BY_ENGAGEMENT,
            nowMillis = nowMillis,
            zoneId = utc,
        )

        val fb = result.channelComparisons.first { it.channel == ChannelType.FACEBOOK }
        val li = result.channelComparisons.first { it.channel == ChannelType.LINKEDIN }

        assertTrue(fb.isConnected)
        assertEquals(3, fb.publishedPostCount)
        assertEquals(2, fb.trackedPostCount)
        assertEquals(1_100, fb.latestFollowers)
        assertEquals(100, fb.followerDelta)
        assertEquals(80L, fb.totalEngagement)
        assertEquals(40.0, fb.avgEngagementPerPost!!, 0.001)
        assertEquals(4.0, fb.avgEngagementRatePercent!!, 0.001)

        assertFalse(li.isConnected)
        assertEquals(1, li.publishedPostCount)
        assertNull(li.latestFollowers)
        assertEquals(50L, li.totalEngagement)
        assertEquals(50.0, li.avgEngagementPerPost!!, 0.001)
        assertNull(li.avgEngagementRatePercent)
    }

    private fun millisOf(year: Int, month: Int, day: Int): Long =
        LocalDate.of(year, month, day).atStartOfDay(utc).toInstant().toEpochMilli()
}
