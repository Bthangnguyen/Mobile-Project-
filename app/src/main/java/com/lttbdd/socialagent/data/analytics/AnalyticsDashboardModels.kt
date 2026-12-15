package com.lttbdd.socialagent.data.analytics

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostMetrics

/** Một điểm dữ liệu follower của một kênh tại thời điểm [capturedAtMillis] (F7, #48). */
data class FollowerPoint(
    val channel: ChannelType,
    val followers: Int,
    val capturedAtMillis: Long,
)

/** Bài đã đăng kèm lịch sử snapshot số liệu và trích đoạn nội dung để hiển thị trên Dashboard. */
data class TrackedPostSnapshot(
    val channel: ChannelType,
    val remotePostId: String,
    val excerpt: String?,
    val url: String?,
    val publishedAtMillis: Long,
    val latestMetrics: PostMetrics,
    val history: List<PostMetrics>,
)

/** Tập dữ liệu gốc đọc offline từ Room để tổng hợp Dashboard. */
data class DashboardSnapshot(
    val followerHistory: Map<ChannelType, List<FollowerPoint>> = emptyMap(),
    val trackedPosts: List<TrackedPostSnapshot> = emptyList(),
    val publishedPostCountByChannel: Map<ChannelType, Int> = emptyMap(),
    val connectedChannels: Set<ChannelType> = emptySet(),
)

/** Kết quả một lượt yêu cầu làm mới số liệu trên Dashboard (ủy quyền cho [MetricsSyncWorker.syncNow]). */
enum class DashboardRefreshOutcome {
    /** Đã xếp hàng đồng bộ qua `MetricsSyncWorker.syncNow()`. */
    SYNC_QUEUED,
    /** Không có kênh nào đang kết nối nên không gọi đồng bộ. */
    NO_CONNECTED_CHANNELS,
    /** Đang bật chế độ Demo nên bỏ qua đồng bộ mạng thật. */
    DEMO_MODE,
    /** Không thể đọc trạng thái kênh hoặc xếp hàng đồng bộ; giữ nguyên dữ liệu cũ. */
    FAILED,
}

/** Khoảng thời gian hiển thị trên Dashboard (theo tuần). */
enum class DashboardPeriod(val weeks: Int) {
    LAST_4_WEEKS(4),
    LAST_8_WEEKS(8),
    LAST_12_WEEKS(12),
}

/** Tiêu chí sắp xếp danh sách Top bài viết. */
enum class TopPostSort {
    BY_ENGAGEMENT,
    BY_ENGAGEMENT_RATE,
}

/** Chuỗi đường tăng trưởng follower của một kênh trong khoảng thời gian đã chọn. */
data class FollowerChannelSeries(
    val channel: ChannelType,
    val points: List<FollowerPoint>,
    val latestFollowers: Int?,
    val deltaFollowers: Int?,
)

/** Tổng hợp tương tác của một tuần ISO (từ thứ Hai [weekStartMillis]). */
data class WeeklyEngagementBucket(
    val weekStartMillis: Long,
    val facebookEngagement: Long,
    val linkedinEngagement: Long,
    val likes: Long,
    val comments: Long,
    val shares: Long,
) {
    val totalEngagement: Long get() = facebookEngagement + linkedinEngagement
}

/** Một dòng bài viết trong bảng xếp hạng Top bài trên Dashboard. */
data class TopPostItem(
    val rank: Int,
    val channel: ChannelType,
    val remotePostId: String,
    val excerpt: String?,
    val likes: Int,
    val comments: Int,
    val shares: Int,
    val impressions: Int?,
    val totalEngagement: Long,
    /** Tỉ lệ tương tác dạng phần trăm (0..100+); `null` nếu thiếu hoặc `impressions <= 0`. */
    val engagementRatePercent: Double?,
    val capturedAtMillis: Long,
)

/** Số liệu so sánh từng kênh (Facebook Page vs LinkedIn). */
data class ChannelComparisonItem(
    val channel: ChannelType,
    val isConnected: Boolean,
    val publishedPostCount: Int,
    val trackedPostCount: Int,
    val latestFollowers: Int?,
    val followerDelta: Int?,
    val totalEngagement: Long,
    val avgEngagementPerPost: Double?,
    val avgEngagementRatePercent: Double?,
)

/** Chỉ số KPI tóm tắt ở đầu Dashboard (theo bộ lọc kênh và khoảng thời gian đang chọn). */
data class DashboardSummary(
    val totalFollowers: Long?,
    val followerDelta: Long?,
    val periodEngagement: Long,
    val trackedPostCount: Int,
    val avgEngagementRatePercent: Double?,
    val lastUpdatedMillis: Long?,
)

/** Kết quả tổng hợp toàn bộ 4 khu vực Dashboard cho UI render. */
data class AggregatedDashboard(
    val summary: DashboardSummary,
    val followerSeries: List<FollowerChannelSeries>,
    val weeklyEngagement: List<WeeklyEngagementBucket>,
    val topPosts: List<TopPostItem>,
    val channelComparisons: List<ChannelComparisonItem>,
    val isEmpty: Boolean,
)
