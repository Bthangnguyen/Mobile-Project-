package com.lttbdd.socialagent.feature.analytics

import androidx.annotation.StringRes
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.data.analytics.ChannelComparisonItem
import com.lttbdd.socialagent.data.analytics.DashboardPeriod
import com.lttbdd.socialagent.data.analytics.DashboardSummary
import com.lttbdd.socialagent.data.analytics.FollowerChannelSeries
import com.lttbdd.socialagent.data.analytics.TopPostItem
import com.lttbdd.socialagent.data.analytics.TopPostSort
import com.lttbdd.socialagent.data.analytics.WeeklyEngagementBucket

/**
 * Trạng thái UI cho màn hình Dashboard tăng trưởng (F7, Issue #48):
 * follower theo thời gian, tương tác theo tuần, top bài và so sánh các kênh.
 */
data class AnalyticsDashboardUiState(
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val hasLoadError: Boolean = false,
    val selectedChannel: ChannelType? = null,
    val selectedPeriod: DashboardPeriod = DashboardPeriod.LAST_8_WEEKS,
    val topPostSort: TopPostSort = TopPostSort.BY_ENGAGEMENT,
    val summary: DashboardSummary = DashboardSummary(
        totalFollowers = null,
        followerDelta = null,
        periodEngagement = 0L,
        trackedPostCount = 0,
        avgEngagementRatePercent = null,
        lastUpdatedMillis = null,
    ),
    val followerSeries: List<FollowerChannelSeries> = emptyList(),
    val weeklyEngagement: List<WeeklyEngagementBucket> = emptyList(),
    val topPosts: List<TopPostItem> = emptyList(),
    val channelComparisons: List<ChannelComparisonItem> = emptyList(),
    val isEmpty: Boolean = true,
) {
    val hasFollowerChartData: Boolean
        get() = followerSeries.any { it.points.isNotEmpty() }

    val hasWeeklyEngagementData: Boolean
        get() = weeklyEngagement.any { it.totalEngagement > 0L }
}

/** Sự kiện dùng một lần phát từ [AnalyticsDashboardViewModel] sang [AnalyticsDashboardFragment]. */
sealed interface AnalyticsDashboardEvent {
    data class ShowMessage(@param:StringRes val messageRes: Int) : AnalyticsDashboardEvent
}
