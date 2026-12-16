package com.lttbdd.socialagent.data.analytics

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostMetrics
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/**
 * Bộ tổng hợp thuần (pure, deterministic) chuyển [DashboardSnapshot] thành dữ liệu sẵn sàng
 * hiển thị cho cả 4 khu vực Dashboard (F7, #48):
 * 1. Follower theo thời gian
 * 2. Tương tác theo tuần
 * 3. Top bài viết
 * 4. So sánh các kênh
 */
object DashboardAggregator {

    const val DEFAULT_TOP_POST_LIMIT = 5

    fun aggregate(
        snapshot: DashboardSnapshot,
        selectedChannel: ChannelType?,
        period: DashboardPeriod,
        topPostSort: TopPostSort,
        nowMillis: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
        topPostLimit: Int = DEFAULT_TOP_POST_LIMIT,
    ): AggregatedDashboard {
        val currentWeekStart = weekStartDate(nowMillis, zoneId)
        val windowStartDate = currentWeekStart.minusWeeks((period.weeks - 1).toLong())
        val windowStartMillis = windowStartDate.atStartOfDay(zoneId).toInstant().toEpochMilli()

        val activeChannels = if (selectedChannel != null) {
            listOf(selectedChannel)
        } else {
            ChannelType.entries
        }

        val followerSeries = buildFollowerSeries(
            historyByChannel = snapshot.followerHistory,
            channels = activeChannels,
            windowStartMillis = windowStartMillis,
        )

        val filteredPosts = snapshot.trackedPosts.filter { post ->
            selectedChannel == null || post.channel == selectedChannel
        }

        val weeklyEngagement = buildWeeklyEngagement(
            trackedPosts = filteredPosts,
            windowStartDate = windowStartDate,
            weekCount = period.weeks,
            zoneId = zoneId,
        )

        val topPosts = buildTopPosts(
            trackedPosts = filteredPosts,
            sort = topPostSort,
            limit = topPostLimit,
        )

        val channelComparisons = buildChannelComparisons(
            snapshot = snapshot,
            windowStartMillis = windowStartMillis,
        )

        val summary = buildSummary(
            followerSeries = followerSeries,
            weeklyEngagement = weeklyEngagement,
            filteredPosts = filteredPosts,
            snapshot = snapshot,
            selectedChannel = selectedChannel,
        )

        val isEmpty = snapshot.trackedPosts.isEmpty() &&
            snapshot.followerHistory.values.all { it.isEmpty() }

        return AggregatedDashboard(
            summary = summary,
            followerSeries = followerSeries,
            weeklyEngagement = weeklyEngagement,
            topPosts = topPosts,
            channelComparisons = channelComparisons,
            isEmpty = isEmpty,
        )
    }

    private fun buildFollowerSeries(
        historyByChannel: Map<ChannelType, List<FollowerPoint>>,
        channels: List<ChannelType>,
        windowStartMillis: Long,
    ): List<FollowerChannelSeries> = channels.mapNotNull { channel ->
        val allPoints = historyByChannel[channel].orEmpty()
            .filter { it.followers >= 0 }
            .sortedBy { it.capturedAtMillis }
        if (allPoints.isEmpty()) return@mapNotNull null

        val inWindow = allPoints.filter { it.capturedAtMillis >= windowStartMillis }
        val carryForwardBaseline = allPoints.lastOrNull { it.capturedAtMillis < windowStartMillis }
        val seriesPoints = when {
            inWindow.isNotEmpty() && carryForwardBaseline != null -> listOf(carryForwardBaseline) + inWindow
            inWindow.isNotEmpty() -> inWindow
            else -> listOf(allPoints.last())
        }

        val latest = seriesPoints.last().followers
        val delta = if (seriesPoints.size >= 2) {
            latest - seriesPoints.first().followers
        } else {
            null
        }
        FollowerChannelSeries(
            channel = channel,
            points = seriesPoints,
            latestFollowers = latest,
            deltaFollowers = delta,
        )
    }

    private fun buildWeeklyEngagement(
        trackedPosts: List<TrackedPostSnapshot>,
        windowStartDate: LocalDate,
        weekCount: Int,
        zoneId: ZoneId,
    ): List<WeeklyEngagementBucket> {
        val weekDates = (0 until weekCount).map { offset -> windowStartDate.plusWeeks(offset.toLong()) }
        val fbByWeek = mutableMapOf<LocalDate, Long>()
        val liByWeek = mutableMapOf<LocalDate, Long>()
        val likesByWeek = mutableMapOf<LocalDate, Long>()
        val commentsByWeek = mutableMapOf<LocalDate, Long>()
        val sharesByWeek = mutableMapOf<LocalDate, Long>()

        for (post in trackedPosts) {
            val sortedHistory = post.history.sortedBy { it.capturedAtMillis }
            if (sortedHistory.isEmpty()) continue

            // Lấy snapshot cuối cùng của mỗi tuần để tính phần tăng trưởng trong tuần đó, tránh cộng dồn trùng.
            val latestByWeek = linkedMapOf<LocalDate, PostMetrics>()
            for (snap in sortedHistory) {
                val week = weekStartDate(snap.capturedAtMillis, zoneId)
                latestByWeek[week] = snap
            }

            var previousLikes = 0L
            var previousComments = 0L
            var previousShares = 0L

            for ((week, snap) in latestByWeek) {
                val curLikes = snap.likes.toLong()
                val curComments = snap.comments.toLong()
                val curShares = snap.shares.toLong()

                val deltaLikes = (curLikes - previousLikes).coerceAtLeast(0L)
                val deltaComments = (curComments - previousComments).coerceAtLeast(0L)
                val deltaShares = (curShares - previousShares).coerceAtLeast(0L)
                val deltaTotal = deltaLikes + deltaComments + deltaShares

                previousLikes = curLikes
                previousComments = curComments
                previousShares = curShares

                if (week in weekDates) {
                    likesByWeek[week] = (likesByWeek[week] ?: 0L) + deltaLikes
                    commentsByWeek[week] = (commentsByWeek[week] ?: 0L) + deltaComments
                    sharesByWeek[week] = (sharesByWeek[week] ?: 0L) + deltaShares
                    if (post.channel == ChannelType.FACEBOOK) {
                        fbByWeek[week] = (fbByWeek[week] ?: 0L) + deltaTotal
                    } else {
                        liByWeek[week] = (liByWeek[week] ?: 0L) + deltaTotal
                    }
                }
            }
        }

        return weekDates.map { weekDate ->
            WeeklyEngagementBucket(
                weekStartMillis = weekDate.atStartOfDay(zoneId).toInstant().toEpochMilli(),
                facebookEngagement = fbByWeek[weekDate] ?: 0L,
                linkedinEngagement = liByWeek[weekDate] ?: 0L,
                likes = likesByWeek[weekDate] ?: 0L,
                comments = commentsByWeek[weekDate] ?: 0L,
                shares = sharesByWeek[weekDate] ?: 0L,
            )
        }
    }

    private fun buildTopPosts(
        trackedPosts: List<TrackedPostSnapshot>,
        sort: TopPostSort,
        limit: Int,
    ): List<TopPostItem> {
        val candidates = trackedPosts.map { post ->
            val m = post.latestMetrics
            val total = totalEngagement(m)
            val ratePercent = safeEngagementRatePercent(m)
            TopPostCandidate(
                post = post,
                totalEngagement = total,
                engagementRatePercent = ratePercent,
            )
        }

        val comparator = when (sort) {
            TopPostSort.BY_ENGAGEMENT -> compareByDescending<TopPostCandidate> { it.totalEngagement }
                .thenByDescending { it.engagementRatePercent ?: -1.0 }
                .thenByDescending { it.post.latestMetrics.capturedAtMillis }

            TopPostSort.BY_ENGAGEMENT_RATE -> compareByDescending<TopPostCandidate> { it.engagementRatePercent != null }
                .thenByDescending { it.engagementRatePercent ?: -1.0 }
                .thenByDescending { it.totalEngagement }
                .thenByDescending { it.post.latestMetrics.capturedAtMillis }
        }

        return candidates.sortedWith(comparator)
            .take(limit.coerceAtLeast(0))
            .mapIndexed { index, item ->
                val m = item.post.latestMetrics
                TopPostItem(
                    rank = index + 1,
                    channel = item.post.channel,
                    remotePostId = item.post.remotePostId,
                    excerpt = item.post.excerpt,
                    likes = m.likes,
                    comments = m.comments,
                    shares = m.shares,
                    impressions = m.impressions,
                    totalEngagement = item.totalEngagement,
                    engagementRatePercent = item.engagementRatePercent,
                    capturedAtMillis = m.capturedAtMillis,
                )
            }
    }

    private fun buildChannelComparisons(
        snapshot: DashboardSnapshot,
        windowStartMillis: Long,
    ): List<ChannelComparisonItem> = ChannelType.entries.map { channel ->
        val posts = snapshot.trackedPosts.filter { it.channel == channel }
        val series = buildFollowerSeries(snapshot.followerHistory, listOf(channel), windowStartMillis).firstOrNull()
        val totalEngagement = posts.sumOf { totalEngagement(it.latestMetrics) }
        val avgEngagement = if (posts.isNotEmpty()) {
            totalEngagement.toDouble() / posts.size
        } else {
            null
        }
        val validRates = posts.mapNotNull { safeEngagementRatePercent(it.latestMetrics) }
        val avgRate = if (validRates.isNotEmpty()) validRates.average() else null

        ChannelComparisonItem(
            channel = channel,
            isConnected = channel in snapshot.connectedChannels,
            publishedPostCount = snapshot.publishedPostCountByChannel[channel] ?: posts.size,
            trackedPostCount = posts.size,
            latestFollowers = series?.latestFollowers,
            followerDelta = series?.deltaFollowers,
            totalEngagement = totalEngagement,
            avgEngagementPerPost = avgEngagement,
            avgEngagementRatePercent = avgRate,
        )
    }

    private fun buildSummary(
        followerSeries: List<FollowerChannelSeries>,
        weeklyEngagement: List<WeeklyEngagementBucket>,
        filteredPosts: List<TrackedPostSnapshot>,
        snapshot: DashboardSnapshot,
        selectedChannel: ChannelType?,
    ): DashboardSummary {
        val followerCounts = followerSeries.mapNotNull { it.latestFollowers }
        val totalFollowers = if (followerCounts.isNotEmpty()) followerCounts.sumOf { it.toLong() } else null
        val deltas = followerSeries.mapNotNull { it.deltaFollowers }
        val followerDelta = if (deltas.isNotEmpty()) deltas.sumOf { it.toLong() } else null

        val periodEngagement = weeklyEngagement.sumOf { it.totalEngagement }
        val validRates = filteredPosts.mapNotNull { safeEngagementRatePercent(it.latestMetrics) }
        val avgRate = if (validRates.isNotEmpty()) validRates.average() else null

        val latestPostTime = filteredPosts.maxOfOrNull { it.latestMetrics.capturedAtMillis }
        val latestFollowerTime = snapshot.followerHistory
            .filterKeys { selectedChannel == null || it == selectedChannel }
            .values
            .flatten()
            .maxOfOrNull { it.capturedAtMillis }
        val lastUpdated = listOfNotNull(latestPostTime, latestFollowerTime).maxOrNull()

        return DashboardSummary(
            totalFollowers = totalFollowers,
            followerDelta = followerDelta,
            periodEngagement = periodEngagement,
            trackedPostCount = filteredPosts.size,
            avgEngagementRatePercent = avgRate,
            lastUpdatedMillis = lastUpdated,
        )
    }

    /** Tính tổng tương tác bằng `Long` để tránh tràn số `Int`. */
    fun totalEngagement(metrics: PostMetrics): Long =
        metrics.likes.toLong() + metrics.comments.toLong() + metrics.shares.toLong()

    /**
     * Tỉ lệ tương tác dạng phần trăm = `(likes + comments + shares) / impressions * 100.0`.
     * Trả `null` khi thiếu `impressions` hoặc `impressions <= 0` để không sinh `NaN` hay vô cực.
     */
    fun safeEngagementRatePercent(metrics: PostMetrics): Double? {
        val impressions = metrics.impressions?.takeIf { it > 0 } ?: return null
        val rate = (totalEngagement(metrics).toDouble() / impressions.toDouble()) * 100.0
        return rate.takeIf { it.isFinite() }
    }

    internal fun weekStartDate(epochMillis: Long, zoneId: ZoneId): LocalDate =
        Instant.ofEpochMilli(epochMillis)
            .atZone(zoneId)
            .toLocalDate()
            .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

    private data class TopPostCandidate(
        val post: TrackedPostSnapshot,
        val totalEngagement: Long,
        val engagementRatePercent: Double?,
    )
}
